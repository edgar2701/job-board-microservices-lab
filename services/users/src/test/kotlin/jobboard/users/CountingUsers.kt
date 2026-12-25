package jobboard.users

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal val NOW: Instant = Instant.parse("2026-11-25T10:00:00Z")

/** A port nothing listens on: smart-cache starts in outage mode. */
internal const val DEAD_VALKEY = "redis://:nobody@127.0.0.1:1/0"

/** In-memory repository that counts the reads that reach it. */
internal class CountingUsers : UserRepository {
    val rows = ConcurrentHashMap<UUID, User>()
    val finds = AtomicInteger()

    override fun create(id: UUID, c: CreateUser): User =
        User(id.toString(), c.email, c.displayName, c.bio, NOW.toString(), NOW.toString()).also { rows[id] = it }

    override fun find(id: UUID): User? {
        finds.incrementAndGet()
        return rows[id]
    }

    override fun patch(id: UUID, p: PatchUser): User? = rows.computeIfPresent(id) { _, current ->
        current.copy(displayName = p.displayName ?: current.displayName, updatedAt = NOW.plusSeconds(1).toString())
    }
}

internal fun newUser(users: CountingUsers, id: UUID = UUID.randomUUID()): UUID {
    users.create(id, CreateUser("c${id.toString().take(6)}@example.co", "Cache", null))
    return id
}
