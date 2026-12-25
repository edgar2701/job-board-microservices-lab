package jobboard.users

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.edgar2701.smartcache.SmartCaches
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Default tier: no Docker. Valkey is a dead port, so smart-cache starts in outage mode and works from memory.
// The tests that need a live Valkey are in SmartCachedUsersIT.

internal fun withDeadValkey(block: (SmartCaches) -> Unit) {
    val caches = assertNotNull(connectProfileCaches(profileValkeyConfig(DEAD_VALKEY)), "a dead Valkey must not disable the cache")
    caches.use(block)
}

@Timeout(30, unit = TimeUnit.SECONDS)
class SmartCachedUsersTest {

    @Test
    fun `with valkey dead from the start the second find is served from memory`() = withDeadValkey { caches ->
        val users = CountingUsers()
        val id = newUser(users)
        val cached = SmartCachedUsers(users, caches)
        assertEquals(users.rows[id], cached.find(id))
        assertEquals(users.rows[id], cached.find(id))
        assertEquals(1, users.finds.get(), "the second find must not reach the repository")
    }

    @Test
    fun `with valkey dead a patch is visible to the next find`() = withDeadValkey { caches ->
        val users = CountingUsers()
        val id = newUser(users)
        val cached = SmartCachedUsers(users, caches)
        assertEquals("Cache", cached.find(id)!!.displayName)
        assertEquals("Renamed", cached.patch(id, PatchUser(displayName = "Renamed"))!!.displayName)
        assertEquals("Renamed", cached.find(id)!!.displayName)
        cached.find(id)
        assertEquals(2, users.finds.get(), "one load before the patch and one after it")
    }

    @Test
    fun `a missing profile is not cached and is found once it is created`() = withDeadValkey { caches ->
        val users = CountingUsers()
        val id = UUID.randomUUID()
        val cached = SmartCachedUsers(users, caches)
        assertNull(cached.find(id))
        assertNull(cached.find(id))
        assertEquals(2, users.finds.get(), "a 404 must reach the repository every time")
        val created = cached.create(id, CreateUser("new@example.co", "New", null))
        assertEquals(created, cached.find(id))
        assertEquals(created, cached.find(id))
        assertEquals(3, users.finds.get())
    }

    @Test
    fun `patch runs the repository with the caller's span current`() = withDeadValkey { caches ->
        val users = CountingUsers()
        val id = newUser(users)
        var seen: String? = null
        val spying = object : UserRepository by users {
            override fun patch(id: UUID, p: PatchUser): User? {
                seen = Span.current().spanContext.traceId
                return users.patch(id, p)
            }
        }
        val cached = SmartCachedUsers(spying, caches)
        cached.find(id)
        val trace = "0af7651916cd43dd8448eb211c80319c"
        val context = SpanContext.create(trace, "b7ad6b7169203331", TraceFlags.getSampled(), TraceState.getDefault())
        Span.wrap(context).makeCurrent().use {
            runBlocking { onIo { cached.patch(id, PatchUser(displayName = "Traced")) } }
        }
        assertEquals(trace, seen, "the outbox row takes its trace id from the current span")
        cached.find(id)
        assertEquals(2, users.finds.get(), "the patch must have gone through the cache")
    }

    @Test
    fun `many concurrent cold finds do not starve the IO threads they wait on`() = withDeadValkey { caches ->
        val users = CountingUsers()
        val ids = List(300) { newUser(users) }
        val slow = object : UserRepository by users {
            override fun find(id: UUID): User? {
                Thread.sleep(5)
                return users.find(id)
            }
        }
        val cached = SmartCachedUsers(slow, caches)
        val started = System.nanoTime()
        repeat(2) {
            runBlocking { ids.map { id -> async { onIo { cached.find(id) } } }.awaitAll() }.forEach(::assertNotNull)
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms < 5_000, "600 finds took $ms ms")
        assertEquals(300, users.finds.get(), "the second round must come from the cache")
    }

    @Test
    fun `a repository failure reaches the caller and is not cached`() = withDeadValkey { caches ->
        val users = CountingUsers()
        val id = newUser(users)
        var failing = true
        val flaky = object : UserRepository by users {
            override fun find(id: UUID): User? = if (failing) throw java.sql.SQLException("db down") else users.find(id)
        }
        val cached = SmartCachedUsers(flaky, caches)
        assertFailsWith<java.sql.SQLException> { cached.find(id) }
        failing = false
        assertEquals(users.rows[id], cached.find(id))
        cached.find(id)
        assertEquals(1, users.finds.get())
    }

    @Test
    fun `the outage warning of the library goes to the service log, not to stderr`() {
        val logger = LoggerFactory.getLogger("io.github.edgar2701.smartcache") as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            withDeadValkey { }
        } finally {
            logger.detachAppender(lines)
        }
        assertTrue(lines.list.any { it.level == Level.WARN && "outage mode" in it.formattedMessage }, "got ${lines.list}")
    }

    @Test
    fun `without caches every call reaches the repository`() {
        val users = CountingUsers()
        val id = newUser(users)
        val cached = SmartCachedUsers(users, null)
        cached.find(id)
        cached.find(id)
        assertEquals(2, users.finds.get())
    }

    @Test
    fun `an invalid VALKEY_URL is rejected with a message that never echoes it`() {
        val invalid = listOf(
            "redis://:pa#ss@127.0.0.1:6379",
            "redis://:pa/ss@127.0.0.1:6379",
            "",
            "redis://127.0.0.1:6379/0",
            "redis://:@127.0.0.1:6379/0",
            "http://:pw@127.0.0.1:6379/0",
            // smart-cache cannot select a database: anything but 0 would silently use the wrong one.
            "redis://:pw@127.0.0.1:6379/3",
        )
        for (url in invalid) {
            val e = assertFailsWith<IllegalArgumentException>(url) { profileValkeyConfig(url) }
            assertEquals(VALKEY_URL_INVALID, e.message)
        }
        assertFalse(profileValkeyConfig("redis://:s3cret@127.0.0.1:6379/0").toString().contains("s3cret"))
    }
}
