package jobboard.applications.events;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The relay's producer: a plain KafkaProducer (not KafkaTemplate) with the producer settings of the outbox relay.
 * Created in the constructor, so a bad configuration fails at startup; recreated after {@link #reset()}.
 */
public class KafkaEventPublisher implements EventPublisher {

    static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);
    static final String CLOSED_MESSAGE = "publisher closed";

    private static final Logger LOG = LoggerFactory.getLogger(KafkaEventPublisher.class);

    private final String bootstrap;
    private final Function<Map<String, Object>, KafkaProducer<String, String>> factory;
    private final Object lock = new Object();
    private KafkaProducer<String, String> producer;
    private boolean closed;

    public KafkaEventPublisher(String bootstrap) {
        this(bootstrap, props -> new KafkaProducer<>(props));
    }

    /** The producer factory is injectable so tests can count the producers this publisher creates. */
    KafkaEventPublisher(String bootstrap, Function<Map<String, Object>, KafkaProducer<String, String>> factory) {
        this.bootstrap = bootstrap;
        this.factory = factory;
        this.producer = factory.apply(producerProperties(bootstrap));
    }

    /** acks=all, idempotence, timeouts of the relay (service-contract section 1), linger 0. */
    static Map<String, Object> producerProperties(String bootstrap) {
        return Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 8000,
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 3000,
                ProducerConfig.LINGER_MS_CONFIG, 0);
    }

    private KafkaProducer<String, String> create(String bootstrap) {
        return factory.apply(producerProperties(bootstrap));
    }

    @Override
    public void publish(String topic, String key, String value, Map<String, String> headers) {
        List<Header> recordHeaders = new ArrayList<>();
        headers.forEach((name, text) -> recordHeaders.add(new RecordHeader(name, text.getBytes(
                StandardCharsets.UTF_8))));
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, null, key, value, recordHeaders);
        try {
            current().send(record).get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new KafkaException(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptException(e);
        }
    }

    /** Never creates a producer once closed: a publish that runs after close fails instead of leaking a producer. */
    private KafkaProducer<String, String> current() {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException(CLOSED_MESSAGE);
            }
            if (producer == null) {
                producer = create(bootstrap);
            }
            return producer;
        }
    }

    /** Closes the current producer; the next publish creates a fresh one. Valid only while open. */
    @Override
    public void reset() {
        KafkaProducer<String, String> old;
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException(CLOSED_MESSAGE);
            }
            old = producer;
            producer = null;
        }
        if (old != null) {
            old.close(CLOSE_TIMEOUT);
        }
    }

    /** Closes the current producer for good. Idempotent. */
    @Override
    public void close() {
        KafkaProducer<String, String> old;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            old = producer;
            producer = null;
        }
        if (old != null) {
            old.close(CLOSE_TIMEOUT);
        }
        LOG.info("outbox relay producer closed");
    }
}
