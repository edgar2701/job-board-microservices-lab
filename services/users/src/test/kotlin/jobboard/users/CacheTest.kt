package jobboard.users

import org.junit.jupiter.api.Timeout
import java.net.ServerSocket
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.concurrent.thread

// Default tier: no Docker. The cache is InMemoryProfileCache (or a dead or silent local socket). The tests that
// read raw Valkey keys and bytes are in ValkeyCacheIT, the integration tier.

internal val NOW: Instant = Instant.parse("2026-11-25T10:00:00Z")

/** A port nothing listens on: connecting fails at once, which arms the cooldown. */
internal const val DEAD_VALKEY = "redis://:nobody@127.0.0.1:1/0"

/** In-memory repository that counts reads and records the order of patch calls. */
internal class CountingUsers(private val log: MutableList<String> = CopyOnWriteArrayList()) : UserRepository {
    val rows = ConcurrentHashMap<UUID, User>()
    val finds = AtomicInteger()

    override fun create(id: UUID, c: CreateUser): User =
        User(id.toString(), c.email, c.displayName, c.bio, NOW.toString(), NOW.toString()).also { rows[id] = it }

    override fun find(id: UUID): User? {
        finds.incrementAndGet()
        return rows[id]
    }

    override fun patch(id: UUID, p: PatchUser): User? {
        log += "patch:start"
        val current = rows[id]
        if (current == null) {
            log += "patch:return"
            return null
        }
        val updated = current.copy(
            displayName = p.displayName ?: current.displayName,
            updatedAt = NOW.plusSeconds(1).toString(),
        )
        rows[id] = updated
        log += "patch:return"
        return updated
    }
}

/** Records evictions into the shared log so the order against the repository can be asserted. */
private class RecordingCache(private val log: MutableList<String>) : ProfileCache {
    override fun get(id: UUID): User? = null
    override fun put(u: User) { log += "put" }
    override fun evict(id: UUID) { log += "evict" }
}

/** A cache whose every call fails, like a Valkey that is down. */
private object BrokenCache : ProfileCache {
    override fun get(id: UUID): User? = error("valkey is down")
    override fun put(u: User) = error("valkey is down")
    override fun evict(id: UUID) = error("valkey is down")
}

internal fun newUser(users: CountingUsers, id: UUID = UUID.randomUUID()): UUID {
    users.create(id, CreateUser("c${id.toString().take(6)}@example.co", "Cache", null))
    return id
}

class CacheTest {

    @Test
    fun `second find is served from the cache and does not hit the repository`() {
        val users = CountingUsers()
        val id = newUser(users)
        val cached = CachedUsers(users, InMemoryProfileCache())
        val first = cached.find(id)
        val second = cached.find(id)
        assertNotNull(first)
        assertEquals(first, second)
        assertEquals(1, users.finds.get(), "the second find must not reach the repository")
    }

    @Test
    fun `patch evicts so the next find returns the new value`() {
        val users = CountingUsers()
        val id = newUser(users)
        val cached = CachedUsers(users, InMemoryProfileCache())
        assertEquals("Cache", cached.find(id)!!.displayName)
        cached.patch(id, PatchUser(displayName = "Renamed"))
        assertEquals("Renamed", cached.find(id)!!.displayName)
    }

    @Test
    fun `a cache that throws on every call still returns the repository value`() {
        val users = CountingUsers()
        val id = newUser(users)
        val cached = CachedUsers(users, BrokenCache)
        assertEquals(users.rows[id], cached.find(id))
        assertEquals("Renamed", cached.patch(id, PatchUser(displayName = "Renamed"))!!.displayName)
        assertEquals("Renamed", cached.find(id)!!.displayName)
    }

    @Test
    fun `a cache that starts failing after a hit is bypassed without an error`() {
        val users = CountingUsers()
        val id = newUser(users)
        val cache = InMemoryProfileCache()
        val cached = CachedUsers(users, cache)
        assertNotNull(cached.find(id))
        cache.failing = true
        assertEquals("Renamed", cached.patch(id, PatchUser(displayName = "Renamed"))!!.displayName)
        assertEquals("Renamed", cached.find(id)!!.displayName)
    }

    @Test
    fun `a cached entry expires after its TTL on the clock`() {
        var now = 0L
        val cache = InMemoryProfileCache(ttlSeconds = 60, clock = { now })
        val users = CountingUsers()
        val id = newUser(users)
        cache.put(users.rows[id]!!)
        now += 59_000_000_000L
        assertNotNull(cache.get(id), "still inside the 60 s TTL")
        now += 1_000_000_000L
        assertNull(cache.get(id), "at 60 s the entry is gone")
    }

    @Test
    @Timeout(10, unit = TimeUnit.SECONDS)
    fun `a valkey that accepts and never answers costs one timeout, then the cooldown returns at once`() {
        val accepted = CopyOnWriteArrayList<java.net.Socket>()
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    try { accepted += server.accept() } catch (_: Exception) { return@thread }
                }
            }
            var now = 0L
            val stuck = "redis://:whatever@127.0.0.1:${server.localPort}/0"
            val users = CountingUsers()
            val id = newUser(users)
            try {
                ValkeyProfileCache(stuck, clock = { now }).use { cache ->
                    val cached = CachedUsers(users, cache)

                    val started = System.nanoTime()
                    assertNotNull(cached.find(id), "a timed out cache must fall back to the repository")
                    val firstMs = (System.nanoTime() - started) / 1_000_000
                    assertTrue(firstMs < 1000, "first find took $firstMs ms, must be under 1 s")
                    assertEquals(1, accepted.size, "the first call must have reached the socket once")

                    val secondStarted = System.nanoTime()
                    assertNotNull(cached.find(id))
                    val secondMs = (System.nanoTime() - secondStarted) / 1_000_000
                    assertTrue(secondMs < 100, "a call inside the cooldown took $secondMs ms")
                    assertEquals(1, accepted.size, "inside the cooldown no new connection may be attempted")

                    now += 5_000_000_001L
                    cached.find(id)
                    assertEquals(2, accepted.size, "after the 5 s cooldown Valkey is tried again")
                }
            } finally {
                accepted.forEach { it.close() }
            }
        }
    }

    @Test
    fun `evict runs only after the repository patch has returned`() {
        val log = CopyOnWriteArrayList<String>()
        val users = CountingUsers(log)
        val id = newUser(users)
        val cached = CachedUsers(users, RecordingCache(log))
        cached.patch(id, PatchUser(displayName = "After"))
        assertEquals(listOf("patch:start", "patch:return", "evict"), log.toList())
    }

    @Test
    fun `a negative lookup is not cached`() {
        val users = CountingUsers()
        val missing = UUID.randomUUID()
        val cache = InMemoryProfileCache()
        val cached = CachedUsers(users, cache)
        assertNull(cached.find(missing))
        assertNull(cached.find(missing))
        assertEquals(2, users.finds.get(), "a 404 must reach the repository every time")
        assertFalse(cache.contains(missing), "a missing profile must not be stored")
    }

    @Test
    fun `an invalid VALKEY_URL is rejected at construction, with a message that never echoes it`() {
        val invalid = listOf(
            "redis://:pa#ss@127.0.0.1:6379",
            "redis://:pa/ss@127.0.0.1:6379",
            "",
            "redis://127.0.0.1:6379/0",
            "redis://:@127.0.0.1:6379/0",
            "http://:pw@127.0.0.1:6379/0",
        )
        for (url in invalid) {
            val e = assertFailsWith<IllegalArgumentException> { ValkeyProfileCache(url) }
            assertEquals(VALKEY_URL_INVALID, e.message)
            assertFalse(e.message.orEmpty().contains("pa#ss"), "the message must not echo the password")
            assertFalse(e.message.orEmpty().contains("pa/ss"), "the message must not echo the password")
        }
    }

    @Test
    fun `a valid VALKEY_URL constructs a cache without connecting`() {
        // The pool connects lazily, so a URL whose port is closed still constructs.
        ValkeyProfileCache("redis://:pw-valid@127.0.0.1:1/0").close()
    }

    @Test
    fun `a patch during the cooldown returns normally and the profile is read from the repository`() {
        val users = CountingUsers()
        val id = newUser(users)
        var now = 0L
        ValkeyProfileCache(DEAD_VALKEY, clock = { now }).use { cache ->
            val cached = CachedUsers(users, cache)
            assertNotNull(cached.find(id), "the first call fails at connect and arms the cooldown")

            val patched = cached.patch(id, PatchUser(displayName = "During cooldown"))
            assertEquals("During cooldown", patched!!.displayName)
            assertEquals("During cooldown", cached.find(id)!!.displayName)
        }
    }

    @Test
    fun `CachedUsers over NoCache behaves exactly like the repository`() {
        val users = CountingUsers()
        val id = newUser(users)
        val cached = CachedUsers(users, NoCache)
        assertEquals(users.rows[id], cached.find(id))
        assertEquals(users.rows[id], cached.find(id))
        assertEquals(2, users.finds.get(), "without a cache every read reaches the repository")
        assertEquals("Renamed", cached.patch(id, PatchUser(displayName = "Renamed"))!!.displayName)
        assertEquals("Renamed", cached.find(id)!!.displayName)
        assertNull(cached.find(UUID.randomUUID()))
    }
}
