package jobboard.users

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.Jedis
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests that read or write the raw Valkey keys and bytes, or that need a live connection to show a pooled
 * connection working again. They need the shared test Valkey from Testcontainers, so they run in the integration
 * tier (`just users-test-integration`). The fail-open, cooldown and timeout tests are in CacheTest and need no server.
 */
@Tag("integration")
class ValkeyCacheIT {

    private fun newCache(clock: () -> Long = System::nanoTime) = ValkeyProfileCache(Containers.valkey.url, clock = clock)

    private fun rawClient(): Jedis = Containers.valkey.let {
        Jedis(HostAndPort(it.host, it.port), DefaultJedisClientConfig.builder().password(it.password).build())
    }

    private fun asJson(u: User): JsonObject = Json.encodeToJsonElement(User.serializer(), u).jsonObject

    /**
     * Stores what [stored] returns under the profile key of the user and checks that the cache treats it as a miss:
     * the key is deleted, the cooldown is not armed (the clock is fixed, so an armed cooldown would hold for the test),
     * the repository answers, and the cache stays usable for another id.
     */
    private fun assertUnreadableIsMiss(stored: (self: User, other: User) -> String) {
        val users = CountingUsers()
        val id = newUser(users)
        val otherId = newUser(users)
        val self = users.rows[id]!!
        val other = users.rows[otherId]!!
        var now = 0L
        newCache(clock = { now }).use { cache ->
            val key = "users:profile:$id"
            rawClient().use { it.set(key, stored(self, other)) }

            assertNull(cache.get(id), "an unreadable value is a miss")
            rawClient().use { assertFalse(it.exists(key), "the unreadable key must be deleted") }
            cache.put(other)
            assertEquals(other, cache.get(otherId), "the cache must stay usable for other ids right after")

            rawClient().use { it.set(key, stored(self, other)) }
            val cached = CachedUsers(users, cache)
            val before = users.finds.get()
            assertEquals(self, cached.find(id))
            assertEquals(before + 1, users.finds.get(), "an unreadable value must be answered by the repository")
            val beforeOther = users.finds.get()
            assertEquals(other, cached.find(otherId))
            assertEquals(beforeOther, users.finds.get(), "the other id must still be served from the cache")
        }
    }

    @Test
    fun `the profile key has the users prefix and a TTL between 1 and 60 seconds`() {
        val users = CountingUsers()
        val id = newUser(users)
        newCache().use { cache ->
            CachedUsers(users, cache).find(id)
        }
        rawClient().use { jedis ->
            val key = "users:profile:$id"
            assertTrue(jedis.exists(key), "key $key must exist after a read-through")
            val ttl = jedis.ttl(key)
            assertTrue(ttl in 1..60, "TTL must be between 1 and 60 seconds, was $ttl")
        }
    }

    @Test
    fun `a corrupt cached value is a miss, the key is deleted and the cooldown is not armed`() {
        assertUnreadableIsMiss { _, _ -> "{not json" }
    }

    @Test
    fun `a cached value missing a required field is a miss`() {
        assertUnreadableIsMiss { self, _ -> JsonObject(asJson(self) - "display_name").toString() }
    }

    @Test
    fun `a cached value that belongs to another id is a miss`() {
        assertUnreadableIsMiss { _, other -> Json.encodeToString(User.serializer(), other) }
    }

    @Test
    fun `an unknown field in a cached value is ignored and the value is a hit`() {
        val users = CountingUsers()
        val id = newUser(users)
        val self = users.rows[id]!!
        newCache().use { cache ->
            rawClient().use { it.set("users:profile:$id", JsonObject(asJson(self) + ("future_field" to JsonPrimitive("x"))).toString()) }
            assertEquals(self, CachedUsers(users, cache).find(id))
            assertEquals(0, users.finds.get(), "a readable value with an extra field must be served from valkey")
        }
    }

    @Test
    fun `pool exhaustion is a miss that does not arm the cooldown`() {
        val users = CountingUsers()
        val id = newUser(users)
        val user = users.rows[id]!!
        var now = 0L
        newCache(clock = { now }).use { cache ->
            cache.put(user)
            val held = listOf(cache.pool.resource, cache.pool.resource)
            try {
                val started = System.nanoTime()
                assertNull(cache.get(id), "with both pooled connections taken the read is a miss")
                val ms = (System.nanoTime() - started) / 1_000_000
                assertTrue(ms < 100, "pool exhaustion must not wait, took $ms ms")

                val cached = CachedUsers(users, cache)
                assertEquals(user, cached.find(id), "the repository answers while the pool is exhausted")
                assertEquals(1, users.finds.get())
            } finally {
                held.forEach { it.close() }
            }
            // The fixed clock would keep an armed cooldown in force: a hit here proves it was not armed.
            assertEquals(user, cache.get(id), "once the connections are back the cache hits again")
        }
    }
}
