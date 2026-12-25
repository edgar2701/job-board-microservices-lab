package jobboard.users

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.protobuf.ProtoNumber

/** Also stored in Valkey as protobuf by [SmartCachedUsers]: never reuse a number, and give new fields a default. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class User(
    @ProtoNumber(1) val id: String,
    @ProtoNumber(2) val email: String,
    @ProtoNumber(3) @SerialName("display_name") val displayName: String,
    @ProtoNumber(4) val bio: String?,
    @ProtoNumber(5) @SerialName("created_at") val createdAt: String,
    @ProtoNumber(6) @SerialName("updated_at") val updatedAt: String,
)

/** What a caller who does not own the profile sees: the same fields without `email`. */
@Serializable
data class PublicUser(
    val id: String,
    @SerialName("display_name") val displayName: String,
    val bio: String?,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

fun User.toPublic(): PublicUser = PublicUser(id, displayName, bio, createdAt, updatedAt)

@Serializable
data class CreateUser(
    val email: String,
    @SerialName("display_name") val displayName: String,
    val bio: String? = null,
)

/**
 * `displayName`: null means absent (unchanged).
 * `bio`: null means absent (unchanged); [JsonNull] clears; a JSON string sets.
 * Build it with [patchFromJson], which keeps the absent/null distinction for `bio`.
 */
data class PatchUser(
    val displayName: String? = null,
    val bio: JsonElement? = null,
)

private const val DISPLAY_NAME_MAX = 80
private const val BIO_MAX = 500
private const val EMAIL_MAX = 254
private val EMAIL_SHAPE = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

/** Trims and lowercases. The unique index is on `lower(email)`, so this keeps it consistent. */
fun normalizeEmail(raw: String): String = raw.trim().lowercase()

/** Lengths count code points, the same unit Postgres `char_length` uses. */
private fun String.codePointLength(): Int = codePointCount(0, length)

fun validate(c: CreateUser): List<FieldError> = buildList {
    addAll(validateEmail(c.email))
    addAll(validateDisplayName(c.displayName))
    c.bio?.let { addAll(validateBio(it)) }
}

fun validate(p: PatchUser): List<FieldError> = buildList {
    p.displayName?.let { addAll(validateDisplayName(it)) }
    when (val bio = p.bio) {
        null, JsonNull -> Unit
        is JsonPrimitive -> if (!bio.isString) {
            add(FieldError("bio", "must be a string or null"))
        } else {
            addAll(validateBio(bio.content))
        }
        else -> add(FieldError("bio", "must be a string or null"))
    }
}

/**
 * Reads a PATCH body. Absent keys become null (unchanged). A non-string `display_name`
 * (including JSON null) becomes "", which fails the 1..80 check with a 400 instead of
 * being silently ignored.
 */
fun patchFromJson(body: JsonObject): PatchUser = PatchUser(
    displayName = when (val name = body["display_name"]) {
        null -> null
        is JsonPrimitive -> if (name.isString) name.content.trim() else ""
        else -> ""
    },
    bio = body["bio"],
)

/**
 * Control characters (`Character.isISOControl`: NUL, BEL, tab, newline, ...) are rejected in every text field.
 * Postgres refuses NUL outright, so letting one through turns a bad request into a 500. The check runs on the
 * value that is stored, after trimming, so it cannot be hidden by surrounding spaces.
 */
private const val CONTROL_MESSAGE = "must not contain control characters"

private fun String.hasControlCharacter(): Boolean = codePoints().anyMatch { Character.isISOControl(it) }

private fun validateEmail(email: String): List<FieldError> = when {
    email.hasControlCharacter() -> listOf(FieldError("email", CONTROL_MESSAGE))
    email.codePointLength() > EMAIL_MAX || !EMAIL_SHAPE.matches(email) ->
        listOf(FieldError("email", "must be a valid email address of at most $EMAIL_MAX characters"))
    else -> emptyList()
}

private fun validateDisplayName(name: String): List<FieldError> = when {
    name.hasControlCharacter() -> listOf(FieldError("display_name", CONTROL_MESSAGE))
    name.isBlank() || name.codePointLength() > DISPLAY_NAME_MAX ->
        listOf(FieldError("display_name", "must be 1 to $DISPLAY_NAME_MAX characters"))
    else -> emptyList()
}

private fun validateBio(bio: String): List<FieldError> = when {
    bio.hasControlCharacter() -> listOf(FieldError("bio", CONTROL_MESSAGE))
    bio.codePointLength() > BIO_MAX -> listOf(FieldError("bio", "must be at most $BIO_MAX characters"))
    else -> emptyList()
}
