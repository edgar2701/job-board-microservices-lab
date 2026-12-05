package jobboard.applications.events;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.apache.kafka.common.InvalidRecordException;
import org.apache.kafka.common.errors.CorruptRecordException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Publishes pending outbox rows to the applications topic in seq order (service-contract section 1, the simple version).
 *
 * One transaction per batch of up to 50 rows, under the transaction-scoped advisory lock 7004 so one relay runs at a
 * time. Rows publish in order; the batch stops at the first failure; successes are marked and the batch commits.
 * Per-record errors count an attempt and never stop the relay; systemic errors (broker, network, timeouts) count
 * nothing, set last_error, reset the producer and back off. There is no quarantine and no retention.
 *
 * The loop runs on its own thread. A stop request is checked before every row: the batch in flight rolls back before its
 * next publish, so nothing is published after a stop was reported done, and rows not yet published stay pending with
 * their attempts unchanged. {@link #stop(Runnable)} waits up to 10 s for the row in flight, then closes the publisher;
 * a batch that does not finish in time is logged at ERROR.
 */
public class OutboxRelay implements SmartLifecycle {

    static final long LOCK_KEY = 7004L;
    static final int BATCH_SIZE = 50;
    static final int MAX_ERROR_TEXT = 500;
    static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private static final Logger LOG = LoggerFactory.getLogger("jobboard.applications.relay");
    private static final Duration LOG_EVERY = Duration.ofMinutes(1);

    private final DataSource ds;
    private final EventPublisher publisher;
    private final String topic;
    private final Duration transientBackoff;
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private volatile boolean stopping;
    /** Set by runOnce: the last cycle hit a systemic publish failure, so the loop waits the backoff. */
    private volatile boolean lastCycleSystemic;
    private Thread thread;
    private Instant nextSystemicLog = Instant.MIN;
    private Instant nextRecordLog = Instant.MIN;
    private Instant nextCycleLog = Instant.MIN;

    public OutboxRelay(DataSource ds, EventPublisher publisher, String topic, Duration transientBackoff) {
        this.ds = ds;
        this.publisher = publisher;
        this.topic = topic;
        this.transientBackoff = transientBackoff;
    }

    /**
     * One batch in one transaction. Returns the number of rows marked published. Throws SQLException when the database
     * fails; the batch is rolled back then. A shutdown while publishing rolls the batch back and returns 0.
     */
    public int runOnce() throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            Outcome outcome;
            try {
                outcome = cycle(c);
                c.commit();
            } catch (StopRequested e) {
                rollbackQuietly(c);
                LOG.info("outbox relay stopping, batch rolled back before its next row");
                return 0;
            } catch (ShutdownAbort e) {
                rollbackQuietly(c);
                LOG.info("outbox relay stopping, batch rolled back after {}", e.getCause().getClass().getName());
                stopping = true;
                return 0;
            } catch (Throwable t) {
                rollbackQuietly(c);
                throw t;
            }
            lastCycleSystemic = outcome.systemic();
            if (outcome.systemic()) {
                resetPublisher();
            }
            return outcome.published();
        }
    }

    private Outcome cycle(Connection c) throws SQLException {
        if (!tryLock(c)) {
            return new Outcome(0, false);
        }
        List<Pending> batch = selectBatch(c);
        List<Long> done = new ArrayList<>();
        Pending failedRow = null;
        RuntimeException failure = null;
        for (Pending row : batch) {
            if (stopping) {
                throw new StopRequested();
            }
            try {
                publisher.publish(topic, row.aggregateId(), row.payload(), headersOf(row));
                done.add(row.seq());
            } catch (RuntimeException e) {
                if (isShutdown(e)) {
                    throw new ShutdownAbort(e);
                }
                failedRow = row;
                failure = e;
                break;
            }
        }
        markPublished(c, done);
        boolean systemic = false;
        if (failure != null) {
            FailureKind kind = classify(failure);
            systemic = kind == FailureKind.SYSTEMIC;
            recordFailure(c, failedRow, failure, kind);
        }
        return new Outcome(done.size(), systemic);
    }

    /** Asks the publisher for a fresh producer; a failing reset is logged by class and never ends the loop. */
    private void resetPublisher() {
        try {
            publisher.reset();
        } catch (RuntimeException e) {
            LOG.warn("publisher reset failed: {}", e.getClass().getName());
        }
    }

    @Override
    public synchronized void start() {
        if (thread != null) {
            return;
        }
        thread = new Thread(this::loop, "outbox-relay");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        while (!stopping) {
            Duration pause = POLL_INTERVAL;
            try {
                runOnce();
                if (lastCycleSystemic) {
                    pause = transientBackoff;
                }
            } catch (SQLException | RuntimeException e) {
                pause = transientBackoff;
                logCycleFailure(e);
            }
            if (stopping) {
                break;
            }
            try {
                stopSignal.await(pause.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    @Override
    public void stop() {
        stop(() -> { });
    }

    /**
     * Stops the loop and waits up to 10 s for the batch in flight, then closes the publisher. A batch that is still
     * running after the wait is logged at ERROR; the publisher is closed anyway, so that batch rolls back.
     */
    @Override
    public void stop(Runnable callback) {
        try {
            if (!stopAndWait(STOP_TIMEOUT)) {
                LOG.error("outbox relay batch did not finish within {} s; closing the producer", STOP_TIMEOUT.toSeconds());
            }
            publisher.close();
        } catch (RuntimeException e) {
            LOG.warn("publisher close failed: {}", e.getClass().getName());
        } finally {
            callback.run();
        }
    }

    /** Asks the loop to stop after its current cycle and waits up to [timeout] for it. True when the loop has ended. */
    public boolean stopAndWait(Duration timeout) {
        stopping = true;
        stopSignal.countDown();
        Thread running;
        synchronized (this) {
            running = thread;
        }
        if (running == null) {
            return true;
        }
        try {
            running.join(timeout.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !running.isAlive();
    }

    /** True while the loop thread runs. False before start, after stop, and after the loop died. */
    public boolean isAlive() {
        Thread running;
        synchronized (this) {
            running = thread;
        }
        return running != null && running.isAlive();
    }

    @Override
    public boolean isRunning() {
        return isAlive() && !stopping;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    private boolean tryLock(Connection c) throws SQLException {
        try (PreparedStatement st = c.prepareStatement("SELECT pg_try_advisory_xact_lock(" + LOCK_KEY + ")");
                ResultSet rs = st.executeQuery()) {
            return rs.next() && rs.getBoolean(1);
        }
    }

    private List<Pending> selectBatch(Connection c) throws SQLException {
        try (PreparedStatement st = c.prepareStatement(
                "SELECT seq, aggregate_id::text, traceparent, payload::text FROM outbox "
                        + "WHERE published_at IS NULL ORDER BY seq LIMIT ?")) {
            st.setInt(1, BATCH_SIZE);
            try (ResultSet rs = st.executeQuery()) {
                List<Pending> rows = new ArrayList<>();
                while (rs.next()) {
                    rows.add(new Pending(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
                }
                return rows;
            }
        }
    }

    private void markPublished(Connection c, List<Long> seqs) throws SQLException {
        if (seqs.isEmpty()) {
            return;
        }
        try (PreparedStatement st = c.prepareStatement(
                "UPDATE outbox SET published_at = now(), last_error = NULL WHERE seq = ?")) {
            for (long seq : seqs) {
                st.setLong(1, seq);
                st.addBatch();
            }
            st.executeBatch();
        }
    }

    /** Per-record failures count an attempt; systemic ones do not. Both set last_error (text only, never the payload). */
    private void recordFailure(Connection c, Pending row, RuntimeException e, FailureKind kind) throws SQLException {
        String reason = truncate(e.getClass().getSimpleName() + ": " + e.getMessage());
        String sql = kind == FailureKind.PER_RECORD
                ? "UPDATE outbox SET attempts = attempts + 1, last_error = ? WHERE seq = ?"
                : "UPDATE outbox SET last_error = ? WHERE seq = ?";
        try (PreparedStatement st = c.prepareStatement(sql)) {
            st.setString(1, reason);
            st.setLong(2, row.seq());
            st.executeUpdate();
        }
        if (kind == FailureKind.PER_RECORD) {
            if (!Instant.now().isBefore(nextRecordLog)) {
                nextRecordLog = Instant.now().plus(LOG_EVERY);
                LOG.warn("outbox publish failed for seq={}: {}", row.seq(), reason);
            }
        } else if (!Instant.now().isBefore(nextSystemicLog)) {
            nextSystemicLog = Instant.now().plus(LOG_EVERY);
            LOG.error("outbox publish failing with a systemic error (not counted, retrying): {}", reason);
        }
    }

    /** One WARN a minute for a failed cycle; the text is the exception class and message, never the payload. */
    private void logCycleFailure(Exception e) {
        if (!Instant.now().isBefore(nextCycleLog)) {
            nextCycleLog = Instant.now().plus(LOG_EVERY);
            LOG.warn("outbox relay cycle failed: {}: {}", e.getClass().getName(), e.getMessage());
        }
    }

    private Map<String, String> headersOf(Pending row) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (row.traceparent() != null) {
            headers.put("traceparent", row.traceparent());
        }
        headers.put("content-type", "application/json");
        return headers;
    }

    static FailureKind classify(Throwable e) {
        for (Throwable cur : causeChain(e)) {
            if (cur instanceof RecordTooLargeException || cur instanceof SerializationException
                    || cur instanceof InvalidRecordException || cur instanceof CorruptRecordException) {
                return FailureKind.PER_RECORD;
            }
        }
        return FailureKind.SYSTEMIC;
    }

    /** A closed producer or publisher, or an interrupted publishing thread, means shutdown, not a bad row. */
    static boolean isShutdown(Throwable e) {
        for (Throwable cur : causeChain(e)) {
            if (cur instanceof InterruptException || cur instanceof InterruptedException
                    || (cur instanceof IllegalStateException && cur.getMessage() != null
                        && (cur.getMessage().contains("producer has been closed")
                            || cur.getMessage().equals(KafkaEventPublisher.CLOSED_MESSAGE)))) {
                return true;
            }
        }
        return false;
    }

    /** The throwable and its causes, each once; a cycle in the chain ends the walk. */
    static List<Throwable> causeChain(Throwable e) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable cur = e; cur != null && !chain.contains(cur); cur = cur.getCause()) {
            chain.add(cur);
        }
        return chain;
    }

    private static void rollbackQuietly(Connection c) {
        try {
            c.rollback();
        } catch (SQLException e) {
            LOG.warn("outbox rollback failed: {}", e.getClass().getName());
        }
    }

    private static String truncate(String text) {
        return text.length() <= MAX_ERROR_TEXT ? text : text.substring(0, MAX_ERROR_TEXT);
    }

    enum FailureKind { PER_RECORD, SYSTEMIC }

    private record Outcome(int published, boolean systemic) {
    }

    private record Pending(long seq, String aggregateId, String traceparent, String payload) {
    }

    /** Thrown before a row when a stop was requested: the batch rolls back; no row is counted as a failure. */
    private static final class StopRequested extends RuntimeException {
        StopRequested() {
            super("stop requested", null, false, false);
        }
    }

    /** Thrown inside the batch when the producer was closed or the thread interrupted: the batch rolls back. */
    private static final class ShutdownAbort extends RuntimeException {
        ShutdownAbort(RuntimeException cause) {
            super(cause);
        }
    }
}
