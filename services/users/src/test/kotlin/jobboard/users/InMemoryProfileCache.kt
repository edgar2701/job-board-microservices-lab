package jobboard.users

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [ProfileCache] for the default tier. Entries expire after [ttlSeconds] on [clock] (nanoseconds, like
 * the production cache). Setting [failing] makes every call throw, the way a Valkey that is down does.
 */
class InMemoryProfileCache(
    private val ttlSeconds: Long = 60,
    private val clock: () -> Long = System::nanoTime,
) : ProfileCache {

    private class Entry(val user: User, val expiresAt: Long)

    private val entries = ConcurrentHashMap<UUID, Entry>()

    @Volatile
    var failing: Boolean = false

    /** Whether a live (unexpired) entry exists for [id]. */
    fun contains(id: UUID): Boolean = get(id) != null

    override fun get(id: UUID): User? {
        check()
        val entry = entries[id] ?: return null
        if (clock() - entry.expiresAt >= 0) {
            entries.remove(id, entry)
            return null
        }
        return entry.user
    }

    override fun put(u: User) {
        check()
        entries[UUID.fromString(u.id)] = Entry(u, clock() + ttlSeconds * 1_000_000_000L)
    }

    override fun evict(id: UUID) {
        check()
        entries.remove(id)
    }

    private fun check() {
        if (failing) error("valkey is down")
    }
}
