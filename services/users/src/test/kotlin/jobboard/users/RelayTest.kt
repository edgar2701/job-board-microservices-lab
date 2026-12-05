package jobboard.users

import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import org.apache.kafka.common.errors.ClusterAuthorizationException
import org.apache.kafka.common.errors.CorruptRecordException
import org.apache.kafka.common.InvalidRecordException
import org.apache.kafka.common.errors.InvalidTopicException
import org.apache.kafka.common.errors.ProducerFencedException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.RetriableException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.errors.SerializationException as KafkaSerializationException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TOPIC = "users.events"

/** An Error rather than an Exception, so the relay does not treat it as a publish failure: it models a crash. */
private class SimulatedCrash : Error("simulated crash")

/**
 * Records what it was asked to send. [beforeEach] gets the 1-based call number and may block or throw.
 * [failFrom]: calls numbered this and above throw a per-record [RecordTooLargeException] while it is set.
 */
private class FakePublisher : EventPublisher {
    data class Sent(val topic: String, val key: String, val value: String, val headers: Map<String, String>)

    val sent = CopyOnWriteArrayList<Sent>()
    private val calls = AtomicInteger()
    val resets = AtomicInteger()

    override fun reset() {
        resets.incrementAndGet()
    }

    @Volatile var beforeEach: (Int) -> Unit = {}
    @Volatile var failFrom: Int? = null

    /** Per call, by key: the exception to throw instead of publishing, or null to publish. Checked after [failFrom]. */
    @Volatile var failOn: (key: String) -> Exception? = { null }

    override fun publish(topic: String, key: String, value: String, headers: Map<String, String>) {
        val n = calls.incrementAndGet()
        beforeEach(n)
        val fail = failFrom
        if (fail != null && n >= fail) throw RecordTooLargeException("row too large")
        failOn(key)?.let { throw it }
        sent += Sent(topic, key, value, headers)
    }
}

/** No pause after a transient failure: the unit tests must not wait 2 s per cycle. */
private fun relay(ds: DataSource, publisher: EventPublisher) =
    OutboxRelay(ds, publisher, TOPIC, Clock.systemUTC(), transientBackoff = 0.seconds)

/** The attempts column of every outbox row, in seq order. */
private fun attempts(ds: DataSource): List<String> = ds.rows("SELECT attempts FROM outbox ORDER BY seq").map { it.single()!! }

/** Creates one user per name through the repository, so each create writes one outbox row. Returns the user ids. */
private fun seed(ds: DataSource, names: List<String>): List<String> {
    val repo = JdbcUserRepository(ds)
    return names.map { name ->
        val id = UUID.randomUUID()
        repo.create(id, CreateUser("${name.lowercase()}-${id.toString().take(8)}@example.co", name))
        id.toString()
    }
}

/** The envelope `id` of a JSON payload. */
private fun envelopeId(payload: String): String =
    (Json.parseToJsonElement(payload) as JsonObject)["id"]!!.jsonPrimitive.content

private val tracedSpan = SpanContext.create(
    "4bf92f3577b34da6a3ce929d0e0e4736",
    "00f067aa0ba902b7",
    TraceFlags.getSampled(),
    TraceState.getDefault(),
)

/** Real Postgres and the outbox relay's SQL. Runs in the integration tier. */
@Tag("integration")
class RelayTest {

    @Test
    fun `runOnce publishes pending rows in seq order with key, headers and published_at`() {
        freshDataSource().use { ds ->
            val ids = seed(ds, listOf("Ann", "Ben", "Cy"))
            val publisher = FakePublisher()
            assertEquals(3, relay(ds, publisher).runOnce())

            assertEquals(ids, publisher.sent.map { it.key })
            assertTrue(publisher.sent.all { it.topic == TOPIC })
            assertTrue(publisher.sent.all { it.headers["content-type"] == "application/json" })
            assertTrue(publisher.sent.all { !it.headers.containsKey("traceparent") }, "no span, no traceparent header")
            val outboxIds = ds.rows("SELECT id::text FROM outbox ORDER BY seq").map { it.single() }
            assertEquals(outboxIds, publisher.sent.map { envelopeId(it.value) }, "envelope id equals the outbox id")
            assertEquals("0", ds.rows("SELECT count(*) FROM outbox WHERE published_at IS NULL").single().single())
        }
    }

    @Test
    fun `the stored traceparent is sent as the kafka header`() {
        freshDataSource().use { ds ->
            Span.wrap(tracedSpan).makeCurrent().use { seed(ds, listOf("Traced")) }
            val publisher = FakePublisher()
            relay(ds, publisher).runOnce()
            assertEquals(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                publisher.sent.single().headers["traceparent"],
            )
        }
    }

    @Test
    fun `a failure on row 3 of 5 marks rows 1-2 and later publishes 3-5 in order`() {
        freshDataSource().use { ds ->
            val ids = seed(ds, listOf("One", "Two", "Three", "Four", "Five"))
            val publisher = FakePublisher()
            publisher.failFrom = 3
            assertEquals(2, relay(ds, publisher).runOnce())

            val state = ds.rows("SELECT (published_at IS NOT NULL)::int, attempts, (last_error IS NOT NULL)::int FROM outbox ORDER BY seq")
            assertEquals(listOf("1", "0", "0"), state[0])
            assertEquals(listOf("1", "0", "0"), state[1])
            assertEquals(listOf("0", "1", "1"), state[2])
            assertEquals(listOf("0", "0", "0"), state[3])
            assertEquals(listOf("0", "0", "0"), state[4])

            publisher.failFrom = null
            assertEquals(3, relay(ds, publisher).runOnce())
            assertEquals(ids, publisher.sent.map { it.key }, "all five in seq order, none twice")
        }
    }

    @Test
    fun `a crash before commit republishes the same envelope id`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Dup", "Dupe"))
            val publisher = FakePublisher()
            publisher.beforeEach = { n -> if (n == 2) throw SimulatedCrash() }
            val crash = runCatching { relay(ds, publisher).runOnce() }.exceptionOrNull()
            assertTrue(crash is SimulatedCrash, "expected the simulated crash, got $crash")
            assertEquals(1, publisher.sent.size, "the first row reached the broker before the crash")
            assertEquals("0", ds.rows("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL").single().single())

            publisher.beforeEach = {}
            assertEquals(2, relay(ds, publisher).runOnce())
            val firstRowKey = publisher.sent.first().key
            val copies = publisher.sent.filter { it.key == firstRowKey }
            assertEquals(2, copies.size)
            assertEquals(envelopeId(copies[0].value), envelopeId(copies[1].value))
        }
    }

    @Test
    fun `a closed producer is a shutdown and not a failure, attempts and last_error stay, the row publishes on the next run`() {
        freshDataSource().use { ds ->
            val ids = seed(ds, listOf("Closing"))
            val publisher = FakePublisher()
            publisher.failOn = { IllegalStateException("Cannot perform operation after producer has been closed") }
            relay(ds, publisher).runOnce()
            assertEquals(listOf("0"), attempts(ds), "a closed producer is not a publish failure")
            assertEquals("0", ds.rows("SELECT (last_error IS NOT NULL)::int FROM outbox").single().single())

            publisher.failOn = { null }
            assertEquals(1, relay(ds, publisher).runOnce())
            assertEquals(ids, publisher.sent.map { it.key })
        }
    }

    @Test
    fun `the retention step never deletes an old unpublished row`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("OldPending", "OldDone"))
            ds.exec("UPDATE outbox SET created_at = now() - interval '30 days'")
            ds.exec("UPDATE outbox SET published_at = now() - interval '2 days' WHERE seq = (SELECT max(seq) FROM outbox)")
            assertEquals(1, relay(ds, FakePublisher()).purgePublished())
            assertEquals(listOf("1"), ds.rows("SELECT (published_at IS NULL)::int FROM outbox").single())
        }
    }

    @Test
    fun `two relays overlap and the second publishes nothing while the first holds the lock`() {
        freshDataSource().use { ds ->
            val repo = JdbcUserRepository(ds)
            val a = UUID.randomUUID()
            val b = UUID.randomUUID()
            repo.create(a, CreateUser("a@example.co", "A"))
            repo.create(b, CreateUser("b@example.co", "B"))
            repo.create(UUID.randomUUID(), CreateUser("c@example.co", "C"))
            repo.patch(a, PatchUser(displayName = "A2"))
            repo.patch(b, PatchUser(displayName = "B2"))
            val expectedOutboxIds = ds.rows("SELECT id::text FROM outbox ORDER BY seq").map { it.single() }

            val publisher = FakePublisher()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            publisher.beforeEach = { n ->
                if (n == 3) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            val first = relay(ds, publisher)
            var firstResult = -1
            val worker = thread(name = "relay-1") { firstResult = first.runOnce() }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "first relay reached the blocking publish")

            // Test-caveat: the pool has 2 connections and the first relay holds one; no other query runs until release.
            val secondResult = relay(ds, publisher).runOnce()
            release.countDown()
            worker.join(15_000)

            assertEquals(0, secondResult, "second relay skipped the cycle while the lock was held")
            assertEquals(5, firstResult)
            assertEquals(expectedOutboxIds, publisher.sent.map { envelopeId(it.value) }, "seq order, no row twice")
        }
    }

    @Test
    fun `a row with attempts at 10 is quarantined and later rows still publish`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Q1", "Q2", "Q3"))
            ds.exec("UPDATE outbox SET attempts = 10 WHERE seq = (SELECT min(seq) FROM outbox)")
            val publisher = FakePublisher()
            assertEquals(2, relay(ds, publisher).runOnce())
            assertEquals(2, publisher.sent.size)
            assertEquals(
                "1",
                ds.rows("SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts = 10").single().single(),
            )
        }
    }

    @Test
    fun `thirty failing cycles with a transient timeout leave attempts at 0, and all rows publish in order after recovery`() {
        freshDataSource().use { ds ->
            val ids = seed(ds, listOf("T1", "T2", "T3"))
            val publisher = FakePublisher()
            publisher.failOn = { TimeoutException("kafka unavailable") }
            val outbox = relay(ds, publisher)
            repeat(30) { assertEquals(0, outbox.runOnce(), "cycle ${it + 1}") }

            assertEquals(listOf("0", "0", "0"), attempts(ds), "a retriable failure never counts as an attempt")
            // The batch stops at the failing head row, so only that row is marked with last_error.
            val lastErrors = ds.rows("SELECT (last_error IS NOT NULL)::int FROM outbox ORDER BY seq").map { it.single() }
            assertEquals(listOf("1", "0", "0"), lastErrors)
            assertTrue(publisher.sent.isEmpty())

            publisher.failOn = { null }
            assertEquals(3, outbox.runOnce())
            assertEquals(ids, publisher.sent.map { it.key }, "all three in seq order after recovery")
        }
    }

    @Test
    fun `a non-retriable RecordTooLargeException counts attempts, quarantines at 10, and later rows still publish`() {
        freshDataSource().use { ds ->
            val ids = seed(ds, listOf("Big", "Small1", "Small2"))
            val publisher = FakePublisher()
            publisher.failOn = { key -> if (key == ids[0]) RecordTooLargeException("too big") else null }
            val outbox = relay(ds, publisher)

            repeat(9) { assertEquals(0, outbox.runOnce(), "cycle ${it + 1}") }
            assertEquals(listOf("9", "0", "0"), attempts(ds))

            assertEquals(0, outbox.runOnce(), "the tenth failure")
            assertEquals(listOf("10", "0", "0"), attempts(ds))

            assertEquals(2, outbox.runOnce(), "quarantined head is skipped, later rows publish")
            assertEquals(listOf(ids[1], ids[2]), publisher.sent.map { it.key })
            assertEquals(
                "1",
                ds.rows("SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts = 10").single().single(),
            )
        }
    }

    @Test
    fun `a per-record error wrapped as the cause of another exception still counts as an attempt`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Wrapped"))
            val publisher = FakePublisher()
            publisher.failOn = { RuntimeException("publish wrapper", RecordTooLargeException("too big")) }
            relay(ds, publisher).runOnce()
            assertEquals(listOf("1"), attempts(ds))
        }
    }

    @Test
    fun `a retriable error wrapped as the cause of another exception stays transient`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("WrappedTimeout"))
            val publisher = FakePublisher()
            publisher.failOn = { RuntimeException("publish wrapper", TimeoutException("kafka unavailable")) }
            relay(ds, publisher).runOnce()
            assertEquals(listOf("0"), attempts(ds))
        }
    }

    @Test
    fun `the pause after a transient failure is the injected backoff, and the poll interval after a success`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Pause"))
            val publisher = FakePublisher()
            publisher.failOn = { TimeoutException("kafka unavailable") }
            val outbox = OutboxRelay(ds, publisher, TOPIC, Clock.systemUTC(), transientBackoff = 7.seconds)
            outbox.runOnce()
            assertEquals(7.seconds, outbox.pauseAfterCycle())

            publisher.failOn = { null }
            assertEquals(1, outbox.runOnce())
            assertEquals(500.milliseconds, outbox.pauseAfterCycle())
        }
    }

    @Test
    fun `the transient backoff defaults to 2 seconds`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Default"))
            val publisher = FakePublisher()
            publisher.failOn = { TimeoutException("kafka unavailable") }
            val outbox = OutboxRelay(ds, publisher, TOPIC, Clock.systemUTC())
            outbox.runOnce()
            assertEquals(2.seconds, outbox.pauseAfterCycle())
        }
    }

    @Test
    fun `only the retention step deletes published rows older than the retention`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Old", "Recent"))
            assertEquals(2, relay(ds, FakePublisher()).runOnce())
            ds.exec("UPDATE outbox SET published_at = now() - interval '2 days' WHERE seq = (SELECT min(seq) FROM outbox)")
            ds.exec("UPDATE outbox SET published_at = now() - interval '1 hour' WHERE seq = (SELECT max(seq) FROM outbox)")

            relay(ds, FakePublisher()).runOnce()
            assertEquals("2", ds.rows("SELECT count(*) FROM outbox").single().single(), "runOnce never deletes")

            assertEquals(1, relay(ds, FakePublisher()).purgePublished())
            assertEquals("1", ds.rows("SELECT count(*) FROM outbox").single().single())
        }
    }

    @Test
    fun `retention is the configured duration, not a fixed one`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Keep"))
            assertEquals(1, relay(ds, FakePublisher()).runOnce())
            ds.exec("UPDATE outbox SET published_at = now() - interval '2 days'")
            val longRetention = OutboxRelay(ds, FakePublisher(), TOPIC, Clock.systemUTC(), retention = 3.days)
            assertEquals(0, longRetention.purgePublished())
            val shortRetention = OutboxRelay(ds, FakePublisher(), TOPIC, Clock.systemUTC(), retention = 1.hours)
            assertEquals(1, shortRetention.purgePublished())
        }
    }

    @Test
    fun `stop waits for a batch blocked in publish, and the batch finishes`() {
        freshDataSource().use { ds ->
            val ids = seed(ds, listOf("Hold1", "Hold2", "Hold3"))
            val publisher = FakePublisher()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            publisher.beforeEach = { n ->
                if (n == 1) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val relay = relay(ds, publisher)
                relay.start(scope)
                assertTrue(entered.await(10, TimeUnit.SECONDS), "batch reached the blocking publish")
                val stoppedInTime = AtomicBoolean(false)
                val stopper = thread { stoppedInTime.set(runBlocking { relay.stop(10.seconds) }) }
                Thread.sleep(200)
                release.countDown()
                stopper.join()

                assertTrue(stoppedInTime.get(), "stop returned once the batch finished")
                assertEquals(ids, publisher.sent.map { it.key }, "the whole batch published in seq order")
                assertEquals(listOf("0", "0", "0"), attempts(ds))
                assertEquals("0", ds.rows("SELECT count(*) FROM outbox WHERE published_at IS NULL").single().single())
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `a closed producer during shutdown rolls the batch back without touching attempts or last_error`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Abort1", "Abort2"))
            val publisher = FakePublisher()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            publisher.beforeEach = { n ->
                if (n == 1) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    throw IllegalStateException("Cannot perform operation after producer has been closed")
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val relay = relay(ds, publisher)
                relay.start(scope)
                assertTrue(entered.await(10, TimeUnit.SECONDS), "batch reached the blocking publish")
                val stoppedInTime = AtomicBoolean(false)
                val stopper = thread { stoppedInTime.set(runBlocking { relay.stop(10.seconds) }) }
                Thread.sleep(200)
                release.countDown()
                stopper.join()

                assertTrue(stoppedInTime.get(), "stop returned once the batch aborted")
                assertEquals(listOf("0", "0"), attempts(ds), "shutdown is not a publish failure")
                assertEquals("0", ds.rows("SELECT (last_error IS NOT NULL)::int FROM outbox").first().single())
                assertEquals("2", ds.rows("SELECT count(*) FROM outbox WHERE published_at IS NULL").single().single())

                assertEquals(2, relay(ds, FakePublisher()).runOnce(), "the rolled-back rows publish on the next run")
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `stop gives up after its timeout while the batch is still blocked, and a second stop waits for it`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Slow"))
            val publisher = FakePublisher()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            publisher.beforeEach = { n ->
                if (n == 1) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val relay = relay(ds, publisher)
                relay.start(scope)
                assertTrue(entered.await(10, TimeUnit.SECONDS), "batch reached the blocking publish")
                assertFalse(runBlocking { relay.stop(200.milliseconds) }, "the batch is still in flight")
                release.countDown()
                assertTrue(runBlocking { relay.stop(10.seconds) }, "the batch ends once released")
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `a database failure in a cycle is followed by the transient backoff, a healthy cycle by the poll interval`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Db"))
            val outbox = OutboxRelay(ds, FakePublisher(), TOPIC, Clock.systemUTC(), transientBackoff = 2.seconds)
            ds.exec("DROP TABLE outbox")
            outbox.cycle()
            assertEquals(2.seconds, outbox.pauseAfterCycle())

            val healthy = freshDataSource()
            healthy.use { other ->
                seed(other, listOf("Ok"))
                OutboxRelay(other, FakePublisher(), TOPIC, Clock.systemUTC(), transientBackoff = 2.seconds).also { it.cycle() }
                    .let { assertEquals(500.milliseconds, it.pauseAfterCycle()) }
            }
        }
    }

    @Test
    fun `thirty consecutive systemic failures of four kinds leave attempts at 0 and reset the producer every cycle`() {
        freshDataSource().use { ds ->
            val ids = seed(ds, listOf("S1", "S2"))
            val publisher = FakePublisher()
            val kinds: List<(String) -> Exception> = listOf(
                { TopicAuthorizationException("no write on topic") },
                { InvalidTopicException("bad topic name") },
                { ProducerFencedException("producer fenced") },
                { ClusterAuthorizationException("no cluster access") },
            )
            val calls = AtomicInteger()
            publisher.failOn = { kinds[calls.getAndIncrement() % kinds.size](it) }
            val outbox = relay(ds, publisher)
            repeat(30) { assertEquals(0, outbox.runOnce(), "cycle ${it + 1}") }

            assertEquals(listOf("0", "0"), attempts(ds), "systemic failures never count an attempt")
            assertEquals(30, publisher.resets.get(), "one producer reset per systemic cycle")
            assertEquals(
                listOf("1", "0"),
                ds.rows("SELECT (last_error IS NOT NULL)::int FROM outbox ORDER BY seq").map { it.single() },
                "last_error is set on the failing head row",
            )

            publisher.failOn = { null }
            assertEquals(2, outbox.runOnce())
            assertEquals(ids, publisher.sent.map { it.key }, "both rows publish in order after recovery")
        }
    }

    @Test
    fun `systemic failures log one ERROR a minute with the class and message, never the payload`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Logged"))
            val publisher = FakePublisher()
            publisher.failOn = { ClusterAuthorizationException("no cluster access") }
            val outbox = relay(ds, publisher)
            captureRelayLog { capture ->
                repeat(30) { outbox.runOnce() }
                val errors = capture.events.filter { it.level == ch.qos.logback.classic.Level.ERROR }
                assertEquals(1, errors.size, "one ERROR per minute, got ${errors.map { it.formattedMessage }}")
                val text = errors.single().formattedMessage
                assertTrue(text.contains("ClusterAuthorizationException"), text)
                assertTrue(text.contains("no cluster access"), text)
                assertFalse(text.contains("@example.co"), "the payload must never be logged: $text")
            }
        }
    }

    @Test
    fun `per-record errors count attempts, quarantine at 10 and never reset the producer`() {
        val perRecord: List<() -> Exception> = listOf(
            { RecordTooLargeException("too big") },
            { KafkaSerializationException("bad value") },
            { InvalidRecordException("bad record") },
            { CorruptRecordException("corrupt record") },
            { kotlinx.serialization.SerializationException("bad json while building the message") },
        )
        perRecord.forEach { make ->
            freshDataSource().use { ds ->
                val ids = seed(ds, listOf("Poison", "Healthy"))
                val publisher = FakePublisher()
                publisher.failOn = { key -> if (key == ids[0]) make() else null }
                val outbox = relay(ds, publisher)
                repeat(10) { assertEquals(0, outbox.runOnce(), "cycle ${it + 1} of ${make()::class.simpleName}") }
                assertEquals(listOf("10", "0"), attempts(ds), make().javaClass.name)
                assertEquals(0, publisher.resets.get(), "per-record errors never reset the producer")

                assertEquals(1, outbox.runOnce(), "quarantined head is skipped")
                assertEquals(listOf(ids[1]), publisher.sent.map { it.key })
            }
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `a real producer with no broker fails retriably, keeps attempts at 0 and resets, and recovers on the next publish`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("NoBroker"))
            val real = KafkaEventPublisher("127.0.0.1:1")
            var caught: Exception? = null
            val publisher = object : EventPublisher {
                override fun publish(topic: String, key: String, value: String, headers: Map<String, String>) {
                    try {
                        real.publish(topic, key, value, headers)
                    } catch (e: Exception) {
                        caught = e
                        throw e
                    }
                }

                override fun reset() = real.reset()
            }
            real.use {
                assertEquals(0, relay(ds, publisher).runOnce())
                val failure = checkNotNull(caught) { "publish did not fail without a broker" }
                assertTrue(
                    generateSequence<Throwable>(failure) { it.cause }.any { it is RetriableException },
                    "expected a retriable failure, got ${failure.javaClass.name}: ${failure.message}",
                )
                assertEquals(listOf("0"), attempts(ds), "a retriable failure never counts an attempt")
                assertEquals("1", ds.rows("SELECT (last_error IS NOT NULL)::int FROM outbox").single().single())
            }
        }
    }

    /** Collects the events of the relay logger for the duration of [block]. */
    private class EventCapture : AppenderBase<ILoggingEvent>() {
        val events = CopyOnWriteArrayList<ILoggingEvent>()
        override fun append(event: ILoggingEvent) {
            events += event
        }
    }

    private fun captureRelayLog(block: (EventCapture) -> Unit) {
        val logger = LoggerFactory.getLogger("jobboard.users.relay") as Logger
        val capture = EventCapture()
        capture.context = logger.loggerContext
        capture.start()
        logger.addAppender(capture)
        try {
            block(capture)
        } finally {
            logger.detachAppender(capture)
            capture.stop()
        }
    }

    /** Waits (real time) until [condition] holds or [timeout] passes. */
    private fun awaitTrue(timeout: kotlin.time.Duration, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    @Test
    fun `a loop killed by an unexpected Error is no longer alive and logs one ERROR`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Crash"))
            val publisher = FakePublisher()
            publisher.beforeEach = { throw SimulatedCrash() }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            captureRelayLog { capture ->
                try {
                    val relay = relay(ds, publisher)
                    assertFalse(relay.isAlive, "not alive before start")
                    relay.start(scope)
                    assertTrue(awaitTrue(10.seconds) { !relay.isAlive }, "the loop ended after the Error")
                    val errors = capture.events.filter { it.level == ch.qos.logback.classic.Level.ERROR }
                    assertEquals(1, errors.size, "one ERROR for the dead loop")
                    assertTrue(errors.single().formattedMessage.contains("stopped unexpectedly"), errors.single().formattedMessage)
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun `a relay stopped by request is not alive afterwards and logs no ERROR`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("Stopped"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            captureRelayLog { capture ->
                try {
                    val relay = relay(ds, FakePublisher())
                    relay.start(scope)
                    assertTrue(awaitTrue(10.seconds) { relay.isAlive }, "running after start")
                    assertTrue(runBlocking { relay.stop(10.seconds) }, "stopped in time")
                    assertFalse(relay.isAlive)
                    assertEquals(0, capture.events.count { it.level == ch.qos.logback.classic.Level.ERROR })
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun `health answers 503 with relay stopped when the relay loop is dead`() {
        freshDataSource().use { ds ->
            seed(ds, listOf("HealthCrash"))
            val publisher = FakePublisher()
            publisher.beforeEach = { throw SimulatedCrash() }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val relay = relay(ds, publisher)
                relay.start(scope)
                assertTrue(awaitTrue(10.seconds) { !relay.isAlive }, "the loop ended")
                val users = JdbcUserRepository(ds)
                testApplication {
                    application {
                        module(Deps(ping = { true }, users = users, publicKey = TestKeys.publicKey, relayAlive = { relay.isAlive }))
                    }
                    val response = client.get("/health")
                    assertEquals(503, response.status.value)
                    assertEquals("""{"status":"down","relay":"stopped"}""", response.bodyAsText())
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `a failing cycle logs its stack trace at most once a minute`() {
        freshDataSource().use { ds ->
            val relay = relay(ds, FakePublisher())
            val t0 = Instant.parse("2026-11-25T10:00:00Z")
            assertTrue(relay.stackTraceDue(t0))
            assertFalse(relay.stackTraceDue(t0.plusSeconds(30)))
            assertTrue(relay.stackTraceDue(t0.plusSeconds(61)))
        }
    }
}
