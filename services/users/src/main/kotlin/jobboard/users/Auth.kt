package jobboard.users

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.principal
import io.ktor.server.response.header
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID

const val JWT_AUTH = "jwt"
const val JWT_ISSUER = "job-board-auth"
const val JWT_AUDIENCE = "job-board"

private const val PEM_BEGIN = "-----BEGIN PUBLIC KEY-----"
private const val PEM_END = "-----END PUBLIC KEY-----"
private const val MIN_RSA_BITS = 2048

/** Parses an X.509 SPKI PEM (`-----BEGIN PUBLIC KEY-----`) RSA public key. */
fun loadPublicKey(pem: String): RSAPublicKey {
    require(pem.contains(PEM_BEGIN) && pem.contains(PEM_END)) {
        "public key must be PEM X.509 SPKI (-----BEGIN PUBLIC KEY-----)"
    }
    val der = Base64.getMimeDecoder().decode(pem.substringAfter(PEM_BEGIN).substringBefore(PEM_END))
    val key = try {
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
    } catch (e: GeneralSecurityException) {
        throw IllegalArgumentException("public key is not a valid RSA X.509 key", e)
    }
    val rsa = key as? RSAPublicKey ?: throw IllegalArgumentException("public key is not an RSA key")
    require(rsa.modulus.bitLength() >= MIN_RSA_BITS) { "public key must be an RSA key of at least $MIN_RSA_BITS bits" }
    return rsa
}

/**
 * Startup gate: the service has no unauthenticated mode, so a missing or unreadable key file
 * is an error. The message names the variable so the operator knows what to fix.
 */
fun loadPublicKeyFromFile(path: String?): RSAPublicKey {
    require(!path.isNullOrBlank()) {
        "JWT_PUBLIC_KEY_FILE is not set; the service refuses to start without a token verification key"
    }
    val pem = try {
        File(path).readText()
    } catch (e: IOException) {
        throw IllegalArgumentException("JWT_PUBLIC_KEY_FILE is unreadable: $path", e)
    }
    return loadPublicKey(pem)
}

/** Verifies RS256 bearer tokens: issuer, audience, required exp, UUID subject. */
fun Application.installAuth(key: RSAPublicKey) {
    install(Authentication) {
        jwt(JWT_AUTH) {
            verifier(
                JWT.require(Algorithm.RSA256(key, null))
                    .withIssuer(JWT_ISSUER)
                    .withAudience(JWT_AUDIENCE)
                    .acceptLeeway(30)
                    .withClaimPresence("exp")
                    .build(),
            )
            validate { credential ->
                val payload = credential.payload
                val subject = payload.subject
                val subjectIsUuid = subject != null && CANONICAL_SUB.matches(subject)
                if (subjectIsUuid && payload.expiresAt != null) JWTPrincipal(payload) else null
            }
            challenge { _, _ ->
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                call.respondProblem(
                    HttpStatusCode.Unauthorized,
                    "Unauthorized",
                    "a valid bearer token is required",
                )
            }
        }
    }
}

/** The caller's user id, from the verified `sub` claim. Only valid inside an authenticated route. */
fun ApplicationCall.callerId(): UUID {
    val subject = checkNotNull(principal<JWTPrincipal>()).payload.subject
    require(CANONICAL_SUB.matches(subject)) { "verified sub is not a canonical UUID" }
    return UUID.fromString(subject)
}
