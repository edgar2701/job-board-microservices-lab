package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import jobboard.applications.applications.ApplicationRecord;
import jobboard.applications.applications.ApplicationService;
import jobboard.applications.events.JobEventProcessor;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The jobs.events consumer and the applications.events relay against the dev broker (KAFKA_BOOTSTRAP_SERVERS). Each
 * test gets its own application context with UNIQUE topics (jobs, its .dlq, applications) and a UNIQUE consumer group;
 * the test creates them before and deletes them after, even when it fails. Skips loudly without a broker; fails when
 * APPLICATIONS_KAFKA_IT_REQUIRED=1.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Tag("integration")
class KafkaIT {

    static final String BOOTSTRAP = blankToNull(System.getenv("KAFKA_BOOTSTRAP_SERVERS"));
    static final boolean REQUIRED = "1".equals(System.getenv("APPLICATIONS_KAFKA_IT_REQUIRED"));
    static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    static final String SPAN_ID = "b7ad6b7169203331";
    static final Duration WAIT = Duration.ofSeconds(30);

    /** The names of the current test's context; replaced after each test so the next context gets fresh ones. */
    static final AtomicReference<Names> NAMES = new AtomicReference<>(Names.fresh());

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ApplicationService service;

    @Autowired
    KafkaListenerEndpointRegistry listeners;

    @Autowired
    ScriptedProcessor scripted;

    record Names(String jobs, String dlq, String applications, String group) {
        static Names fresh() {
            String id = UUID.randomUUID().toString().substring(0, 8);
            String jobs = "jobs.events.it." + id;
            return new Names(jobs, jobs + ".dlq", "applications.events.it." + id, "applications.jobs.it." + id);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.database-url", AbstractAppTest::databaseUrl);
        registry.add("app.jwt.public-key-file", () -> TestKeys.PUBLIC_PEM_FILE.toString());
        registry.add("app.kafka.bootstrap-servers", () -> BOOTSTRAP == null ? "" : BOOTSTRAP);
        registry.add("app.kafka.jobs-topic", () -> NAMES.get().jobs());
        registry.add("app.kafka.jobs-dlq-topic", () -> NAMES.get().dlq());
        registry.add("app.kafka.applications-topic", () -> NAMES.get().applications());
        registry.add("app.kafka.group", () -> NAMES.get().group());
        // The outage backoff is shrunk so the tests take well under a second of retries (production: 1 s doubling to 30 s).
        registry.add("app.kafka.retry.outage.initial-interval", () -> "20ms");
        registry.add("app.kafka.retry.outage.max-interval", () -> "100ms");
    }

    @BeforeAll
    static void brokerOrSkip() {
        if (BOOTSTRAP == null) {
            unavailable("KAFKA_BOOTSTRAP_SERVERS is not set");
        }
        try (AdminClient admin = admin()) {
            admin.describeCluster().nodes().get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            unavailable("the broker at " + BOOTSTRAP + " does not answer: " + e.getClass().getSimpleName());
        }
    }

    @BeforeEach
    void createTopicsAndEmptyTables() throws Exception {
        Names names = NAMES.get();
        try (AdminClient admin = admin()) {
            admin.createTopics(List.of(
                    new NewTopic(names.jobs(), 1, (short) 1),
                    new NewTopic(names.dlq(), 1, (short) 1),
                    new NewTopic(names.applications(), 1, (short) 1))).all().get(WAIT.toSeconds(), TimeUnit.SECONDS);
        }
        jdbc.sql("TRUNCATE outbox, processed_events, applications, known_jobs").update();
    }

    @AfterEach
    void stopListenersDeleteGroupAndTopics() {
        Names names = NAMES.get();
        try {
            listeners.stop();
            try (AdminClient admin = admin()) {
                try {
                    admin.deleteConsumerGroups(List.of(names.group())).all().get(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // the group may never have been created
                }
                List<String> failed = new ArrayList<>();
                for (String topic : List.of(names.jobs(), names.dlq(), names.applications())) {
                    try {
                        admin.deleteTopics(List.of(topic)).all().get(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        if (!(e.getCause() instanceof UnknownTopicOrPartitionException)) {
                            failed.add(topic + " (" + e.getClass().getSimpleName() + ")");
                        }
                    }
                }
                if (!failed.isEmpty()) {
                    throw new IllegalStateException("could not delete test topics: " + failed);
                }
            }
        } finally {
            NAMES.set(Names.fresh());
        }
    }

    @Test
    void jobCreatedRecordAppearsInKnownJobs() throws Exception {
        Names names = NAMES.get();
        UUID job = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        produce(names.jobs(), job.toString(), envelope("job.created", job, owner, "open"), traceparentHeader());

        await("the job in known_jobs", () -> knownJobCount(job, owner, "open") == 1);
        await("the group to commit offset 1", () -> committedQuietly(names.group(), names.jobs()) == 1);
    }

    @Test
    void duplicateRecordIsIgnored() throws Exception {
        Names names = NAMES.get();
        UUID job = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        byte[] created = envelope("job.created", job, owner, "open");
        produce(names.jobs(), job.toString(), created, traceparentHeader());
        produce(names.jobs(), job.toString(), created, traceparentHeader());

        await("both records consumed", () -> committedQuietly(names.group(), names.jobs()) == 2);

        assertThat(jdbc.sql("SELECT count(*) FROM processed_events").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM known_jobs").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void junkGoesToTheDlqByteExactWithTheContractHeadersAndTheConsumerContinues() throws Exception {
        Names names = NAMES.get();
        byte[] junk = {(byte) 0xFF, (byte) 0xFE, 'j', 'u', 'n', 'k'};
        produce(names.jobs(), "junk-key", junk, null);

        ConsumerRecord<String, byte[]> dead = readUntil(names.dlq(), record -> true);

        assertThat(scripted.calls()).as("poison is not retried: the DLQ record came from the first call").isEqualTo(1);
        assertThat(dead.value()).isEqualTo(junk);
        assertThat(dead.key()).isEqualTo("junk-key");
        Map<String, String> headers = headersOf(dead);
        assertThat(headers.keySet()).containsExactlyInAnyOrder("x-original-topic", "x-original-partition",
                "x-original-offset", "x-error", "x-attempts");
        assertThat(headers).containsEntry("x-original-topic", names.jobs())
                .containsEntry("x-original-partition", "0")
                .containsEntry("x-original-offset", "0")
                .containsEntry("x-error", "PoisonMessageException")
                .containsEntry("x-attempts", "1");
        await("the offset to advance after the DLQ publish", () -> committedQuietly(names.group(), names.jobs()) == 1);

        UUID job = UUID.randomUUID();
        produce(names.jobs(), job.toString(), envelope("job.created", job, UUID.randomUUID(), "open"), null);
        await("a valid record after the junk", () -> knownJobCount(job) == 1);
        assertThat(scripted.calls()).isEqualTo(2);
    }

    @Test
    void aDatabaseOutageIsRetriedWithoutEndAndNeverReachesTheDlq() throws Exception {
        Names names = NAMES.get();
        scripted.script(call -> call <= 6 ? new CannotGetJdbcConnectionException("database unreachable") : null);
        UUID job = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        produce(names.jobs(), job.toString(), envelope("job.created", job, owner, "open"), traceparentHeader());

        await("the job in known_jobs after the outage", () -> knownJobCount(job, owner, "open") == 1);
        await("the group to commit offset 1", () -> committedQuietly(names.group(), names.jobs()) == 1);
        assertThat(scripted.calls()).isEqualTo(7);
        assertThat(scripted.committedDuringFailures()).as("no offset advance during the outage").doesNotContain(1L);
        assertThat(readFor(names.dlq(), Duration.ofSeconds(2))).as("nothing on the DLQ topic").isEmpty();
    }

    @Test
    void aRecordFailureIsRetriedThreeTimesThenGoesToTheDlqWithAttempts4() throws Exception {
        Names names = NAMES.get();
        scripted.script(call -> new IllegalStateException("record cannot be applied"));
        UUID job = UUID.randomUUID();
        byte[] created = envelope("job.created", job, UUID.randomUUID(), "open");

        produce(names.jobs(), job.toString(), created, traceparentHeader());

        ConsumerRecord<String, byte[]> dead = readUntil(names.dlq(), record -> true);
        assertThat(dead.value()).isEqualTo(created);
        assertThat(headersOf(dead)).containsEntry("x-error", "IllegalStateException")
                .containsEntry("x-attempts", "4");
        await("the offset to advance after the DLQ publish", () -> committedQuietly(names.group(), names.jobs()) == 1);
        assertThat(scripted.calls()).isEqualTo(4);
    }

    @Test
    void aFatalDefaultExceptionIsNotRetriedAndGoesToTheDlqWithAttempts1() throws Exception {
        Names names = NAMES.get();
        scripted.script(call -> new ClassCastException("not a job event"));
        UUID job = UUID.randomUUID();
        byte[] created = envelope("job.created", job, UUID.randomUUID(), "open");

        produce(names.jobs(), job.toString(), created, traceparentHeader());

        ConsumerRecord<String, byte[]> dead = readUntil(names.dlq(), record -> true);
        assertThat(headersOf(dead)).containsEntry("x-error", "ClassCastException")
                .containsEntry("x-attempts", "1");
        await("the offset to advance after the DLQ publish", () -> committedQuietly(names.group(), names.jobs()) == 1);
        assertThat(scripted.calls()).isEqualTo(1);
    }

    /** The processor the listener calls in these tests: fails as the script says, otherwise the real processor. */
    static class ScriptedProcessor extends JobEventProcessor {

        private final AtomicInteger calls = new AtomicInteger();
        private final List<Long> committedDuringFailures = new CopyOnWriteArrayList<>();
        private volatile IntFunction<RuntimeException> script = call -> null;

        ScriptedProcessor(JdbcClient jdbc) {
            super(jdbc);
        }

        void script(IntFunction<RuntimeException> script) {
            this.script = script;
        }

        int calls() {
            return calls.get();
        }

        List<Long> committedDuringFailures() {
            return committedDuringFailures;
        }

        @Override
        public Outcome process(ConsumerRecord<String, byte[]> record) {
            int call = calls.incrementAndGet();
            RuntimeException failure = script.apply(call);
            if (failure != null) {
                committedDuringFailures.add((long) committedQuietly(NAMES.get().group(), NAMES.get().jobs()));
                throw failure;
            }
            return super.process(record);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ScriptedProcessorConfig {

        @Bean
        @Primary
        ScriptedProcessor scriptedProcessor(JdbcClient jdbc) {
            return new ScriptedProcessor(jdbc);
        }
    }

    @Test
    void applicationWriteIsPublishedAndConsumedBackWithExactlyOneTraceparent() throws Exception {
        Names names = NAMES.get();
        UUID job = UUID.randomUUID();
        UUID recruiter = UUID.randomUUID();
        jdbc.sql("INSERT INTO known_jobs (job_id, owner_id, status) VALUES (:job, :owner, 'open')")
                .param("job", job).param("owner", recruiter).update();
        ApplicationRecord application;
        Span span = Span.wrap(SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault()));
        try (Scope ignored = span.makeCurrent()) {
            application = service.apply(UUID.randomUUID(), job);
        }
        String stored = jdbc.sql("SELECT traceparent FROM outbox WHERE aggregate_id = :id")
                .param("id", application.id()).query(String.class).single();
        assertThat(stored).isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");

        ConsumerRecord<String, byte[]> published = readUntil(names.applications(),
                record -> application.id().toString().equals(record.key()));

        List<Header> traceparents = new ArrayList<>();
        published.headers().headers("traceparent").forEach(traceparents::add);
        assertThat(traceparents).hasSize(1);
        assertThat(new String(traceparents.get(0).value(), StandardCharsets.UTF_8)).isEqualTo(stored);
        assertThat(headersOf(published)).containsEntry("content-type", "application/json");
        assertThat(JSON.readTree(published.value()).get("type").asText()).isEqualTo("application.submitted");
    }

    /** Waits until the condition holds, or fails with what was awaited. */
    static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out after " + WAIT + " waiting for " + what);
            }
            Thread.sleep(200);
        }
    }

    private long knownJobCount(UUID job) {
        return jdbc.sql("SELECT count(*) FROM known_jobs WHERE job_id = :job").param("job", job)
                .query(Long.class).single();
    }

    private long knownJobCount(UUID job, UUID owner, String status) {
        return jdbc.sql("SELECT count(*) FROM known_jobs WHERE job_id = :job AND owner_id = :owner AND status = :status")
                .param("job", job).param("owner", owner).param("status", status).query(Long.class).single();
    }

    /** The committed offset of the group on partition 0 of the topic, or -1 when none is committed yet. */
    static long committed(String group, String topic) throws Exception {
        try (AdminClient admin = admin()) {
            Map<TopicPartition, OffsetAndMetadata> offsets = admin.listConsumerGroupOffsets(group)
                    .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
            OffsetAndMetadata offset = offsets.get(new TopicPartition(topic, 0));
            return offset == null ? -1 : offset.offset();
        }
    }

    /** For polling: an admin error reads as "not committed yet" (the await times out with its own message). */
    static long committedQuietly(String group, String topic) {
        try {
            return committed(group, topic);
        } catch (Exception e) {
            return -2;
        }
    }

    /** Reads the topic from the beginning with a fresh group until a record matches. */
    static ConsumerRecord<String, byte[]> readUntil(String topic, Predicate<ConsumerRecord<String, byte[]>> match)
            throws Exception {
        try (KafkaConsumer<String, byte[]> consumer = readerFrom(topic)) {
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (System.nanoTime() < deadline) {
                ConsumerRecords<String, byte[]> batch = consumer.poll(Duration.ofMillis(300));
                for (ConsumerRecord<String, byte[]> record : batch) {
                    if (match.test(record)) {
                        return record;
                    }
                }
            }
        }
        throw new AssertionError("no matching record on " + topic + " within " + WAIT);
    }

    /** Every record that the topic holds within the window, read from the beginning with a fresh group. */
    static List<ConsumerRecord<String, byte[]>> readFor(String topic, Duration window) throws Exception {
        List<ConsumerRecord<String, byte[]>> found = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> consumer = readerFrom(topic)) {
            long deadline = System.nanoTime() + window.toNanos();
            while (System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(200)).forEach(found::add);
            }
        }
        return found;
    }

    private static KafkaConsumer<String, byte[]> readerFrom(String topic) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "it.reader." + UUID.randomUUID());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(props, new StringDeserializer(),
                new ByteArrayDeserializer());
        consumer.assign(List.of(new TopicPartition(topic, 0)));
        consumer.seekToBeginning(List.of(new TopicPartition(topic, 0)));
        return consumer;
    }

    static void produce(String topic, String key, byte[] value, Header traceparent) throws Exception {
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(producerProps(), new StringSerializer(),
                new ByteArraySerializer())) {
            List<Header> headers = new ArrayList<>();
            if (traceparent != null) {
                headers.add(traceparent);
            }
            producer.send(new ProducerRecord<>(topic, null, key, value, headers)).get(10, TimeUnit.SECONDS);
        }
    }

    static Header traceparentHeader() {
        return new RecordHeader("traceparent",
                ("00-" + TRACE_ID + "-" + SPAN_ID + "-01").getBytes(StandardCharsets.UTF_8));
    }

    static Map<String, String> headersOf(ConsumerRecord<String, byte[]> record) {
        Map<String, String> out = new HashMap<>();
        for (Header header : record.headers()) {
            out.put(header.key(), new String(header.value(), StandardCharsets.UTF_8));
        }
        return out;
    }

    /** A jobs.events envelope (service-contract section 1) with the Jobs snapshot as data. */
    static byte[] envelope(String type, UUID job, UUID owner, String status) throws Exception {
        ObjectNode data = JSON.createObjectNode();
        data.put("id", job.toString());
        data.put("owner_id", owner.toString());
        data.put("title", "t");
        data.put("status", status);
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("id", UUID.randomUUID().toString());
        envelope.put("type", type);
        envelope.put("version", 1);
        envelope.put("occurred_at", Instant.now().toString());
        envelope.putNull("trace_id");
        envelope.set("data", data);
        return JSON.writeValueAsBytes(envelope);
    }

    private static Map<String, Object> producerProps() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        return props;
    }

    static AdminClient admin() {
        Map<String, Object> props = new HashMap<>();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP);
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000);
        props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10000);
        return AdminClient.create(props);
    }

    /** Skips the class loudly, or fails it when the broker is required. */
    private static void unavailable(String reason) {
        if (REQUIRED) {
            throw new AssertionError("KafkaIT is required (APPLICATIONS_KAFKA_IT_REQUIRED=1) but " + reason);
        }
        System.err.println("KafkaIT SKIPPED: " + reason);
        assumeTrue(false, "KafkaIT skipped: " + reason);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
