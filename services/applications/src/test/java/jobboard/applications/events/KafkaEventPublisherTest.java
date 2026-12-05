package jobboard.applications.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;

/** The relay's producer without a broker: the producer factory is injected and counted. */
class KafkaEventPublisherTest {

    private final AtomicInteger created = new AtomicInteger();

    @SuppressWarnings("unchecked")
    private KafkaEventPublisher publisher() {
        return new KafkaEventPublisher("unused:9092", props -> {
            created.incrementAndGet();
            KafkaProducer<String, String> producer = mock(KafkaProducer.class);
            when(producer.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
            return producer;
        });
    }

    @Test
    void publishAfterCloseThrowsAndNeverCreatesAProducer() {
        KafkaEventPublisher publisher = publisher();
        publisher.close();

        assertThatThrownBy(() -> publisher.publish("applications.events", "k", "v", Map.of()))
                .isInstanceOf(IllegalStateException.class).hasMessage("publisher closed");
        assertThat(created).hasValue(1);
    }

    @Test
    void resetAfterCloseThrowsAndNeverCreatesAProducer() {
        KafkaEventPublisher publisher = publisher();
        publisher.close();

        assertThatThrownBy(publisher::reset)
                .isInstanceOf(IllegalStateException.class).hasMessage("publisher closed");
        assertThat(created).hasValue(1);
    }

    @Test
    void closeTwiceIsHarmless() {
        KafkaEventPublisher publisher = publisher();
        publisher.close();
        publisher.close();

        assertThat(created).hasValue(1);
    }

    @Test
    void resetWhileOpenClosesTheProducerAndTheNextPublishCreatesANewOne() {
        KafkaEventPublisher publisher = publisher();
        publisher.reset();
        assertThat(created).hasValue(1);

        publisher.publish("applications.events", "k", "v", Map.of());

        assertThat(created).hasValue(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void closeClosesTheCurrentProducer() {
        KafkaProducer<String, String> producer = mock(KafkaProducer.class);
        KafkaEventPublisher publisher = new KafkaEventPublisher("unused:9092", props -> producer);

        publisher.close();

        verify(producer).close(KafkaEventPublisher.CLOSE_TIMEOUT);
    }
}
