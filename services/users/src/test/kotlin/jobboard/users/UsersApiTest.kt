package jobboard.users

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.respondText
import io.ktor.server.routing.post as routePost
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

private fun withApi(test: suspend ApplicationTestBuilder.(DataSource) -> Unit) {
    freshDataSource().use { ds ->
        testApplication {
            application {
                module(Deps(ping = { pingDatabase(ds) }, users = JdbcUserRepository(ds), publicKey = TestKeys.publicKey))
            }
            test(ds)
        }
    }
}

/** A valid bearer header for [sub]. */
private fun bearer(sub: UUID): String = "Bearer ${TestKeys.token(sub)}"

/** Creates a profile as [id] (the token subject), so `sub == id`. */
private suspend fun ApplicationTestBuilder.create(id: UUID, body: String): HttpResponse =
    client.post("/") {
        header(HttpHeaders.Authorization, bearer(id))
        contentType(ContentType.Application.Json)
        setBody(body)
    }

private suspend fun ApplicationTestBuilder.patchAs(caller: UUID, target: UUID, body: String): HttpResponse =
    client.patch("/$target") {
        header(HttpHeaders.Authorization, bearer(caller))
        contentType(ContentType.Application.Json)
        setBody(body)
    }

private suspend fun ApplicationTestBuilder.getAs(caller: UUID, target: UUID): HttpResponse =
    client.get("/$target") { header(HttpHeaders.Authorization, bearer(caller)) }

private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText()).jsonObject

/** Real Postgres behind the API (withApi). Runs in the integration tier. */
@Tag("integration")
class UsersApiTest {

    @Test
    fun `create returns 201 and get returns the same body`() = withApi {
        val id = UUID.randomUUID()
        val created = create(id, """{"email":"Ada@Example.co","display_name":"Ada","bio":"Hi"}""")
        assertEquals(201, created.status.value)
        val createdJson = created.json()
        assertEquals(id.toString(), createdJson["id"]!!.jsonPrimitive.content)
        assertEquals("ada@example.co", createdJson["email"]!!.jsonPrimitive.content)
        assertEquals("Ada", createdJson["display_name"]!!.jsonPrimitive.content)

        val got = getAs(id, id)
        assertEquals(200, got.status.value)
        assertEquals(created.bodyAsText(), got.bodyAsText())
    }

    @Test
    fun `create takes the id from the token and ignores an id in the body`() = withApi {
        val me = UUID.randomUUID()
        val other = UUID.randomUUID()
        val created = create(me, """{"id":"$other","email":"sub@example.co","display_name":"Ada"}""")
        assertEquals(201, created.status.value)
        assertEquals(me.toString(), created.json()["id"]!!.jsonPrimitive.content)
        assertEquals(404, getAs(me, other).status.value)
    }

    @Test
    fun `second create with the same id is 409 problem json`() = withApi {
        val id = UUID.randomUUID()
        assertEquals(201, create(id, """{"email":"one@example.co","display_name":"One"}""").status.value)
        val again = create(id, """{"email":"two@example.co","display_name":"Two"}""")
        assertEquals(409, again.status.value)
        assertTrue(again.headers[HttpHeaders.ContentType]!!.startsWith("application/problem+json"))
    }

    @Test
    fun `second create with another id and the same email in other case is 409`() = withApi {
        assertEquals(201, create(UUID.randomUUID(), """{"email":"dup@example.co","display_name":"A"}""").status.value)
        assertEquals(409, create(UUID.randomUUID(), """{"email":"DUP@Example.CO","display_name":"B"}""").status.value)
    }

    @Test
    fun `concurrent creates with the same email give one 201 and one 409`() = withApi { ds ->
        repeat(3) { round ->
            val status = contendWithUncommitted(ds, UUID.randomUUID(), "race$round@example.co") {
                create(UUID.randomUUID(), """{"email":"RACE$round@Example.CO","display_name":"B"}""")
            }
            assertEquals(409, status, "round $round: the blocked create must map 23505 to 409, not 500")
        }
    }

    @Test
    fun `concurrent creates with the same id give one 201 and one 409`() = withApi { ds ->
        repeat(3) { round ->
            val id = UUID.randomUUID()
            val status = contendWithUncommitted(ds, id, "a$round@example.co") {
                create(id, """{"email":"b$round@example.co","display_name":"B"}""")
            }
            assertEquals(409, status, "round $round: the blocked create must map 23505 to 409, not 500")
        }
    }

    @Test
    fun `unknown id is 404`() = withApi {
        val caller = UUID.randomUUID()
        assertEquals(404, getAs(caller, UUID.randomUUID()).status.value)
    }

    @Test
    fun `malformed uuid in the path is 400`() = withApi {
        val response = client.get("/not-a-uuid") { header(HttpHeaders.Authorization, bearer(UUID.randomUUID())) }
        assertEquals(400, response.status.value)
    }

    @Test
    fun `invalid email is 400 with field errors`() = withApi {
        val response = create(UUID.randomUUID(), """{"email":"no-at-sign","display_name":"Ada"}""")
        assertEquals(400, response.status.value)
        val errors = response.json()["errors"]!!.toString()
        assertTrue(errors.contains("\"field\":\"email\""), errors)
    }

    @Test
    fun `owner sees email and another user gets the profile without email`() = withApi {
        val owner = UUID.randomUUID()
        create(owner, """{"email":"vis@example.co","display_name":"Ada"}""")

        val asOwner = getAs(owner, owner)
        assertEquals("vis@example.co", asOwner.json()["email"]!!.jsonPrimitive.content)

        val asOther = getAs(UUID.randomUUID(), owner)
        assertEquals(200, asOther.status.value)
        val otherJson = asOther.json()
        assertFalse(otherJson.containsKey("email"), asOther.bodyAsText())
        assertEquals("Ada", otherJson["display_name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `patch by another user is 403 and leaves the profile and the outbox unchanged`() = withApi { ds ->
        val owner = UUID.randomUUID()
        create(owner, """{"email":"guard@example.co","display_name":"Ada","bio":"Mine"}""")
        val before = getAs(owner, owner).bodyAsText()
        val outboxBefore = outboxRows(ds, owner)
        assertEquals(1, outboxBefore, "the create wrote exactly one outbox row")

        val response = patchAs(UUID.randomUUID(), owner, """{"display_name":"Mallory","bio":"pwned"}""")
        assertEquals(403, response.status.value)
        assertTrue(response.headers[HttpHeaders.ContentType]!!.startsWith("application/problem+json"))

        assertEquals(before, getAs(owner, owner).bodyAsText())
        assertEquals(outboxBefore, outboxRows(ds, owner), "a forbidden PATCH must not add an outbox row")
    }

    @Test
    fun `owner PATCH with an uppercase path id is 200`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"upper@example.co","display_name":"Ada"}""")
        val response = client.patch("/${id.toString().uppercase()}") {
            header(HttpHeaders.Authorization, bearer(id))
            contentType(ContentType.Application.Json)
            setBody("""{"display_name":"Ada U"}""")
        }
        assertEquals(200, response.status.value)
        assertEquals("Ada U", response.json()["display_name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `owner PATCH with a braced or dashless path id is 400`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"fmt@example.co","display_name":"Ada"}""")
        val braced = client.patch("/%7B$id%7D") {
            header(HttpHeaders.Authorization, bearer(id))
            contentType(ContentType.Application.Json)
            setBody("""{"display_name":"X"}""")
        }
        assertEquals(400, braced.status.value)
        val dashless = client.patch("/${id.toString().replace("-", "")}") {
            header(HttpHeaders.Authorization, bearer(id))
            contentType(ContentType.Application.Json)
            setBody("""{"display_name":"X"}""")
        }
        assertEquals(400, dashless.status.value)
    }

    @Test
    fun `patch changes display name and bumps updated_at`() = withApi {
        val id = UUID.randomUUID()
        val created = create(id, """{"email":"p@example.co","display_name":"Ada"}""").json()
        val response = patchAs(id, id, """{"display_name":"Ada L"}""")
        assertEquals(200, response.status.value)
        val patched = response.json()
        assertEquals("Ada L", patched["display_name"]!!.jsonPrimitive.content)
        assertTrue(
            Instant.parse(patched["updated_at"]!!.jsonPrimitive.content)
                .isAfter(Instant.parse(created["updated_at"]!!.jsonPrimitive.content)),
        )
    }

    @Test
    fun `patch with an 81 character display name is 400`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"l@example.co","display_name":"Ada"}""")
        assertEquals(400, patchAs(id, id, """{"display_name":"${"x".repeat(81)}"}""").status.value)
    }

    @Test
    fun `patch with a 501 character bio is 400`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"b@example.co","display_name":"Ada"}""")
        assertEquals(400, patchAs(id, id, """{"bio":"${"b".repeat(501)}"}""").status.value)
    }

    @Test
    fun `patch with bio null clears the bio`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"c@example.co","display_name":"Ada","bio":"Hello"}""")
        val response = patchAs(id, id, """{"bio":null}""")
        assertEquals(200, response.status.value)
        assertEquals(JsonNull, response.json()["bio"])
    }

    @Test
    fun `patch with an empty object changes nothing and keeps updated_at`() = withApi {
        val id = UUID.randomUUID()
        val created = create(id, """{"email":"e@example.co","display_name":"Ada"}""").json()
        val response = patchAs(id, id, "{}")
        assertEquals(200, response.status.value)
        assertEquals(
            created["updated_at"]!!.jsonPrimitive.content,
            response.json()["updated_at"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `patch with an empty body is 400`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"f@example.co","display_name":"Ada"}""")
        val response = client.patch("/$id") {
            header(HttpHeaders.Authorization, bearer(id))
            contentType(ContentType.Application.Json)
            setBody("")
        }
        assertEquals(400, response.status.value)
    }

    @Test
    fun `patch of a non-existent id by its owner is 404`() = withApi {
        val id = UUID.randomUUID()
        assertEquals(404, patchAs(id, id, """{"display_name":"Ghost"}""").status.value)
    }

    @Test
    fun `unknown json fields are ignored`() = withApi {
        val id = UUID.randomUUID()
        assertEquals(201, create(id, """{"email":"g@example.co","display_name":"Ada","nickname":"x"}""").status.value)
        assertEquals(200, patchAs(id, id, """{"bio":"ok","extra":1}""").status.value)
    }

    @Test
    fun `body over 64 KB is 413 when content-length is declared`() = withApi {
        val id = UUID.randomUUID()
        val huge = """{"email":"big@example.co","display_name":"Ada","bio":"${"b".repeat(70_000)}"}"""
        assertEquals(413, create(id, huge).status.value)
    }

    @Test
    fun `413 from the declared-length guard carries X-Request-Id, echoed and generated`() = withApi {
        val id = UUID.randomUUID()
        val huge = """{"email":"big@example.co","display_name":"Ada","bio":"${"b".repeat(70_000)}"}"""
        val sent = client.post("/") {
            header(HttpHeaders.Authorization, bearer(id))
            header("X-Request-Id", "req-413")
            contentType(ContentType.Application.Json)
            setBody(huge)
        }
        assertEquals(413, sent.status.value)
        assertEquals("req-413", sent.headers["X-Request-Id"])

        val generated = create(id, huge)
        assertEquals(413, generated.status.value)
        assertFalse(generated.headers["X-Request-Id"].isNullOrBlank())
    }

    @Test
    fun `body of exactly 64 KB is accepted and 64 KB plus one is 413 when content-length is declared`() = withApi {
        assertEquals(201, create(UUID.randomUUID(), paddedBody(65_536)).status.value)
        assertEquals(413, create(UUID.randomUUID(), paddedBody(65_537)).status.value)
    }

    @Test
    fun `body of exactly 64 KB is accepted and 64 KB plus one is 413 without content-length`() = testApplication {
        freshDataSource().use { ds ->
            application {
                module(Deps(ping = { true }, users = JdbcUserRepository(ds), publicKey = TestKeys.publicKey))
            }
            val exact = client.post("/") {
                header(HttpHeaders.Authorization, bearer(UUID.randomUUID()))
                contentType(ContentType.Application.Json)
                setBody(unknownLength(paddedBody(65_536).toByteArray()))
            }
            assertEquals(201, exact.status.value)

            val over = client.post("/") {
                header(HttpHeaders.Authorization, bearer(UUID.randomUUID()))
                contentType(ContentType.Application.Json)
                setBody(unknownLength(paddedBody(65_537).toByteArray()))
            }
            assertEquals(413, over.status.value)
        }
    }

    /** A valid create body of exactly [total] ASCII bytes; the padding sits in an unknown field. */
    private fun paddedBody(total: Int): String {
        val prefix = """{"email":"size${UUID.randomUUID().toString().take(8)}@example.co","display_name":"Ada","pad":""""
        val suffix = "\"}"
        return prefix + "x".repeat(total - prefix.length - suffix.length) + suffix
    }

    @Test
    fun `text plain body on POST is 415 problem json without a stack trace`() = withApi {
        val response = client.post("/") {
            header(HttpHeaders.Authorization, bearer(UUID.randomUUID()))
            contentType(ContentType.Text.Plain)
            setBody("""{"email":"t@example.co","display_name":"Ada"}""")
        }
        assertEquals(415, response.status.value)
        assertTrue(response.headers[HttpHeaders.ContentType]!!.startsWith("application/problem+json"))
        val body = response.bodyAsText()
        assertFalse(body.contains("\tat "), body)
        assertFalse(body.contains("Exception"), body)
    }

    @Test
    fun `text plain body on PATCH is 415 problem json`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"tp@example.co","display_name":"Ada"}""")
        val response = client.patch("/$id") {
            header(HttpHeaders.Authorization, bearer(id))
            contentType(ContentType.Text.Plain)
            setBody("""{"bio":"x"}""")
        }
        assertEquals(415, response.status.value)
        assertTrue(response.headers[HttpHeaders.ContentType]!!.startsWith("application/problem+json"))
    }

    @Test
    fun `body with no content type on POST and PATCH is 415`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"nct@example.co","display_name":"Ada"}""")
        val posted = client.post("/") {
            header(HttpHeaders.Authorization, bearer(UUID.randomUUID()))
            setBody(unknownLength("""{"email":"n@example.co","display_name":"Ada"}""".toByteArray()))
        }
        assertEquals(415, posted.status.value)
        val patched = client.patch("/$id") {
            header(HttpHeaders.Authorization, bearer(id))
            setBody(unknownLength("""{"bio":"x"}""".toByteArray()))
        }
        assertEquals(415, patched.status.value)
    }

    @Test
    fun `patch bio is kept when absent, set by a string and cleared by null`() = withApi {
        val id = UUID.randomUUID()
        val created = create(id, """{"email":"bio@example.co","display_name":"Ada","bio":"Hello"}""").json()
        val createdUpdatedAt = created["updated_at"]!!.jsonPrimitive.content

        val empty = patchAs(id, id, "{}").json()
        assertEquals("Hello", empty["bio"]!!.jsonPrimitive.content)
        assertEquals(createdUpdatedAt, empty["updated_at"]!!.jsonPrimitive.content)

        val renamed = patchAs(id, id, """{"display_name":"New"}""").json()
        assertEquals("New", renamed["display_name"]!!.jsonPrimitive.content)
        assertEquals("Hello", renamed["bio"]!!.jsonPrimitive.content)

        val set = patchAs(id, id, """{"bio":"new"}""").json()
        assertEquals("new", set["bio"]!!.jsonPrimitive.content)

        val cleared = patchAs(id, id, """{"bio":null}""").json()
        assertEquals(JsonNull, cleared["bio"])
    }

    /** Streams [bytes] with no declared length, the way a chunked request arrives. */
    private fun unknownLength(bytes: ByteArray) = object : OutgoingContent.WriteChannelContent() {
        override suspend fun writeTo(channel: ByteWriteChannel) {
            channel.writeFully(bytes)
            channel.flush()
        }
    }

    @Test
    fun `chunked body over 64 KB without content-length is 413`() = testApplication {
        freshDataSource().use { ds ->
            application {
                module(Deps(ping = { true }, users = JdbcUserRepository(ds), publicKey = TestKeys.publicKey))
                // Probe: reports the Content-Length the server saw, so the test shows the request really had none.
                routing { routePost("/probe") { call.respondText(call.request.headers[HttpHeaders.ContentLength] ?: "none") } }
            }
            val id = UUID.randomUUID()
            val probe = client.post("/probe") {
                header(HttpHeaders.Authorization, bearer(id))
                setBody(unknownLength(ByteArray(70_000) { 'a'.code.toByte() }))
            }
            assertEquals("none", probe.bodyAsText(), "the test request must arrive without Content-Length")

            val response = client.post("/") {
                header(HttpHeaders.Authorization, bearer(id))
                contentType(ContentType.Application.Json)
                setBody(unknownLength("""{"email":"chunk@example.co","display_name":"${"x".repeat(70_000)}"}""".toByteArray()))
            }
            assertEquals(413, response.status.value)
        }
    }

    @Test
    fun `chunked body under 64 KB without content-length works`() = testApplication {
        freshDataSource().use { ds ->
            application {
                module(Deps(ping = { true }, users = JdbcUserRepository(ds), publicKey = TestKeys.publicKey))
                routing { routePost("/probe") { call.respondText(call.request.headers[HttpHeaders.ContentLength] ?: "none") } }
            }
            val id = UUID.randomUUID()
            val body = """{"email":"small@example.co","display_name":"Ada","bio":"${"b".repeat(400)}"}""".toByteArray()
            val probe = client.post("/probe") {
                header(HttpHeaders.Authorization, bearer(id))
                setBody(unknownLength(body))
            }
            assertEquals("none", probe.bodyAsText(), "the test request must arrive without Content-Length")

            val response = client.post("/") {
                header(HttpHeaders.Authorization, bearer(id))
                contentType(ContentType.Application.Json)
                setBody(unknownLength(body))
            }
            assertEquals(201, response.status.value)
        }
    }

    @Test
    fun `X-Request-Id is echoed when sent and generated when absent`() = withApi {
        val sent = client.get("/health") { header("X-Request-Id", "req-123") }
        assertEquals("req-123", sent.headers["X-Request-Id"])
        val generated = client.get("/health")
        assertFalse(generated.headers["X-Request-Id"].isNullOrBlank())
    }

    @Test
    fun `control characters in email, display name or bio on POST are 400 problem json, never 500`() = withApi {
        for (ch in listOf("\u0000", "\u0007")) {
            val cases = mapOf(
                "email" to jsonBody("email" to "c$ch@example.co", "display_name" to "Ada"),
                "display_name" to jsonBody("email" to "d$ch@example.co", "display_name" to "Ad${ch}a"),
                "display_name after trim" to jsonBody("email" to "t$ch@example.co", "display_name" to "  $ch Ada  "),
                "bio" to jsonBody("email" to "b$ch@example.co", "display_name" to "Ada", "bio" to "Hi$ch there"),
            )
            for ((field, body) in cases) {
                val response = create(UUID.randomUUID(), body)
                assertEquals(400, response.status.value, "$field with U+${ch.codePointAt(0).toString(16)}")
                assertTrue(response.headers[HttpHeaders.ContentType]!!.startsWith("application/problem+json"), field)
            }
            val named = create(UUID.randomUUID(), cases.getValue("bio"))
            assertTrue(named.json()["errors"]!!.toString().contains("\"field\":\"bio\""), named.bodyAsText())
        }
    }

    @Test
    fun `control characters in display name or bio on PATCH are 400 and never 500`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"pc@example.co","display_name":"Ada"}""")
        for (ch in listOf("\u0000", "\u0007")) {
            val name = patchAs(id, id, jsonBody("display_name" to "Ada$ch"))
            assertEquals(400, name.status.value, "display_name with U+${ch.codePointAt(0).toString(16)}")
            assertTrue(name.headers[HttpHeaders.ContentType]!!.startsWith("application/problem+json"))
            assertEquals(400, patchAs(id, id, jsonBody("bio" to "Hi$ch")).status.value, "bio with U+${ch.codePointAt(0).toString(16)}")
        }
        assertEquals("Ada", getAs(id, id).json()["display_name"]!!.jsonPrimitive.content, "rejected PATCHes change nothing")
    }

    @Test
    fun `email is not patchable, so a control character in a PATCH email is ignored and never a 500`() = withApi {
        val id = UUID.randomUUID()
        create(id, """{"email":"keep@example.co","display_name":"Ada"}""")
        val response = patchAs(id, id, jsonBody("email" to "x\u0000@example.co"))
        assertEquals(200, response.status.value)
        assertEquals("keep@example.co", getAs(id, id).json()["email"]!!.jsonPrimitive.content)
    }

    @Test
    fun `normal unicode in every field is accepted on POST and PATCH`() = withApi {
        val id = UUID.randomUUID()
        val created = create(id, jsonBody("email" to "jose@example.co", "display_name" to "José 😀 Zoë", "bio" to "Café ☕, naïve"))
        assertEquals(201, created.status.value)
        val patched = patchAs(id, id, jsonBody("display_name" to "Zoë 👩🏽‍💻", "bio" to "Crème brûlée"))
        assertEquals(200, patched.status.value)
        assertEquals("Zoë 👩🏽‍💻", patched.json()["display_name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a request that cannot get a connection in time is 503 with Retry-After, and recovers`() {
        freshDataSource(maxPool = 1, connectionTimeoutMs = 300).use { ds ->
            testApplication {
                application {
                    module(Deps(ping = { pingDatabase(ds) }, users = JdbcUserRepository(ds), publicKey = TestKeys.publicKey))
                }
                val id = UUID.randomUUID()
                assertEquals(201, create(id, """{"email":"busy@example.co","display_name":"Ada"}""").status.value)

                val held = ds.connection // the only pooled connection is now taken
                try {
                    val started = System.nanoTime()
                    val read = getAs(id, id)
                    val ms = (System.nanoTime() - started) / 1_000_000
                    assertEquals(503, read.status.value, read.bodyAsText())
                    assertEquals("1", read.headers[HttpHeaders.RetryAfter])
                    assertTrue(read.headers[HttpHeaders.ContentType]!!.startsWith("application/problem+json"))
                    assertTrue(ms < 2000, "GET took $ms ms with the pool exhausted")

                    val health = client.get("/health")
                    assertEquals(503, health.status.value)
                    assertEquals("""{"status":"down"}""", health.bodyAsText())
                } finally {
                    held.close()
                }

                assertEquals(200, getAs(id, id).status.value, "GET recovers once the connection is back")
                assertEquals(200, client.get("/health").status.value, "health recovers once the connection is back")
            }
        }
    }

    @Test
    fun `an invalid incoming X-Request-Id is replaced by a generated one, never a 500`() = withApi {
        val id = UUID.randomUUID()
        val shape = Regex("[A-Za-z0-9._-]{1,128}")
        for ((n, bad) in listOf("r".repeat(129), "has a space").withIndex()) {
            val id = UUID.randomUUID()
            val created = client.post("/") {
                header(HttpHeaders.Authorization, bearer(id))
                header("X-Request-Id", bad)
                contentType(ContentType.Application.Json)
                setBody(jsonBody("email" to "rid$n@example.co", "display_name" to "Ada"))
            }
            assertEquals(201, created.status.value, "bad id '${bad.take(12)}...'")
            val generated = created.headers["X-Request-Id"]
            assertNotNull(generated)
            assertTrue(shape.matches(generated), "generated id '$generated' must be valid")
            assertNotEquals(bad, generated)
        }
    }

    /** A valid JSON object of string fields, with every control character escaped the JSON way. */
    private fun jsonBody(vararg fields: Pair<String, String>): String =
        JsonObject(fields.associate { it.first to JsonPrimitive(it.second) }).toString()

    /** Rows in `outbox` for one aggregate, counted through the test pool. */
    private fun outboxRows(ds: DataSource, aggregate: UUID): Int = ds.connection.use { c ->
        c.prepareStatement("SELECT count(*) FROM outbox WHERE aggregate_id = ?").use { st ->
            st.setObject(1, aggregate)
            st.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    /**
     * Forces the overlap the race tests need. An uncommitted INSERT of [winnerId] and [winnerEmail] holds the keys on
     * its own connection; [contender] then runs on a real IO thread and must block on the unique index (seen in
     * pg_stat_activity). Only after it is blocked is the winner committed. Returns the contender's HTTP status.
     */
    private suspend fun ApplicationTestBuilder.contendWithUncommitted(
        ds: DataSource,
        winnerId: UUID,
        winnerEmail: String,
        contender: suspend () -> HttpResponse,
    ): Int {
        val holder = ds.connection
        try {
            holder.autoCommit = false
            holder.prepareStatement("INSERT INTO users (id, email, display_name) VALUES (?, ?, 'Winner')").use { st ->
                st.setObject(1, winnerId)
                st.setString(2, winnerEmail)
                st.executeUpdate()
            }
            return coroutineScope {
                val contending = async(Dispatchers.IO) { contender().status.value }
                try {
                    awaitBlockedOnLock(holder)
                } catch (e: Throwable) {
                    holder.rollback() // release the contender so the scope does not wait for it forever
                    throw e
                }
                holder.commit()
                contending.await()
            }
        } finally {
            holder.close()
        }
    }

    /**
     * Polls until a backend of this database waits on a lock. The test body runs under runTest, whose delay() is
     * virtual, so the wait uses real sleeps on an IO thread.
     */
    private suspend fun awaitBlockedOnLock(holder: java.sql.Connection) {
        repeat(250) {
            val waiting = holder.createStatement().use { st ->
                // pg_stat_activity is a per-transaction snapshot: refresh it, the holder's transaction is still open.
                st.execute("SELECT pg_stat_clear_snapshot()")
                st.executeQuery(
                    "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'",
                ).use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
            if (waiting > 0) return
            withContext(Dispatchers.IO) { Thread.sleep(20) }
        }
        error("the contending create never blocked on the unique index")
    }

}
