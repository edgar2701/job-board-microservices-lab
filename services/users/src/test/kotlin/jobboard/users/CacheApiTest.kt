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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Default tier: the repository is CountingUsers (in memory) and Valkey is a dead port, so smart-cache works from memory.
// These tests check the API and cache behaviour, not SQL, so no Postgres is needed.

private suspend fun ApplicationTestBuilder.createAs(sub: UUID, body: String): HttpResponse =
    client.post("/") {
        header(HttpHeaders.Authorization, "Bearer ${TestKeys.token(sub)}")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

class CacheApiTest {

    @Test
    fun `GET still answers 200 within 1 second when valkey is at a dead port`() = withDeadValkey { caches ->
        testApplication {
            val db = CountingUsers()
            val users = SmartCachedUsers(db, caches)
            application { module(Deps(ping = { true }, users = users, publicKey = TestKeys.publicKey)) }

            val owner = UUID.randomUUID()
            assertEquals(201, createAs(owner, """{"email":"dead@example.co","display_name":"Ada"}""").status.value)

            val started = System.nanoTime()
            val response = client.get("/$owner") { header(HttpHeaders.Authorization, "Bearer ${TestKeys.token(owner)}") }
            val ms = (System.nanoTime() - started) / 1_000_000
            assertEquals(200, response.status.value)
            assertTrue(ms < 1000, "GET took $ms ms with valkey down, must be under 1 s")
            assertEquals("dead@example.co", Json.parseToJsonElement(response.bodyAsText()).jsonObject["email"]!!.jsonPrimitive.content)

            val patched = client.patch("/$owner") {
                header(HttpHeaders.Authorization, "Bearer ${TestKeys.token(owner)}")
                contentType(ContentType.Application.Json)
                setBody("""{"display_name":"Ada L"}""")
            }
            assertEquals(200, patched.status.value, "PATCH must not fail when the invalidation cannot reach valkey")
        }
    }

    @Test
    fun `non-owner still gets no email when the profile comes from the cache`() = withDeadValkey { caches ->
        testApplication {
            val db = CountingUsers()
            application {
                module(Deps(ping = { true }, users = SmartCachedUsers(db, caches), publicKey = TestKeys.publicKey))
            }

            val owner = UUID.randomUUID()
            assertEquals(201, createAs(owner, """{"email":"cached@example.co","display_name":"Ada"}""").status.value)

            // The owner's read misses the cache, reads the repository and fills the cache.
            val asOwner = client.get("/$owner") { header(HttpHeaders.Authorization, "Bearer ${TestKeys.token(owner)}") }
            assertEquals("cached@example.co", Json.parseToJsonElement(asOwner.bodyAsText()).jsonObject["email"]!!.jsonPrimitive.content)
            assertEquals(1, db.finds.get())

            // Another user's read must come from the cache and still omit the email.
            val stranger = UUID.randomUUID()
            val asStranger = client.get("/$owner") { header(HttpHeaders.Authorization, "Bearer ${TestKeys.token(stranger)}") }
            assertEquals(200, asStranger.status.value)
            assertEquals(1, db.finds.get(), "the stranger's read must be served from the cache")
            val body = asStranger.bodyAsText()
            assertFalse(Json.parseToJsonElement(body).jsonObject.containsKey("email"), body)
            assertEquals("Ada", Json.parseToJsonElement(body).jsonObject["display_name"]!!.jsonPrimitive.content)
        }
    }
}
