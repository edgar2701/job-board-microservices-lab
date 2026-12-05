package jobboard.users

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** A fresh RSA key pair per test JVM. Tests never touch `.state/`. */
object TestKeys {
    val pair: KeyPair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
    val publicKey: RSAPublicKey get() = pair.public as RSAPublicKey

    /** The public key as an X.509 SPKI PEM, the same format the service reads from JWT_PUBLIC_KEY_FILE. */
    val publicPem: String get() {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.public.encoded)
        return "-----BEGIN PUBLIC KEY-----\n$b64\n-----END PUBLIC KEY-----\n"
    }
}

/** An RS256 access token shaped like the auth service's tokens. Override a claim to build a bad one. */
fun TestKeys.token(
    sub: UUID,
    iss: String = "job-board-auth",
    aud: String = "job-board",
    expiresIn: Duration = 5.minutes,
    key: PrivateKey = pair.private,
): String {
    val now = Instant.now()
    return JWT.create()
        .withIssuer(iss)
        .withAudience(aud)
        .withSubject(sub.toString())
        .withIssuedAt(Date.from(now))
        .withExpiresAt(Date.from(now.plusMillis(expiresIn.inWholeMilliseconds)))
        .sign(Algorithm.RSA256(null, key as RSAPrivateKey))
}
