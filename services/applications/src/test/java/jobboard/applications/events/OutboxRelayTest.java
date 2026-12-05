package jobboard.applications.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import jobboard.applications.DbTest;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The relay against Postgres with a fake publisher: order, headers, failures, overlap, lifecycle. */
@Tag("integration")
class OutboxRelayTest extends DbTest {

    static final String TOPIC = "applications.events";
    static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ExecutorService threads = Executors.newCachedThreadPool();

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void publishesPendingRowsInSeqOrderAndMarksThemPublished() throws Exception {
        RecordingPublisher publisher = new RecordingPublisher();
        for (int i = 0; i < 5; i++) {
            insertRow(null);
        }

        int published = relay(publisher).runOnce();

        assertThat(published).isEqualTo(5);
        assertThat(publisher.sent).hasSize(5);
        assertThat(publisher.sent.stream().map(RecordingPublisher.Sent::key)).containsExactlyElementsOf(
                jdbc.sql("SELECT aggregate_id::text FROM outbox ORDER BY seq").query(String.class).list());
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single())
                .isZero();
    }

    @Test
    void headersCarryTheStoredTraceparentAndTheJsonContentType() throws Exception {
        insertRow(TRACEPARENT);
        insertRow(null);
        RecordingPublisher publisher = new RecordingPublisher();

        relay(publisher).runOnce();

        assertThat(publisher.sent).hasSize(2);
        RecordingPublisher.Sent first = publisher.sent.get(0);
        assertThat(first.topic()).isEqualTo(TOPIC);
        assertThat(first.headers()).containsEntry("traceparent", TRACEPARENT)
                .containsEntry("content-type", "application/json");
        assertThat(JSON.readTree(first.value()).get("type").asString()).isEqualTo("application.submitted");
        assertThat(publisher.sent.get(1).headers()).doesNotContainKey("traceparent")
                .containsEntry("content-type", "application/json");
    }

    @Test
    void aFailureOnRowThreeStopsTheBatchKeepsRowsOneAndTwoAndLeavesRowsFourAndFiveUnpublished() throws Exception {
        for (int i = 0; i < 5; i++) {
            insertRow(null);
        }
        RecordingPublisher publisher = new RecordingPublisher();
        publisher.failure = call -> call == 3 ? new RecordTooLargeException("too large") : null;

        assertThat(relay(publisher).runOnce()).isEqualTo(2);

        assertThat(publisher.calls.get()).isEqualTo(3);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL").query(Long.class).single())
                .isEqualTo(2);
        assertThat(jdbc.sql("SELECT attempts FROM outbox ORDER BY seq OFFSET 2 LIMIT 1").query(Integer.class).single())
                .isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts = 0")
                .query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT last_error FROM outbox ORDER BY seq OFFSET 2 LIMIT 1").query(String.class).single())
                .contains("too large");
    }

    @Test
    void twoRelaysNeverOverlapWhileOneHoldsTheLock() throws Exception {
        insertRow(null);
        insertRow(null);
        RecordingPublisher blocking = new RecordingPublisher();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blocking.blocker = () -> {
            entered.countDown();
            awaitQuietly(release);
        };
        RecordingPublisher second = new RecordingPublisher();
        OutboxRelay first = relay(blocking);
        Future<Integer> running = threads.submit(first::runOnce);
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

        int secondCycle = relay(second).runOnce();
        release.countDown();

        assertThat(secondCycle).isZero();
        assertThat(second.sent).isEmpty();
        assertThat(running.get(10, TimeUnit.SECONDS)).isEqualTo(2);
        assertThat(blocking.maxInFlight.get()).isEqualTo(1);
        assertThat(blocking.sent).hasSize(2);
    }

    @Test
    void thirtySystemicErrorsLeaveAttemptsAtZeroAndResetTheProducerEachTime() throws Exception {
        insertRow(null);
        RecordingPublisher publisher = new RecordingPublisher();
        publisher.failure = call -> new TimeoutException("broker not reachable");
        OutboxRelay relay = relay(publisher);

        for (int i = 0; i < 30; i++) {
            assertThat(relay.runOnce()).isZero();
        }

        assertThat(jdbc.sql("SELECT attempts FROM outbox").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT last_error FROM outbox").query(String.class).single())
                .contains("broker not reachable");
        assertThat(publisher.resets.get()).isEqualTo(30);
    }

    @Test
    void perRecordErrorsCountOneAttemptEachCycle() throws Exception {
        insertRow(null);
        RecordingPublisher publisher = new RecordingPublisher();
        publisher.failure = call -> new RecordTooLargeException("too large");
        OutboxRelay relay = relay(publisher);

        for (int i = 0; i < 3; i++) {
            relay.runOnce();
        }

        assertThat(jdbc.sql("SELECT attempts FROM outbox").query(Integer.class).single()).isEqualTo(3);
        assertThat(publisher.resets.get()).isZero();
    }

    @Test
    void stopAndWaitWaitsForTheInFlightBatchAndTheCommitAfterIt() throws Exception {
        insertRow(null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingPublisher publisher = new RecordingPublisher();
        publisher.blocker = () -> {
            entered.countDown();
            awaitQuietly(release);
        };
        OutboxRelay relay = relay(publisher);
        relay.start();
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        threads.submit(() -> {
            Thread.sleep(300);
            release.countDown();
            return null;
        });

        boolean stopped = relay.stopAndWait(Duration.ofSeconds(10));

        assertThat(stopped).isTrue();
        assertThat(relay.isAlive()).isFalse();
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL").query(Long.class).single())
                .isEqualTo(1);
    }

    @Test
    void aStopDuringABatchPublishesNothingMoreAndLeavesTheRestPending() throws Exception {
        for (int i = 0; i < 5; i++) {
            insertRow(null);
        }
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingPublisher publisher = new RecordingPublisher();
        publisher.blocker = () -> {
            if (publisher.calls.get() == 1) {
                entered.countDown();
                awaitQuietly(release);
            }
        };
        OutboxRelay relay = relay(publisher);
        relay.start();
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        threads.submit(() -> {
            Thread.sleep(300);
            release.countDown();
            return null;
        });

        boolean stopped = relay.stopAndWait(Duration.ofSeconds(10));
        int callsAtStop = publisher.calls.get();
        Thread.sleep(200);

        assertThat(stopped).isTrue();
        assertThat(callsAtStop).isEqualTo(1);
        assertThat(publisher.calls.get()).isEqualTo(callsAtStop);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts = 0")
                .query(Long.class).single()).isEqualTo(5);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE last_error IS NOT NULL").query(Long.class).single())
                .isZero();
        assertThat(publisher.resets.get()).isZero();
    }

    @Test
    void aClosedPublisherDuringABatchRollsItBackWithoutCountingAnAttempt() throws Exception {
        insertRow(null);
        insertRow(null);
        RecordingPublisher publisher = new RecordingPublisher();
        publisher.failure = call -> new IllegalStateException("publisher closed");

        assertThat(relay(publisher).runOnce()).isZero();

        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts = 0 "
                + "AND last_error IS NULL").query(Long.class).single()).isEqualTo(2);
        assertThat(publisher.resets.get()).isZero();
    }

    @Test
    void aLoopThatDiesOnAnErrorIsNotAlive() throws Exception {
        insertRow(null);
        RecordingPublisher publisher = new RecordingPublisher();
        publisher.failure = call -> {
            throw new AssertionError("fatal in the loop");
        };
        OutboxRelay relay = relay(publisher);

        relay.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (relay.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }

        assertThat(relay.isAlive()).isFalse();
    }

    private OutboxRelay relay(EventPublisher publisher) {
        return new OutboxRelay(dataSource, publisher, TOPIC, Duration.ofMillis(10));
    }

    /** One pending outbox row, as the business transaction writes it. */
    private void insertRow(String traceparent) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO outbox (id, aggregate_id, type, payload, traceparent) "
                        + "VALUES (:id, :aggregate, 'application.submitted', CAST(:payload AS jsonb), :traceparent)")
                .param("id", id).param("aggregate", UUID.randomUUID())
                .param("payload", "{\"id\":\"" + id + "\",\"type\":\"application.submitted\",\"version\":1}")
                .param("traceparent", traceparent).update();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Records every publish; failures and blocking are scripted per call. */
    static class RecordingPublisher implements EventPublisher {

        record Sent(String topic, String key, String value, Map<String, String> headers) {
        }

        final List<Sent> sent = new CopyOnWriteArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger resets = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        volatile IntFunction<RuntimeException> failure = call -> null;
        volatile Runnable blocker = () -> { };

        @Override
        public void publish(String topic, String key, String value, Map<String, String> headers) {
            int call = calls.incrementAndGet();
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                blocker.run();
                RuntimeException error = failure.apply(call);
                if (error != null) {
                    throw error;
                }
                sent.add(new Sent(topic, key, value, Map.copyOf(headers)));
            } finally {
                inFlight.decrementAndGet();
            }
        }

        @Override
        public void reset() {
            resets.incrementAndGet();
        }

        @Override
        public void close() {
        }
    }
}
