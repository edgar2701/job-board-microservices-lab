package jobboard.users

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.logstash.logback.encoder.LogstashEncoder
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.milliseconds

class ApplicationTest {

    /** Health never touches users, so any repository will do here. */
    private val unusedUsers = object : UserRepository {
        override fun create(id: UUID, c: CreateUser): User = error("not used by /health")
        override fun find(id: UUID): User? = error("not used by /health")
        override fun patch(id: UUID, p: PatchUser): User? = error("not used by /health")
    }

    @Test
    fun `health is 200 up when the database answers`() = testApplication {
        application { module(Deps(ping = { true }, users = unusedUsers, publicKey = TestKeys.publicKey)) }
        val response = client.get("/health")
        assertEquals(200, response.status.value)
        assertEquals("""{"status":"up"}""", response.bodyAsText())
    }

    @Test
    fun `health is 503 down when the database does not answer`() = testApplication {
        application { module(Deps(ping = { false }, users = unusedUsers, publicKey = TestKeys.publicKey)) }
        val response = client.get("/health")
        assertEquals(503, response.status.value)
        assertEquals("""{"status":"down"}""", response.bodyAsText())
    }

    @Test
    fun `a hung ping is abandoned after the timeout, in real time`() {
        val started = System.nanoTime()
        val answer = runBlocking { pingWithin(200.milliseconds) { Thread.sleep(3_000); true } }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertFalse(answer)
        assertTrue(ms < 1_500, "a hung ping held the caller for $ms ms; the timeout is 200 ms")
    }

    @Test
    fun `health answers 503 within about 2 seconds when the ping hangs`() = testApplication {
        application {
            module(Deps(ping = { Thread.sleep(6_000); true }, users = unusedUsers, publicKey = TestKeys.publicKey))
        }
        // The first request also starts the application: keep that out of the measured time.
        client.get("/not-a-route")
        val started = System.nanoTime()
        val response = client.get("/health")
        val ms = (System.nanoTime() - started) / 1_000_000
        assertEquals(503, response.status.value)
        assertEquals("""{"status":"down"}""", response.bodyAsText())
        assertTrue(ms < 3_500, "health took $ms ms; the ping must be cut at 2 s")
    }

    /**
     * Encodes each access-log event while it is being appended. Logback reads the MDC of an event lazily, so encoding
     * later would see the test thread's MDC, not the request's. Lines are collected for the duration of one test.
     */
    private class AccessLogCapture(private val access: Logger) : AppenderBase<ILoggingEvent>() {
        private val encoder = LogstashEncoder().apply {
            context = access.loggerContext
            start()
        }
        val lines = CopyOnWriteArrayList<String>()

        override fun append(event: ILoggingEvent) {
            lines.add(String(encoder.encode(event), Charsets.UTF_8))
        }
    }

    /** Waits for the access-log line of one request: the logger writes it after the response is sent. */
    private suspend fun awaitAccessLine(capture: AccessLogCapture, requestId: String): String {
        repeat(200) {
            capture.lines.firstOrNull { Json.parseToJsonElement(it).jsonObject["request_id"]?.jsonPrimitive?.content == requestId }
                ?.let { return it }
            withContext(Dispatchers.IO) { Thread.sleep(10) } // real time: the test body runs under runTest
        }
        fail("no access log line for request $requestId; seen: ${capture.lines}")
    }

    @Test
    fun `the access log line has method, path, status, duration_ms and request_id as top-level JSON fields`() {
        val access = LoggerFactory.getLogger(ACCESS_LOGGER) as Logger
        val capture = AccessLogCapture(access).apply {
            context = access.loggerContext
            start()
        }
        access.addAppender(capture)
        try {
            testApplication {
                application {
                    module(Deps(ping = { true }, users = unusedUsers, publicKey = TestKeys.publicKey))
                }
                val requestId = "access-${UUID.randomUUID()}"
                val response = client.get("/health?token=QUERYSECRET") {
                    header("X-Request-Id", requestId)
                    header(HttpHeaders.Authorization, "Bearer HEADERSECRET")
                }
                assertEquals(200, response.status.value)

                val line = awaitAccessLine(capture, requestId)
                val json = Json.parseToJsonElement(line).jsonObject
                assertEquals("GET", json["method"]!!.jsonPrimitive.content, line)
                assertEquals("/health", json["path"]!!.jsonPrimitive.content, line)
                assertEquals("200", json["status"]!!.jsonPrimitive.content, line)
                assertTrue(json["duration_ms"]!!.jsonPrimitive.content.toLong() >= 0, line)
                assertEquals(requestId, json["request_id"]!!.jsonPrimitive.content, line)
                assertFalse(line.contains("QUERYSECRET"), "query string must never be logged: $line")
                assertFalse(line.contains("HEADERSECRET"), "headers must never be logged: $line")
            }
        } finally {
            access.detachAppender(capture)
        }
    }
}
