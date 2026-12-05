package jobboard.users

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID

/**
 * Dev-only token printer behind `just users-token <uuid>`.
 * Args: `<uuid> <path to PKCS#8 private key PEM>`. Prints only the token on stdout.
 */
fun main(args: Array<String>) {
    require(args.size == 2) { "usage: <uuid> <private-key-pem>" }
    println(devToken(args[0], args[1]))
}

internal fun devToken(sub: String, keyPath: String): String {
    require(UUID_SHAPE.matches(sub)) { "sub must be a canonical UUID (8-4-4-4-12 hex digits)" }
    val key = loadDevPrivateKey(readStateUsersKey(keyPath))
    val now = Instant.now()
    return JWT.create()
        .withIssuer("job-board-auth")
        .withAudience("job-board")
        .withSubject(UUID.fromString(sub).toString())
        .withIssuedAt(Date.from(now))
        .withExpiresAt(Date.from(now.plus(Duration.ofHours(1))))
        .sign(Algorithm.RSA256(null, key))
}

/** Reads the key only if its real (symlink-resolved) location is `<repo>/.state/users/<file>`. */
private fun readStateUsersKey(keyPath: String): String {
    val path = Path.of(keyPath).toAbsolutePath().normalize()
    require(Files.isRegularFile(path)) { "private key file not found" }
    val real = path.toRealPath()
    val usersDir = real.parent
    val stateDir = usersDir?.parent
    require(usersDir?.fileName?.toString() == "users" && stateDir?.fileName?.toString() == ".state") {
        "private key must be under .state/users in the repo"
    }
    return Files.readString(real)
}

private fun loadDevPrivateKey(pem: String): RSAPrivateKey {
    val begin = "-----BEGIN PRIVATE KEY-----"
    val end = "-----END PRIVATE KEY-----"
    require(pem.contains(begin) && pem.contains(end)) { "private key must be PKCS#8 PEM" }
    val der = Base64.getMimeDecoder().decode(pem.substringAfter(begin).substringBefore(end))
    return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der)) as RSAPrivateKey
}
