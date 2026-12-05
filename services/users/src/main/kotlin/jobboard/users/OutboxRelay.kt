package jobboard.users

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.InvalidRecordException
import org.apache.kafka.common.errors.InterruptException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.CorruptRecordException
import org.apache.kafka.common.errors.SerializationException as KafkaSerializationException
import org.apache.kafka.common.header.internals.RecordHeader
import org.apache.kafka.common.serialization.StringSerializer
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration as JavaDuration
import java.time.Instant
import java.util.concurrent.ExecutionException
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Publishes one message and blocks until the broker acknowledges it. Throws on failure.
 * [reset] is called by the relay after a systemic failure; the default does nothing.
 */
interface EventPublisher {
    fun publish(topic: String, key: String, value: String, headers: Map<String, String>)

    /** Asked by the relay after a systemic failure (auth, invalid topic, producer fencing, transport). No-op by default. */
    fun reset() {}
}

/** The producer settings of the Users service. Kafka rejects `delivery.timeout.ms < linger.ms + request.timeout.ms`. */
internal fun producerProperties(bootstrap: String): Map<String, Any> = mapOf(
    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap,
    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
    ProducerConfig.ACKS_CONFIG to "all",
    ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to true,
    ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to 3000,
    ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to 8000,
    ProducerConfig.MAX_BLOCK_MS_CONFIG to 3000,
    ProducerConfig.LINGER_MS_CONFIG to 0,
)

/**
 * Kafka producer behind [EventPublisher]. The producer is created in the constructor (a bad configuration fails at
 * startup) and recreated lazily after [reset]. The field is guarded by [lock]. A publish that was already running on
 * the producer that [reset] closes fails as a closed producer, which the relay reads as a shutdown; the relay never
 * calls [reset] while it publishes, so this does not happen in the service.
 */
class KafkaEventPublisher(private val bootstrap: String) : EventPublisher, AutoCloseable {
    private val lock = Any()
    private var producer: KafkaProducer<String, String>? = KafkaProducer(producerProperties(bootstrap))

    private fun current(): KafkaProducer<String, String> = synchronized(lock) {
        producer ?: KafkaProducer<String, String>(producerProperties(bootstrap)).also { producer = it }
    }

    override fun publish(topic: String, key: String, value: String, headers: Map<String, String>) {
        val record = ProducerRecord(
            topic,
            null,
            key,
            value,
            headers.map { (name, v) -> RecordHeader(name, v.toByteArray(Charsets.UTF_8)) },
        )
        try {
            current().send(record).get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /** Closes the current producer; the next publish creates a fresh one. Thread-safe. */
    override fun reset() {
        val old = synchronized(lock) { producer.also { producer = null } }
        old?.close(JavaDuration.ofSeconds(5))
    }

    override fun close() = reset()
}

/** How a failed publish is counted. */
internal enum class FailureKind {
    /** Counts an attempt; quarantined at the relay's MAX_ATTEMPTS. The fault is in the row. */
    PER_RECORD,

    /** Never counts an attempt; the fault is in the broker, the credentials or the producer, not in the row. */
    SYSTEMIC,
}

/**
 * Classifies a publish failure by its cause chain. A per-record error is one of: RecordTooLargeException, Kafka
 * SerializationException, InvalidRecordException, CorruptRecordException, or a kotlinx.serialization failure while
 * building the message. Everything else is systemic: retriable errors (timeouts, network, metadata), authorization,
 * invalid topic, producer fencing, and unknown KafkaExceptions.
 *
 * The per-record list is checked first because CorruptRecordException extends RetriableException in Kafka; it is named
 * per-record on purpose. Any other retriable error in the chain makes the failure systemic.
 */
internal fun classifyFailure(e: Throwable): FailureKind {
    val chain = causeChain(e)
    val perRecord = chain.any {
        it is RecordTooLargeException ||
            it is KafkaSerializationException ||
            it is InvalidRecordException ||
            it is CorruptRecordException ||
            it is kotlinx.serialization.SerializationException
    }
    return if (perRecord) FailureKind.PER_RECORD else FailureKind.SYSTEMIC
}

/** The throwable and its causes, each once; a cycle in the chain ends the walk. */
internal fun causeChain(e: Throwable): List<Throwable> {
    val seen = LinkedHashSet<Throwable>()
    var cur: Throwable? = e
    while (cur != null && seen.add(cur)) cur = cur.cause
    return seen.toList()
}

/**
 * Publishes pending outbox rows to [topic] in `seq` order.
 *
 * One transaction per batch on one pooled connection. A transaction-scoped advisory lock lets one relay
 * run at a time; a second relay skips the cycle. Rows publish in order and the batch stops at the first
 * failure: successes are marked, the failing row gets `last_error`, then the batch commits.
 *
 * - Per-record failure ([classifyFailure]): one attempt is counted. Rows with `attempts >= MAX_ATTEMPTS` are
 *   quarantined (skipped, logged at ERROR once a minute).
 * - Systemic failure: no attempt is counted and `last_error` is set. One ERROR a minute is logged with the exception
 *   class and message (never the payload), the loop backs off [transientBackoff], and the publisher is asked to reset.
 *
 * Delivery is at-least-once: a crash between publish and commit publishes the batch again.
 */
class OutboxRelay(
    private val ds: DataSource,
    private val publisher: EventPublisher,
    private val topic: String,
    private val clock: Clock,
    private val retention: Duration = 1.days,
    private val retentionEvery: Duration = 10.minutes,
    private val transientBackoff: Duration = 2.seconds,
) {
    private val log = LoggerFactory.getLogger("jobboard.users.relay")
    private var nextQuarantineLog: Instant = Instant.MIN
    private var nextPurge: Instant = Instant.MIN
    private var nextSystemicLog: Instant = Instant.MIN

    /** True when the last cycle ended with a systemic publish failure: the loop waits [transientBackoff]. */
    @Volatile private var lastCycleSystemic = false

    /** True when the last cycle failed outside the publish loop (a database error). */
    @Volatile private var lastCycleBroke = false

    /** Set by [stop] and by a shutdown-type failure: the loop exits after the current cycle. */
    @Volatile private var stopping = false
    private var job: Job? = null
    private var nextStackTraceLog: Instant = Instant.MIN

    /** How long the loop waits after the last cycle: the backoff after a systemic or database failure, else the poll interval. */
    internal fun pauseAfterCycle(): Duration = if (lastCycleSystemic || lastCycleBroke) transientBackoff else POLL_INTERVAL

    /** True while the loop runs. False before [start], after [stop], and after the loop died. */
    val isAlive: Boolean get() = job?.isActive == true

    /** Returns the number of rows published by this cycle. A shutdown rolls the batch back, returns 0 and stops the relay. */
    fun runOnce(): Int {
        var systemic = false
        val published = try {
            ds.inTransaction { conn ->
                lastCycleSystemic = false
                if (!tryLock(conn)) return@inTransaction 0
                val batch = selectBatch(conn)
                val done = ArrayList<Long>()
                var failure: Pair<Pending, Exception>? = null
                for (row in batch) {
                    try {
                        publisher.publish(topic, row.aggregateId, row.payload, headersOf(row))
                        done += row.seq
                    } catch (e: Exception) {
                        if (isShutdown(e)) throw ShutdownAbort(e)
                        failure = row to e
                        break
                    }
                }
                markPublished(conn, done)
                failure?.let { (row, e) ->
                    val kind = classifyFailure(e)
                    systemic = kind == FailureKind.SYSTEMIC
                    lastCycleSystemic = systemic
                    recordFailure(conn, row, e, kind)
                }
                logQuarantinedIfDue(conn)
                done.size
            }
        } catch (e: ShutdownAbort) {
            // The whole batch is rolled back: no row is marked, and no attempt or last_error is written.
            log.info("outbox relay stopping, batch rolled back after {}", e.cause?.javaClass?.name)
            stopping = true
            return 0
        }
        if (systemic) resetPublisher()
        return published
    }

    /** Asks the publisher for a fresh producer. A failing reset is logged by class only and never ends the loop. */
    private fun resetPublisher() {
        try {
            publisher.reset()
        } catch (e: Exception) {
            log.warn("publisher reset failed: {}", e.javaClass.name)
        }
    }

    /** Deletes published rows older than [retention]. Only this step deletes rows, never [runOnce]. */
    fun purgePublished(): Int {
        val cutoff = clock.instant().minusMillis(retention.inWholeMilliseconds)
        return ds.connection.use { c ->
            c.prepareStatement("DELETE FROM outbox WHERE published_at IS NOT NULL AND published_at < ?").use { st ->
                st.setTimestamp(1, Timestamp.from(cutoff))
                st.executeUpdate()
            }
        }
    }

    /**
     * Runs [cycle] until [stop] is called or [scope] is cancelled: every 500 ms after a healthy cycle, after
     * [transientBackoff] after a failed one. An Error or other failure that ends the loop is logged once at ERROR and
     * [isAlive] turns false; a stop or a cancellation is not logged.
     */
    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        val failure: Throwable? = try {
            while (isActive) {
                cycle()
                if (stopping) break
                delay(pauseAfterCycle())
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
        if (!stopping) {
            if (failure != null) {
                log.error("outbox relay loop stopped unexpectedly: {}", failure.javaClass.name, failure)
            } else {
                log.error("outbox relay loop ended without a stop request")
            }
        }
    }.also { job = it }

    /**
     * Stops the loop and waits up to [timeout] for the in-flight cycle. A blocked publish cannot be interrupted,
     * so a cycle that outlives the timeout keeps running; returns false in that case.
     */
    suspend fun stop(timeout: Duration): Boolean {
        stopping = true
        val running = job ?: return true
        return withTimeoutOrNull(timeout) { running.cancelAndJoin() } != null
    }

    /** One loop step: a batch, then the retention step when due. A failure is logged and paces the next step. */
    internal fun cycle() {
        lastCycleBroke = false
        try {
            runOnce()
        } catch (e: Exception) {
            lastCycleBroke = true
            logCycleFailure(e)
        }
        if (stopping) return
        if (clock.instant() >= nextPurge) {
            try {
                purgePublished()
            } catch (e: Exception) {
                log.error("outbox retention delete failed, retrying in ${retentionEvery.inWholeMinutes} min", e)
            }
            nextPurge = clock.instant().plusMillis(retentionEvery.inWholeMilliseconds)
        }
    }

    /** One WARN line per failed cycle; the stack trace is attached at most once a minute. */
    private fun logCycleFailure(e: Exception) {
        val message = "outbox relay cycle failed: {}: {}"
        if (stackTraceDue(clock.instant())) {
            log.warn(message, e.javaClass.name, e.message, e)
        } else {
            log.warn(message, e.javaClass.name, e.message)
        }
    }

    /** True at most once a minute: the first call, then each call at least a minute after the last true. */
    internal fun stackTraceDue(now: Instant): Boolean {
        if (now < nextStackTraceLog) return false
        nextStackTraceLog = now.plusMillis(1.minutes.inWholeMilliseconds)
        return true
    }

    /** True at most once a minute: gates the ERROR line of systemic publish failures. */
    internal fun systemicLogDue(now: Instant): Boolean {
        if (now < nextSystemicLog) return false
        nextSystemicLog = now.plusMillis(1.minutes.inWholeMilliseconds)
        return true
    }

    /** Thrown inside the batch transaction on shutdown, so [runOnce] rolls the batch back. */
    private class ShutdownAbort(cause: Exception) : RuntimeException(cause)

    private class Pending(val seq: Long, val aggregateId: String, val traceparent: String?, val payload: String)

    private fun headersOf(row: Pending): Map<String, String> = buildMap {
        row.traceparent?.let { put("traceparent", it) }
        put("content-type", "application/json")
    }

    private fun tryLock(conn: Connection): Boolean =
        conn.prepareStatement("SELECT pg_try_advisory_xact_lock($LOCK_KEY)").use { st ->
            st.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }

    private fun selectBatch(conn: Connection): List<Pending> =
        conn.prepareStatement(
            "SELECT seq, aggregate_id::text, traceparent, payload::text FROM outbox " +
                "WHERE published_at IS NULL AND attempts < ? ORDER BY seq LIMIT ?",
        ).use { st ->
            st.setInt(1, MAX_ATTEMPTS)
            st.setInt(2, BATCH_SIZE)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(Pending(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                    }
                }
            }
        }

    private fun markPublished(conn: Connection, seqs: List<Long>) {
        if (seqs.isEmpty()) return
        conn.prepareStatement("UPDATE outbox SET published_at = now() WHERE seq = ?").use { st ->
            for (seq in seqs) {
                st.setLong(1, seq)
                st.addBatch()
            }
            st.executeBatch()
        }
    }

    /**
     * A closed producer or an interrupted publishing thread means the service is shutting down, not that the row is bad.
     * Such a failure neither counts an attempt nor sets `last_error`.
     */
    private fun isShutdown(e: Throwable): Boolean = causeChain(e).any { cur ->
        cur is InterruptException || cur is InterruptedException ||
            (cur is IllegalStateException && cur.message?.contains("producer has been closed") == true)
    }

    /**
     * Per-record failures count an attempt; systemic ones do not. Both set `last_error` (the message only, never the
     * payload). Systemic failures are logged at ERROR at most once a minute; per-record failures at WARN.
     */
    private fun recordFailure(conn: Connection, row: Pending, e: Exception, kind: FailureKind) {
        val reason = (e.message ?: e.javaClass.simpleName).take(500)
        val sql = when (kind) {
            FailureKind.PER_RECORD -> "UPDATE outbox SET attempts = attempts + 1, last_error = ? WHERE seq = ?"
            FailureKind.SYSTEMIC -> "UPDATE outbox SET last_error = ? WHERE seq = ?"
        }
        conn.prepareStatement(sql).use { st ->
            st.setString(1, reason)
            st.setLong(2, row.seq)
            st.executeUpdate()
        }
        when (kind) {
            FailureKind.PER_RECORD -> log.warn("outbox publish failed for seq={}: {}", row.seq, reason)
            FailureKind.SYSTEMIC -> if (systemicLogDue(clock.instant())) {
                log.error("outbox publish failing with a systemic error (not counted, retrying): {}: {}", e.javaClass.name, reason)
            }
        }
    }

    private fun logQuarantinedIfDue(conn: Connection) {
        val now = clock.instant()
        if (now < nextQuarantineLog) return
        nextQuarantineLog = now.plusMillis(1.minutes.inWholeMilliseconds)
        val quarantined = conn.prepareStatement(
            "SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts >= ?",
        ).use { st ->
            st.setInt(1, MAX_ATTEMPTS)
            st.executeQuery().use { rs -> rs.next() && rs.getLong(1) > 0 }
        }
        if (quarantined) log.error("outbox rows quarantined after {} attempts are skipped", MAX_ATTEMPTS)
    }

    companion object {
        /** Advisory lock key of the relay (`pg_try_advisory_xact_lock`). */
        private const val LOCK_KEY = 7001L
        private const val BATCH_SIZE = 50
        private const val MAX_ATTEMPTS = 10
        private val POLL_INTERVAL = 500.milliseconds
    }
}
