package jobboard.applications.web;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import jobboard.applications.events.OutboxRelay;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /health, no authentication. The database ping runs on one reusable thread with a 2 s bound. A ping still
 * running from an earlier call answers 503 at once, so a hung database cannot queue unbounded work. When the outbox
 * relay is configured and its loop is dead, the answer is 503 with "relay": "stopped". When the Kafka listeners exist
 * and one of them is not running (the jobs.events consumer), the answer is 503 with "consumer": "stopped".
 */
@RestController
public class HealthController {

    static final Duration BOUND = Duration.ofSeconds(2);

    private final DbPing dbPing;
    private final ObjectProvider<OutboxRelay> relays;
    private final ObjectProvider<KafkaListenerEndpointRegistry> consumers;
    private final ExecutorService pinger = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "health-db-ping");
        thread.setDaemon(true);
        return thread;
    });
    /** True from submit until the ping itself returns, even after a timeout (cancel does not stop a hung ping). */
    private final AtomicBoolean pingRunning = new AtomicBoolean(false);

    public HealthController(DbPing dbPing, ObjectProvider<OutboxRelay> relays,
            ObjectProvider<KafkaListenerEndpointRegistry> consumers) {
        this.dbPing = dbPing;
        this.relays = relays;
        this.consumers = consumers;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        if (!pingRunning.compareAndSet(false, true)) {
            return down();
        }
        Future<?> ping;
        try {
            ping = pinger.submit(() -> {
                try {
                    dbPing.ping();
                } finally {
                    pingRunning.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            pingRunning.set(false);
            return down();
        }
        try {
            ping.get(BOUND.toMillis(), TimeUnit.MILLISECONDS);
            OutboxRelay relay = relays.getIfAvailable();
            if (relay != null && !relay.isAlive()) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(Map.of("status", "down", "relay", "stopped"));
            }
            if (!consumersRunning()) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(Map.of("status", "down", "consumer", "stopped"));
            }
            return ResponseEntity.ok(Map.of("status", "up"));
        } catch (TimeoutException e) {
            ping.cancel(true);
            return down();
        } catch (InterruptedException e) {
            ping.cancel(true);
            Thread.currentThread().interrupt();
            return down();
        } catch (ExecutionException e) {
            return down();
        }
    }

    @PreDestroy
    void shutdown() {
        pinger.shutdownNow();
    }

    /** True when there are no Kafka listeners (no broker configured) or every listener container is running. */
    private boolean consumersRunning() {
        KafkaListenerEndpointRegistry registry = consumers.getIfAvailable();
        if (registry == null) {
            return true;
        }
        return registry.getListenerContainers().stream().allMatch(MessageListenerContainer::isRunning);
    }

    private static ResponseEntity<Map<String, String>> down() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("status", "down"));
    }
}
