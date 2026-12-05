package jobboard.users

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentType
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.sql.SQLTransientConnectionException

@Serializable
data class FieldError(val field: String, val message: String)

/** Thrown by the body guard when a request body is over 64 KB. */
class PayloadTooLarge : RuntimeException("request body exceeds 64 KB")

@Serializable
private data class Problem(
    val type: String = "about:blank",
    val title: String,
    val status: Int,
    val detail: String? = null,
    val errors: List<FieldError>? = null,
)

private val problemJson = Json {
    encodeDefaults = true
    explicitNulls = false
}

private val PROBLEM_JSON = ContentType("application", "problem+json")
private val log = LoggerFactory.getLogger("jobboard.users.problems")

/** RFC 9457 body. Never carries exception messages or stack traces. */
suspend fun ApplicationCall.respondProblem(
    status: HttpStatusCode,
    title: String,
    detail: String? = null,
    errors: List<FieldError>? = null,
) {
    val body = problemJson.encodeToString(
        Problem.serializer(),
        Problem(title = title, status = status.value, detail = detail, errors = errors),
    )
    respondText(body, PROBLEM_JSON, status)
}

fun Application.installErrorPages() {
    install(StatusPages) {
        // The pool could not hand out a connection within connectionTimeout: the request is not wrong, so 503 + retry.
        exception<SQLTransientConnectionException> { call, _ ->
            call.response.header(HttpHeaders.RetryAfter, "1")
            call.respondProblem(HttpStatusCode.ServiceUnavailable, "Service Unavailable", "the database is busy, retry shortly")
        }
        exception<DuplicateUser> { call, _ ->
            call.respondProblem(HttpStatusCode.Conflict, "Conflict", "a profile with this id or email already exists")
        }
        exception<PayloadTooLarge> { call, _ ->
            call.respondProblem(HttpStatusCode.PayloadTooLarge, "Payload Too Large", "request body exceeds 64 KB")
        }
        // A body that cannot be read as the requested type: wrong or missing Content-Type is 415,
        // a JSON body that does not fit the type is 400. (Ktor reports both as this exception.)
        exception<CannotTransformContentToTypeException> { call, _ ->
            if (call.request.contentType().match(ContentType.Application.Json)) {
                call.respondProblem(HttpStatusCode.BadRequest, "Bad Request", "malformed request body")
            } else {
                call.respondProblem(HttpStatusCode.UnsupportedMediaType, "Unsupported Media Type", "Content-Type must be application/json")
            }
        }
        exception<BadRequestException> { call, _ ->
            call.respondProblem(HttpStatusCode.BadRequest, "Bad Request", "malformed request")
        }
        exception<SerializationException> { call, _ ->
            call.respondProblem(HttpStatusCode.BadRequest, "Bad Request", "malformed request body")
        }
        status(HttpStatusCode.NotFound) { call, _ ->
            call.respondProblem(HttpStatusCode.NotFound, "Not Found")
        }
        exception<Throwable> { call, cause ->
            log.error("unhandled error on {} {}", call.request.local.method.value, call.request.path(), cause)
            call.respondProblem(HttpStatusCode.InternalServerError, "Internal Server Error")
        }
    }
}
