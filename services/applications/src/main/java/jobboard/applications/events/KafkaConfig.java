package jobboard.applications.events;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Kafka beans: the jobs.events listener container and its error handling, and the relay's producer. All of it is off
 * when app.kafka.bootstrap-servers is blank.
 *
 * Error policy (docs/service-contract.md section 2):
 * - an infrastructure outage (see {@link InfrastructureFailures}) retries without end, backing off from
 *   app.kafka.retry.outage.initial-interval (1 s) doubling up to app.kafka.retry.outage.max-interval (30 s); it never
 *   reaches the dead-letter topic and the offset does not move, so the partition waits;
 * - poison goes to the dead-letter topic at once;
 * - any other record failure retries 3 times (200 ms, 1 s, 5 s), then goes to the dead-letter topic.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("!'${app.kafka.bootstrap-servers:}'.isBlank()")
public class KafkaConfig {

    static final String DLQ_SUFFIX = ".dlq";
    static final int RECORD_RETRIES = 3;

    @Bean
    public ConsumerFactory<String, byte[]> jobsConsumerFactory(@Value("${app.kafka.bootstrap-servers}") String bootstrap) {
        Map<String, Object> props = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(), new ByteArrayDeserializer());
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, byte[]> kafkaListenerContainerFactory(
            ConsumerFactory<String, byte[]> jobsConsumerFactory, DefaultErrorHandler jobsErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, byte[]> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(jobsConsumerFactory);
        factory.setCommonErrorHandler(jobsErrorHandler);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL);
        return factory;
    }

    @Bean
    public DefaultErrorHandler jobsErrorHandler(DeadLetterPublishingRecoverer jobsDeadLetterRecoverer,
            @Value("${app.kafka.retry.outage.initial-interval:1s}") Duration outageInitial,
            @Value("${app.kafka.retry.outage.max-interval:30s}") Duration outageMax) {
        ExponentialBackOffWithMaxRetries recordBackOff = new ExponentialBackOffWithMaxRetries(RECORD_RETRIES);
        recordBackOff.setInitialInterval(200);
        recordBackOff.setMultiplier(5);
        recordBackOff.setMaxInterval(5000);
        BackOff outageBackOff = outageBackOff(outageInitial, outageMax);
        JobsErrorHandler handler = new JobsErrorHandler(jobsDeadLetterRecoverer, recordBackOff, RECORD_RETRIES);
        handler.setBackOffFunction((record, failure) ->
                InfrastructureFailures.isInfrastructure(failure) ? outageBackOff : recordBackOff);
        handler.addNotRetryableExceptions(PoisonMessageException.class);
        handler.setCommitRecovered(true);
        // The headers are built from the handler's own retry decision, so x-attempts can never disagree with it.
        jobsDeadLetterRecoverer.setHeadersFunction((record, failure) -> contractHeaders(record, failure, handler));
        return handler;
    }

    /** Retries an outage without end: unlimited elapsed time and attempts, the interval doubling up to the cap. */
    static ExponentialBackOff outageBackOff(Duration initial, Duration max) {
        ExponentialBackOff backOff = new ExponentialBackOff(initial.toMillis(), 2);
        backOff.setMaxInterval(max.toMillis());
        backOff.setMaxElapsedTime(Long.MAX_VALUE);
        backOff.setMaxAttempts(Long.MAX_VALUE);
        return backOff;
    }

    @Bean
    public DeadLetterPublishingRecoverer jobsDeadLetterRecoverer(KafkaTemplate<String, byte[]> dlqKafkaTemplate) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(dlqKafkaTemplate,
                (record, ex) -> new TopicPartition(record.topic() + DLQ_SUFFIX, -1));
        recoverer.setFailIfSendResultIsError(true);
        recoverer.setWaitForSendResultTimeout(Duration.ofSeconds(10));
        recoverer.setAppendOriginalHeaders(false);
        // Spring Kafka 4.2 adds its own kafka_dlt-* headers (exception message, stack, original offset...) on top of the
        // headers function; all ten are excluded so the record carries exactly the contract headers.
        recoverer.excludeHeader(DeadLetterPublishingRecoverer.HeaderNames.HeadersToAdd.values());
        return recoverer;
    }

    /**
     * Exactly the five contract headers; the default kafka_dlt-* headers carry the exception message and stack. x-attempts
     * comes from the handler's classification: 1 when the failure is not retried, otherwise the retries it used up.
     */
    static Headers contractHeaders(ConsumerRecord<?, ?> record, Exception ex, JobsErrorHandler handler) {
        Throwable cause = ex;
        while (cause instanceof ListenerExecutionFailedException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        RecordHeaders headers = new RecordHeaders();
        headers.add(new RecordHeader("x-original-topic", utf8(record.topic())));
        headers.add(new RecordHeader("x-original-partition", utf8(String.valueOf(record.partition()))));
        headers.add(new RecordHeader("x-original-offset", utf8(String.valueOf(record.offset()))));
        headers.add(new RecordHeader("x-error", utf8(cause.getClass().getSimpleName())));
        headers.add(new RecordHeader("x-attempts", utf8(String.valueOf(handler.attemptsFor(ex)))));
        return headers;
    }

    @Bean
    public ProducerFactory<String, byte[]> dlqProducerFactory(@Value("${app.kafka.bootstrap-servers}") String bootstrap) {
        return new DefaultKafkaProducerFactory<>(KafkaEventPublisher.producerProperties(bootstrap),
                new StringSerializer(), new ByteArraySerializer());
    }

    @Bean
    public KafkaTemplate<String, byte[]> dlqKafkaTemplate(ProducerFactory<String, byte[]> dlqProducerFactory) {
        return new KafkaTemplate<>(dlqProducerFactory);
    }

    @Bean
    public EventPublisher eventPublisher(@Value("${app.kafka.bootstrap-servers}") String bootstrap) {
        return new KafkaEventPublisher(bootstrap);
    }

    @Bean
    public OutboxRelay outboxRelay(DataSource dataSource, EventPublisher eventPublisher,
            @Value("${app.kafka.applications-topic}") String topic) {
        return new OutboxRelay(dataSource, eventPublisher, topic, Duration.ofSeconds(2));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
