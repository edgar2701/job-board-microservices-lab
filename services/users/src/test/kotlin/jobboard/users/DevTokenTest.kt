package jobboard.users

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DevTokenTest {

    /** A temp directory (never the repo's `.state`) holding a PKCS#8 key at `<rel>`. */
    private fun keyAt(rel: String): Path {
        val root = Files.createTempDirectory("devtoken-test")
        val file = root.resolve(rel)
        Files.createDirectories(file.parent)
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(TestKeys.pair.private.encoded)
        Files.writeString(file, "-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----\n")
        return file
    }

    @Test
    fun `rejects a non-canonical sub`() {
        val key = keyAt(".state/users/jwt-private.pem")
        assertFailsWith<IllegalArgumentException> { devToken("1-1-1-1-1", key.toString()) }
    }

    @Test
    fun `rejects a key outside the state users directory`() {
        val key = keyAt("keys/jwt-private.pem")
        assertFailsWith<IllegalArgumentException> { devToken(UUID.randomUUID().toString(), key.toString()) }
    }

    @Test
    fun `rejects a key in a users directory that is not under dot state`() {
        val key = keyAt("users/jwt-private.pem")
        assertFailsWith<IllegalArgumentException> { devToken(UUID.randomUUID().toString(), key.toString()) }
    }

    @Test
    fun `accepts a key under dot state users and the token verifies`() {
        val sub = UUID.randomUUID()
        val key = keyAt(".state/users/jwt-private.pem")
        val token = devToken(sub.toString().uppercase(), key.toString())
        val decoded = JWT.require(Algorithm.RSA256(TestKeys.publicKey, null))
            .withIssuer("job-board-auth")
            .withAudience("job-board")
            .build()
            .verify(token)
        assertEquals(sub.toString(), decoded.subject)
    }
}
