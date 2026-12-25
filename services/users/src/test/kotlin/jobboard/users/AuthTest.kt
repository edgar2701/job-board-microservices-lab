package jobboard.users

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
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
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Repository for auth tests: a token that passes auth reaches `find`, which answers "not found". */
private object NoDb : UserRepository {
    override fun create(id: UUID, c: CreateUser): User = error("auth tests never create")
    override fun find(id: UUID): User? = null
    override fun patch(id: UUID, p: PatchUser): User? = error("auth tests never patch")
}

private fun authApp(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
    application { module(Deps(ping = { true }, users = NoDb, publicKey = TestKeys.publicKey)) }
    test()
}

/** GET of some profile with the given raw Authorization header value (null = no header). */
private suspend fun ApplicationTestBuilder.getWithAuth(authorization: String?): HttpResponse =
    client.get("/${UUID.randomUUID()}") {
        if (authorization != null) header(HttpHeaders.Authorization, authorization)
    }

private suspend fun ApplicationTestBuilder.getWithToken(token: String): HttpResponse =
    getWithAuth("Bearer $token")

private val b64 = Base64.getUrlEncoder().withoutPadding()

private fun rawJwt(header: String, payload: String): String =
    "${b64.encodeToString(header.toByteArray())}.${b64.encodeToString(payload.toByteArray())}."

private fun signedBase(sub: String = UUID.randomUUID().toString()) = JWT.create()
    .withIssuer("job-board-auth")
    .withAudience("job-board")
    .withSubject(sub)
    .withIssuedAt(Date())

class AuthTest {

    private suspend fun assertUnauthorized(response: HttpResponse) {
        assertEquals(401, response.status.value)
        assertEquals("Bearer", response.headers[HttpHeaders.WWWAuthenticate]?.substringBefore(' '))
        assertTrue(response.headers[HttpHeaders.ContentType]!!.startsWith("application/problem+json"))
        val body = response.bodyAsText()
        assertTrue(body.contains("\"status\":401"), body)
        assertFalse(body.contains("Exception"), body)
        assertFalse(body.contains("\tat "), body)
    }

    @Test
    fun `no authorization header is 401`() = authApp {
        assertUnauthorized(getWithAuth(null))
    }

    @Test
    fun `every route except health requires a token`() = authApp {
        assertUnauthorized(client.post("/") { contentType(ContentType.Application.Json); setBody("{}") })
        assertUnauthorized(client.patch("/${UUID.randomUUID()}") { contentType(ContentType.Application.Json); setBody("{}") })
        assertEquals(200, client.get("/health").status.value)
    }

    @Test
    fun `garbage token is 401`() = authApp {
        assertUnauthorized(getWithToken("not-a-jwt"))
        assertUnauthorized(getWithToken("a.b.c"))
    }

    @Test
    fun `non bearer scheme is 401`() = authApp {
        assertUnauthorized(getWithAuth("Basic dXNlcjpwYXNz"))
    }

    @Test
    fun `expired token is 401`() = authApp {
        assertUnauthorized(getWithToken(TestKeys.token(UUID.randomUUID(), expiresIn = (-5).minutes)))
    }

    @Test
    fun `wrong issuer is 401`() = authApp {
        assertUnauthorized(getWithToken(TestKeys.token(UUID.randomUUID(), iss = "someone-else")))
    }

    @Test
    fun `wrong audience is 401`() = authApp {
        assertUnauthorized(getWithToken(TestKeys.token(UUID.randomUUID(), aud = "other-service")))
    }

    @Test
    fun `token signed by another key is 401`() {
        val other = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val token = TestKeys.token(UUID.randomUUID(), key = other.private)
        authApp { assertUnauthorized(getWithToken(token)) }
    }

    @Test
    fun `alg none token is 401`() = authApp {
        val exp = Instant.now().plusSeconds(3600).epochSecond
        val token = rawJwt(
            """{"alg":"none","typ":"JWT"}""",
            """{"iss":"job-board-auth","aud":"job-board","sub":"${UUID.randomUUID()}","exp":$exp}""",
        )
        assertUnauthorized(getWithToken(token))
    }

    @Test
    fun `HS256 token signed with the public key as the secret is 401`() = authApp {
        val token = signedBase(UUID.randomUUID().toString())
            .withExpiresAt(Date.from(Instant.now().plusSeconds(600)))
            .sign(Algorithm.HMAC256(TestKeys.publicPem))
        assertUnauthorized(getWithToken(token))
    }

    @Test
    fun `token without exp is 401`() = authApp {
        val token = signedBase().sign(Algorithm.RSA256(null, TestKeys.pair.private as RSAPrivateKey))
        assertUnauthorized(getWithToken(token))
    }

    @Test
    fun `nbf in the future is 401`() = authApp {
        val token = signedBase()
            .withNotBefore(Date.from(Instant.now().plusSeconds(3600)))
            .withExpiresAt(Date.from(Instant.now().plusSeconds(7200)))
            .sign(Algorithm.RSA256(null, TestKeys.pair.private as RSAPrivateKey))
        assertUnauthorized(getWithToken(token))
    }

    @Test
    fun `sub that is not a UUID is 401`() = authApp {
        val token = signedBase("not-a-uuid")
            .withExpiresAt(Date.from(Instant.now().plusSeconds(600)))
            .sign(Algorithm.RSA256(null, TestKeys.pair.private as RSAPrivateKey))
        assertUnauthorized(getWithToken(token))
    }

    @Test
    fun `validly signed sub that UUID parses but is not canonical is 401`() = authApp {
        val token = signedBase("1-1-1-1-1")
            .withExpiresAt(Date.from(Instant.now().plusSeconds(600)))
            .sign(Algorithm.RSA256(null, TestKeys.pair.private as RSAPrivateKey))
        assertUnauthorized(getWithToken(token))
    }

    @Test
    fun `a valid token reaches the handler`() = authApp {
        val response = getWithToken(TestKeys.token(UUID.randomUUID(), expiresIn = 2.minutes))
        assertEquals(404, response.status.value)
    }

    @Test
    fun `loadPublicKey reads the X509 SPKI PEM`() {
        val key = loadPublicKey(TestKeys.publicPem)
        assertEquals(TestKeys.publicKey, key)
    }

    /** A PEM block with [label] around the Base64 of [der], 64 columns like the files on disk. */
    private fun pem(label: String, der: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN $label-----\n$b64\n-----END $label-----\n"
    }

    @Test
    fun `loadPublicKey refuses garbage text`() {
        assertFailsWith<IllegalArgumentException> { loadPublicKey("this is not a key") }
    }

    @Test
    fun `loadPublicKey refuses an EC public key in SPKI PEM`() {
        val ec = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertFailsWith<IllegalArgumentException> { loadPublicKey(pem("PUBLIC KEY", ec.public.encoded)) }
    }

    @Test
    fun `loadPublicKey refuses a PKCS1 RSA PUBLIC KEY PEM`() {
        assertFailsWith<IllegalArgumentException> { loadPublicKey(pem("RSA PUBLIC KEY", TestKeys.pair.public.encoded)) }
    }

    @Test
    fun `loadPublicKey refuses a private key PEM`() {
        assertFailsWith<IllegalArgumentException> { loadPublicKey(pem("PRIVATE KEY", TestKeys.pair.private.encoded)) }
    }

    @Test
    fun `loadPublicKey refuses an RSA key under 2048 bits`() {
        val small = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        assertFailsWith<IllegalArgumentException> { loadPublicKey(pem("PUBLIC KEY", small.public.encoded)) }
    }

    @Test
    fun `a subject in uppercase hex is 401 and the canonical lowercase one passes`() = authApp {
        val key = TestKeys.pair.private as RSAPrivateKey
        // A valid token needs exp (the validator requires it), so the helper adds it to signedBase.
        fun tokenFor(sub: String) = signedBase(sub)
            .withExpiresAt(Date(System.currentTimeMillis() + 300_000))
            .sign(Algorithm.RSA256(null, key))
        val lower = UUID.randomUUID().toString()
        // Control: the canonical subject reaches the repository, which answers not found.
        assertEquals(404, getWithToken(tokenFor(lower)).status.value)
        // Auth issues lowercase only; the contract asks for the canonical form, so capitals are rejected.
        assertUnauthorized(getWithToken(tokenFor(lower.uppercase())))
    }

    @Test
    fun `loadPublicKeyFromFile refuses an unset path and names the variable`() {
        val ex = assertFailsWith<IllegalArgumentException> { loadPublicKeyFromFile(null) }
        assertTrue(ex.message!!.contains("JWT_PUBLIC_KEY_FILE"), ex.message)
    }

    @Test
    fun `loadPublicKeyFromFile refuses an unreadable path and names the variable`() {
        val ex = assertFailsWith<IllegalArgumentException> { loadPublicKeyFromFile("/nonexistent-dir/absent.pem") }
        assertTrue(ex.message!!.contains("JWT_PUBLIC_KEY_FILE"), ex.message)
    }
}
