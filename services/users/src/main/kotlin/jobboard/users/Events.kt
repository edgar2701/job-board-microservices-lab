package jobboard.users

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * The event envelope published to `users.events` (value = this JSON, key = user id).
 * [id] equals the outbox row id and never changes on retries, so consumers can dedupe on it.
 */
@Serializable
data class Envelope(
    val id: String,
    val type: String,
    val version: Int,
    @SerialName("occurred_at") val occurredAt: String,
    @SerialName("trace_id") val traceId: String?,
    val data: JsonObject,
)

/** Explicit nulls and defaults, so `trace_id` is always present (null when there is no trace). */
val EventJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
}

/** Builds the envelope for a user change. [outboxId] is generated once, at insert. */
fun userEvent(outboxId: UUID, type: String, u: User, now: Instant, traceId: String?): Envelope = Envelope(
    id = outboxId.toString(),
    type = type,
    version = 1,
    occurredAt = now.toString(),
    traceId = traceId,
    data = buildJsonObject {
        put("id", u.id)
        put("email", u.email)
        put("display_name", u.displayName)
        put("bio", u.bio?.let { JsonPrimitive(it) } ?: JsonNull)
    },
)
