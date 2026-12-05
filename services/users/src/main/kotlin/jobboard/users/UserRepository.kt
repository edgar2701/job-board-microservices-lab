package jobboard.users

import io.opentelemetry.api.trace.Span
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

interface UserRepository {
    fun create(id: UUID, c: CreateUser): User
    fun find(id: UUID): User?
    fun patch(id: UUID, p: PatchUser): User?
}

/** Email or id already taken (Postgres unique violation, SQLSTATE 23505). */
class DuplicateUser : RuntimeException("profile already exists or email is taken")

private const val COLUMNS = "id, email, display_name, bio, created_at, updated_at"
private const val UNIQUE_VIOLATION = "23505"

/**
 * Profile writes. Every create and patch that changes a profile also inserts its outbox row in the
 * same transaction, so the event exists if and only if the change does.
 */
class JdbcUserRepository(private val ds: DataSource, private val clock: Clock = Clock.systemUTC()) : UserRepository {

    /** One transaction: user insert, then outbox insert. A duplicate maps to [DuplicateUser] after the rollback. */
    override fun create(id: UUID, c: CreateUser): User = try {
        ds.inTransaction { conn ->
            val user = conn.prepareStatement("INSERT INTO users (id, email, display_name, bio) VALUES (?, ?, ?, ?) RETURNING $COLUMNS").use { st ->
                st.setObject(1, id)
                st.setString(2, c.email)
                st.setString(3, c.displayName)
                st.setString(4, c.bio)
                st.executeQuery().use { rs ->
                    rs.next()
                    rs.toUser()
                }
            }
            insertOutbox(conn, "user.created", user)
            user
        }
    } catch (e: SQLException) {
        if (e.sqlState == UNIQUE_VIOLATION) throw DuplicateUser()
        throw e
    }

    override fun find(id: UUID): User? =
        ds.connection.use { conn ->
            conn.prepareStatement("SELECT $COLUMNS FROM users WHERE id = ?").use { st ->
                st.setObject(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.toUser() else null }
            }
        }

    /**
     * Locks the row (`FOR UPDATE`), applies the change, and bumps `updated_at` only when a value changes.
     * Returns null when the id does not exist. A no-op changes nothing and writes no outbox row.
     * The outbox row is inserted after the UPDATE, so same-user writers are serialized by the row lock.
     */
    override fun patch(id: UUID, p: PatchUser): User? = try {
        ds.inTransaction { conn ->
            val current = conn.prepareStatement("SELECT $COLUMNS FROM users WHERE id = ? FOR UPDATE").use { st ->
                st.setObject(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.toUser() else null }
            }
            if (current == null) {
                null
            } else {
                val newName = p.displayName ?: current.displayName
                val newBio = newBio(p, current.bio)
                if (newName == current.displayName && newBio == current.bio) {
                    current
                } else {
                    val updated = conn.prepareStatement(
                        "UPDATE users SET display_name = ?, bio = ?, updated_at = clock_timestamp() WHERE id = ? RETURNING $COLUMNS",
                    ).use { st ->
                        st.setString(1, newName)
                        st.setString(2, newBio)
                        st.setObject(3, id)
                        st.executeQuery().use { rs ->
                            rs.next()
                            rs.toUser()
                        }
                    }
                    insertOutbox(conn, "user.updated", updated)
                    updated
                }
            }
        }
    } catch (e: SQLException) {
        if (e.sqlState == UNIQUE_VIOLATION) throw DuplicateUser()
        throw e
    }

    /**
     * Writes the envelope for [user] into `outbox`. The row id is generated here and is also the envelope id.
     * The trace fields come from the current OpenTelemetry span; both are null when no valid span is active.
     */
    private fun insertOutbox(conn: Connection, type: String, user: User) {
        val outboxId = UUID.randomUUID()
        val span = Span.current().spanContext
        val traceId = if (span.isValid) span.traceId else null
        val traceparent = if (span.isValid) "00-${span.traceId}-${span.spanId}-${span.traceFlags.asHex()}" else null
        val envelope = userEvent(outboxId, type, user, clock.instant(), traceId)
        conn.prepareStatement(
            "INSERT INTO outbox (id, aggregate_id, type, payload, traceparent) VALUES (?, ?, ?, ?::jsonb, ?)",
        ).use { st ->
            st.setObject(1, outboxId)
            st.setObject(2, UUID.fromString(user.id))
            st.setString(3, type)
            st.setString(4, EventJson.encodeToString(Envelope.serializer(), envelope))
            st.setString(5, traceparent)
            st.executeUpdate()
        }
    }

    private fun newBio(p: PatchUser, currentBio: String?): String? = when (val bio = p.bio) {
        null -> currentBio
        JsonNull -> null
        is JsonPrimitive -> if (bio.isString) bio.content else throw IllegalArgumentException("bio must be a string or null")
        else -> throw IllegalArgumentException("bio must be a string or null")
    }

    private fun ResultSet.toUser(): User = User(
        id = getString("id"),
        email = getString("email"),
        displayName = getString("display_name"),
        bio = getString("bio"),
        createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant().toString(),
        updatedAt = getObject("updated_at", OffsetDateTime::class.java).toInstant().toString(),
    )
}
