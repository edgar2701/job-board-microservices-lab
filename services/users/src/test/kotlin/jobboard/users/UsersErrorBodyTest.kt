package jobboard.users

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/** Error bodies with a repository that throws. No database, so it stays in the default tier. */
class UsersErrorBodyTest {

    @Test
    fun `a 500 body carries no exception message or stack trace`() {
        val boom = object : UserRepository {
            override fun create(id: UUID, c: CreateUser): User = throw IllegalStateException("boom-secret")
            override fun find(id: UUID): User? = throw IllegalStateException("boom-secret")
            override fun patch(id: UUID, p: PatchUser): User? = throw IllegalStateException("boom-secret")
        }
        testApplication {
            application { module(Deps(ping = { true }, users = boom, publicKey = TestKeys.publicKey)) }
            val caller = UUID.randomUUID()
            val response = client.get("/${UUID.randomUUID()}") {
                header(HttpHeaders.Authorization, "Bearer ${TestKeys.token(caller)}")
            }
            assertEquals(500, response.status.value)
            val body = response.bodyAsText()
            assertFalse(body.contains("boom-secret"), body)
            assertFalse(body.contains("\tat "), body)
            assertNotNull(Json.parseToJsonElement(body).jsonObject["status"])
        }
    }
}
