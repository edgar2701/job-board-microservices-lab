package jobboard.applications.events;

import java.util.Map;

/**
 * Publishes one message and blocks until the broker acknowledged it; throws when it did not. {@link #reset()} is asked
 * by the relay after a systemic failure, and never while a publish is running.
 */
public interface EventPublisher extends AutoCloseable {

    void publish(String topic, String key, String value, Map<String, String> headers);

    default void reset() {
    }

    @Override
    void close();
}
