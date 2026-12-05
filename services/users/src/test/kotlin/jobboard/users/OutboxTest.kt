package jobboard.users

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.testing.testApplication
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Executors
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

/** Rows of a query as text columns (null for SQL NULL). */
internal fun DataSource.rows(sql: String): List<List<String?>> = connection.use { c ->
    c.createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            buildList {
                while (rs.next()) add((1..rs.metaData.columnCount).map { rs.getString(it) })
            }
        }
    }
}

internal fun DataSource.exec(sql: String) = connection.use { c -> c.createStatement().use { it.execute(sql) } }

/** Real Postgres: outbox rows written in the same transaction as the profile. Runs in the integration tier. */
@Tag("integration")
class OutboxTest {

    private val validSpan = SpanContext.create(
        "4bf92f3577b34da6a3ce929d0e0e4736",
        "00f067aa0ba902b7",
        TraceFlags.getSampled(),
        TraceState.getDefault(),
    )

    @Test
    fun `create inserts one user created row whose aggregate is the user`() {
        freshDataSource().use { ds ->
            val id = UUID.randomUUID()
            JdbcUserRepository(ds).create(id, CreateUser("ob@example.co", "Ada"))
            val rows = ds.rows("SELECT count(*), min(type), min(aggregate_id::text) FROM outbox")
            assertEquals(listOf("1", "user.created", id.toString()), rows.single())
        }
    }

    @Test
    fun `the outbox id is the envelope id and the payload is the whole envelope`() {
        freshDataSource().use { ds ->
            val id = UUID.randomUUID()
            JdbcUserRepository(ds).create(id, CreateUser("env@example.co", "Ada", "Hi"))
            val (outboxId, payload) = ds.rows("SELECT id::text, payload::text FROM outbox").single()
            val envelope = Json.parseToJsonElement(payload!!).jsonObject
            assertEquals(outboxId, envelope["id"]!!.jsonPrimitive.content)
            assertEquals("user.created", envelope["type"]!!.jsonPrimitive.content)
            assertEquals("1", envelope["version"]!!.jsonPrimitive.content)
            assertTrue(envelope["occurred_at"]!!.jsonPrimitive.content.endsWith("Z"))
            val data = envelope["data"]!!.jsonObject
            assertEquals(id.toString(), data["id"]!!.jsonPrimitive.content)
            assertEquals("env@example.co", data["email"]!!.jsonPrimitive.content)
            assertEquals("Ada", data["display_name"]!!.jsonPrimitive.content)
            assertEquals("Hi", data["bio"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `patch inserts one user updated row`() {
        freshDataSource().use { ds ->
            val repo = JdbcUserRepository(ds)
            val id = UUID.randomUUID()
            repo.create(id, CreateUser("pt@example.co", "Ada"))
            repo.patch(id, PatchUser(displayName = "Ada L"))
            val types = ds.rows("SELECT type FROM outbox ORDER BY seq").map { it.single() }
            assertEquals(listOf("user.created", "user.updated"), types)
        }
    }

    @Test
    fun `a no-op patch inserts no outbox row`() {
        freshDataSource().use { ds ->
            val repo = JdbcUserRepository(ds)
            val id = UUID.randomUUID()
            repo.create(id, CreateUser("noop@example.co", "Ada"))
            repo.patch(id, PatchUser(displayName = "Ada"))
            repo.patch(id, PatchUser())
            assertEquals("1", ds.rows("SELECT count(*) FROM outbox").single().single())
        }
    }

    @Test
    fun `a duplicate create inserts no outbox row`() {
        freshDataSource().use { ds ->
            val repo = JdbcUserRepository(ds)
            repo.create(UUID.randomUUID(), CreateUser("dup@example.co", "Ada"))
            assertFailsWith<DuplicateUser> {
                repo.create(UUID.randomUUID(), CreateUser("DUP@example.co", "Bob"))
            }
            assertEquals("1", ds.rows("SELECT count(*) FROM outbox").single().single())
        }
    }

    @Test
    fun `a failing outbox insert leaves no user row`() {
        freshDataSource().use { ds ->
            ds.exec("DROP TABLE outbox")
            val email = "atomic@example.co"
            assertFailsWith<SQLException> {
                JdbcUserRepository(ds).create(UUID.randomUUID(), CreateUser(email, "Ada"))
            }
            assertEquals("0", ds.rows("SELECT count(*) FROM users WHERE email = '$email'").single().single())
        }
    }

    @Test
    fun `a failing outbox insert during patch leaves the user row unchanged`() {
        freshDataSource().use { ds ->
            val repo = JdbcUserRepository(ds)
            val id = UUID.randomUUID()
            repo.create(id, CreateUser("keep@example.co", "Ada", "Hi"))
            val userRow = "SELECT display_name, bio, updated_at::text FROM users WHERE id = '$id'"
            val before = ds.rows(userRow).single()
            ds.exec("DROP TABLE outbox")
            assertFailsWith<SQLException> {
                repo.patch(id, PatchUser(displayName = "Changed", bio = JsonPrimitive("Other")))
            }
            assertEquals(before, ds.rows(userRow).single())
        }
    }

    @Test
    fun `a request made under a valid span writes its traceparent though the insert runs on the IO thread`() {
        // The request runs on its own thread, as a Netty thread does in production, not on the IO pool.
        val executor = Executors.newSingleThreadExecutor { Thread(it, "request-thread").apply { isDaemon = true } }
        try {
            testApplication {
                freshDataSource().use { ds ->
                    application {
                        // Stands in for the OpenTelemetry agent: the span is current on the request thread only.
                        intercept(ApplicationCallPipeline.Plugins) {
                            withContext(executor.asCoroutineDispatcher()) {
                                Span.wrap(validSpan).makeCurrent().use { proceed() }
                            }
                        }
                        module(Deps(ping = { true }, users = JdbcUserRepository(ds), publicKey = TestKeys.publicKey))
                    }
                    val id = UUID.randomUUID()
                    val response = client.post("/") {
                        header(HttpHeaders.Authorization, "Bearer ${TestKeys.token(id)}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"email":"req-trace@example.co","display_name":"Ada"}""")
                    }
                    assertEquals(201, response.status.value)
                    val (traceparent, payload) = ds.rows("SELECT traceparent, payload::text FROM outbox").single()
                    assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", traceparent)
                    val envelope = Json.parseToJsonElement(payload!!).jsonObject
                    assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", envelope["trace_id"]!!.jsonPrimitive.content)
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun `traceparent and trace id come from the current span when it is valid`() {
        freshDataSource().use { ds ->
            Span.wrap(validSpan).makeCurrent().use {
                JdbcUserRepository(ds).create(UUID.randomUUID(), CreateUser("trace@example.co", "Ada"))
            }
            val (traceparent, payload) = ds.rows("SELECT traceparent, payload::text FROM outbox").single()
            assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", traceparent)
            val envelope = Json.parseToJsonElement(payload!!).jsonObject
            assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", envelope["trace_id"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `without a valid span traceparent and trace id are null`() {
        freshDataSource().use { ds ->
            JdbcUserRepository(ds).create(UUID.randomUUID(), CreateUser("notrace@example.co", "Ada"))
            val (traceparent, payload) = ds.rows("SELECT traceparent, payload::text FROM outbox").single()
            assertNull(traceparent)
            val envelope = Json.parseToJsonElement(payload!!).jsonObject
            assertTrue(envelope.containsKey("trace_id"), "trace_id is written as an explicit null")
            assertEquals(JsonNull, envelope["trace_id"])
        }
    }
}
