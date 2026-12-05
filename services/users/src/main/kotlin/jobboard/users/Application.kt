package jobboard.users

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.opentelemetry.context.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Collaborators the HTTP layer needs. [publicKey] verifies bearer tokens (RS256). */
class Deps(
    val ping: () -> Boolean,
    val users: UserRepository,
    val publicKey: RSAPublicKey,
    /** False when a configured relay loop has ended; /health then answers 503. */
    val relayAlive: () -> Boolean = { true },
)

private const val REQUEST_ID_HEADER = "X-Request-Id"
private val REQUEST_ID_SHAPE = Regex("[A-Za-z0-9._-]{1,128}")
private const val MAX_BODY_BYTES = 64 * 1024
private val REQUEST_STARTED = AttributeKey<Long>("requestStartedNanos")
const val ACCESS_LOGGER = "jobboard.users.access"

fun Application.module(deps: Deps) {
    // Installed before the Setup guard below: Setup interceptors run in installation order, so the
    // request id is in place before the 413 fast path responds and its reply carries X-Request-Id.
    install(CallId) {
        retrieveFromHeader(REQUEST_ID_HEADER)
        verify { REQUEST_ID_SHAPE.matches(it) }
        generate { UUID.randomUUID().toString() }
        replyToHeader(REQUEST_ID_HEADER)
    }

    intercept(ApplicationCallPipeline.Setup) {
        call.attributes.put(REQUEST_STARTED, System.nanoTime())
        // Body guard, fast path: a declared length over the limit is refused before any read.
        val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > MAX_BODY_BYTES) {
            call.respondProblem(HttpStatusCode.PayloadTooLarge, "Payload Too Large", "request body exceeds 64 KB")
            finish()
        }
    }

    // Body guard, unknown length: bodies are read up to the limit, then fail with PayloadTooLarge.
    receivePipeline.intercept(ApplicationReceivePipeline.Before) { subject ->
        val channel = subject as? ByteReadChannel
        if (channel == null) proceed() else proceedWith(boundedCopy(channel))
    }

    // One access line per request. Each field is an MDC entry, so the JSON encoder writes it as a top-level field
    // (method, path, status, duration_ms, request_id). The query string, headers and bodies are never logged.
    install(CallLogging) {
        logger = LoggerFactory.getLogger(ACCESS_LOGGER)
        format { "request" }
        callIdMdc("request_id")
        mdc("method") { it.request.local.method.value }
        mdc("path") { it.request.path() }
        mdc("status") { it.response.status()?.value?.toString() }
        mdc("duration_ms") { call ->
            call.attributes.getOrNull(REQUEST_STARTED)?.let { ((System.nanoTime() - it) / 1_000_000).toString() }
        }
    }
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true })
    }
    installErrorPages()
    installAuth(deps.publicKey)

    routing {
        get("/health") {
            // A dead relay loop is reported first: nothing is published until a restart, whatever the database says.
            if (!deps.relayAlive()) {
                call.respondText("""{"status":"down","relay":"stopped"}""", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
                return@get
            }
            val up = pingWithin(HEALTH_TIMEOUT) { deps.ping() }
            if (up) {
                call.respondText("""{"status":"up"}""", ContentType.Application.Json, HttpStatusCode.OK)
            } else {
                call.respondText("""{"status":"down"}""", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
            }
        }

        authenticate(JWT_AUTH) {
            post("/") {
                val id = call.callerId()
                val raw = call.receive<CreateUser>()
                val input = raw.copy(email = normalizeEmail(raw.email), displayName = raw.displayName.trim())
                val errors = validate(input)
                if (errors.isNotEmpty()) {
                    return@post call.respondProblem(HttpStatusCode.BadRequest, "Validation failed", errors = errors)
                }
                val user = onIo { deps.users.create(id, input) }
                call.respond(HttpStatusCode.Created, user)
            }

            get("/{id}") {
                val caller = call.callerId()
                val id = call.userIdOrRespond() ?: return@get
                val user = onIo { deps.users.find(id) }
                when {
                    user == null -> call.respondProblem(HttpStatusCode.NotFound, "Not Found")
                    user.id == caller.toString() -> call.respond(user)
                    else -> call.respond(user.toPublic())
                }
            }

            patch("/{id}") {
                val caller = call.callerId()
                val id = call.userIdOrRespond() ?: return@patch
                if (caller != id) {
                    return@patch call.respondProblem(HttpStatusCode.Forbidden, "Forbidden", "you can only change your own profile")
                }
                val body: JsonObject = call.receive()
                val raw = patchFromJson(body)
                val input = raw.copy(displayName = raw.displayName?.trim())
                val errors = validate(input)
                if (errors.isNotEmpty()) {
                    return@patch call.respondProblem(HttpStatusCode.BadRequest, "Validation failed", errors = errors)
                }
                val user = onIo { deps.users.patch(id, input) }
                if (user == null) {
                    call.respondProblem(HttpStatusCode.NotFound, "Not Found")
                } else {
                    call.respond(user)
                }
            }
        }
    }
}

private val HEALTH_TIMEOUT = 2.seconds

/**
 * Scope for health pings: they run on the IO dispatcher and nobody waits for them past the timeout.
 * A ping blocked in JDBC cannot be interrupted, so it must not hold the response; it finishes (or fails)
 * on its own thread, bounded by the pool's connection timeout.
 */
private val healthPings = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Runs [ping] on the IO dispatcher and answers within [timeout]: true only when the ping returns true in time.
 * A ping that throws counts as down. The timer runs on the IO dispatcher too, so it is real time, not the
 * test scheduler's virtual time.
 */
suspend fun pingWithin(timeout: Duration, ping: () -> Boolean): Boolean = coroutineScope {
    val answer = CompletableDeferred<Boolean>()
    healthPings.launch { answer.complete(runCatching { ping() }.getOrDefault(false)) }
    val timer = healthPings.launch {
        delay(timeout)
        answer.complete(false)
    }
    val up = answer.await()
    timer.cancel()
    up
}

/**
 * Runs the blocking repository call [block] on the IO dispatcher with the caller's OpenTelemetry context current.
 * The context is captured on the request thread first: a span is current there, not on the IO thread, and the
 * outbox insert reads `Span.current()`.
 */
internal suspend fun <T> onIo(block: () -> T): T {
    val otel = Context.current()
    return withContext(Dispatchers.IO) { otel.makeCurrent().use { block() } }
}

/** Returns the path id, or answers 400 and returns null. */
private suspend fun ApplicationCall.userIdOrRespond(): UUID? {
    val raw = parameters["id"].orEmpty()
    if (UUID_SHAPE.matches(raw)) return UUID.fromString(raw)
    respondProblem(HttpStatusCode.BadRequest, "Bad Request", "id must be a UUID")
    return null
}

/** Reads the whole body up to [MAX_BODY_BYTES] and fails with [PayloadTooLarge] past it. */
private suspend fun boundedCopy(channel: ByteReadChannel): ByteReadChannel {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (true) {
        val n = channel.readAvailable(buffer)
        if (n < 0) break
        if (out.size() + n > MAX_BODY_BYTES) throw PayloadTooLarge()
        out.write(buffer, 0, n)
    }
    return ByteReadChannel(out.toByteArray())
}
