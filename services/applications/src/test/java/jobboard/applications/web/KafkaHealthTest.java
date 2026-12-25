package jobboard.applications.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import jobboard.applications.events.OutboxRelay;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;

/** /health reports a stopped jobs.events consumer as down, and leaves it up while the consumer runs. */
class KafkaHealthTest {

    @Test
    void stoppedJobsConsumerIs503WithConsumerStopped() {
        ResponseEntity<Map<String, String>> resp = healthWithConsumerRunning(false);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(resp.getBody()).containsEntry("status", "down").containsEntry("consumer", "stopped");
    }

    @Test
    void runningJobsConsumerLeavesHealthUp() {
        ResponseEntity<Map<String, String>> resp = healthWithConsumerRunning(true);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).containsEntry("status", "up");
    }

    private static ResponseEntity<Map<String, String>> healthWithConsumerRunning(boolean running) {
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(container.isRunning()).thenReturn(running);
        KafkaListenerEndpointRegistry registry = mock(KafkaListenerEndpointRegistry.class);
        when(registry.getListenerContainers()).thenReturn(List.of(container));

        ObjectProvider<KafkaListenerEndpointRegistry> registries = mock(ObjectProvider.class);
        when(registries.getIfAvailable()).thenReturn(registry);
        ObjectProvider<OutboxRelay> relays = mock(ObjectProvider.class);
        when(relays.getIfAvailable()).thenReturn(null);

        HealthController controller = new HealthController(() -> { }, relays, registries);
        return controller.health();
    }
}
