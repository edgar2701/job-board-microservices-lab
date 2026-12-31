package jobboard.users

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import glide.api.GlideClient
import glide.api.models.GlideString.gs
import glide.api.models.commands.SetOptions
import glide.api.models.configuration.GlideClientConfiguration
import glide.api.models.configuration.NodeAddress
import glide.api.models.configuration.ServerCredentials
import io.github.edgar2701.smartcache.SmartCaches
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the tests do in Valkey behind the back of the cache. One connection per call of [rawValkey]. */
private class RawValkey(private val client: GlideClient) {
    fun exists(key: String): Boolean = client.exists(arrayOf(key)).get() == 1L
    fun ttl(key: String): Long = client.ttl(key).get()
    fun get(key: String): ByteArray? = client.get(gs(key)).get()?.bytes
    fun set(key: String, value: ByteArray) {
        client.set(gs(key), gs(value), SetOptions.builder().expiry(SetOptions.Expiry.Seconds(50)).build()).get()
    }
    fun denyDelete() { client.customCommand(arrayOf("ACL", "SETUSER", "default", "-del")).get() }
}

private fun <T> rawValkey(host: String, port: Int, password: String, block: (RawValkey) -> T): T {
    val config = GlideClientConfiguration.builder()
        .address(NodeAddress.builder().host(host).port(port).build())
        .credentials(ServerCredentials.builder().password(password).build())
        .requestTimeout(1_000)
        .build()
    return GlideClient.createClient(config).get().use { block(RawValkey(it)) }
}

/** A Valkey of its own on a fixed loopback port, so it keeps its address when it is stopped and started again. */
private class OwnValkey : AutoCloseable {
    // Below the ephemeral ranges of macOS and Linux, where another connection could take it before Docker does.
    private val port = generateSequence { (20_000..29_999).random() }.first { candidate ->
        runCatching { ServerSocket(candidate, 1, InetAddress.getLoopbackAddress()).close() }.isSuccess
    }
    private val password = "pw-" + UUID.randomUUID()
    private val container = GenericContainer(DockerImageName.parse("valkey/valkey:8.0-alpine"))
        .withCommand("valkey-server", "--requirepass", password, "--save", "", "--appendonly", "no")
        .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1))
        .also {
            it.portBindings = listOf("127.0.0.1:$port:6379")
            it.start()
        }

    val url = "redis://:$password@127.0.0.1:$port/0"

    fun stop() { container.dockerClient.stopContainerCmd(container.containerId).withTimeout(1).exec() }
    fun start() { container.dockerClient.startContainerCmd(container.containerId).exec() }

    /** Hung: the port still accepts connections, but nothing answers. */
    fun pause() { container.dockerClient.pauseContainerCmd(container.containerId).exec() }
    fun unpause() { container.dockerClient.unpauseContainerCmd(container.containerId).exec() }

    fun <T> raw(block: (RawValkey) -> T): T = rawValkey("127.0.0.1", port, password, block)

    override fun close() = container.stop()
}

private fun connect(url: String): SmartCaches = assertNotNull(connectProfileCaches(profileValkeyConfig(url)))

/** Polls until [check] is true and returns the elapsed milliseconds; fails after [limitMs]. */
private fun eventually(what: String, limitMs: Long, check: () -> Boolean): Long {
    val started = System.nanoTime()
    while (true) {
        val ms = (System.nanoTime() - started) / 1_000_000
        if (check()) return ms
        assertTrue(ms < limitMs, "$what did not happen within $limitMs ms")
        Thread.sleep(50)
    }
}

private fun <T> timed(limitMs: Long, block: () -> T): T {
    val started = System.nanoTime()
    return block().also {
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms < limitMs, "took $ms ms, limit $limitMs ms")
    }
}

@Tag("integration")
@Timeout(120, unit = TimeUnit.SECONDS)
class SmartCachedUsersIT {

    @Test
    fun `the second find does not reach the repository and a patch is visible at once`() = connect(Containers.valkey.url).use { caches ->
        val users = CountingUsers()
        val id = newUser(users)
        val cached = SmartCachedUsers(users, caches)
        assertEquals(users.rows[id], cached.find(id))
        assertEquals(users.rows[id], cached.find(id))
        assertEquals(1, users.finds.get())
        cached.patch(id, PatchUser(displayName = "Renamed"))
        assertEquals("Renamed", cached.find(id)!!.displayName)
        assertEquals(2, users.finds.get())
    }

    @Test
    fun `a second instance reads from valkey, null bio included, and the key has prefix and TTL`() {
        val users = CountingUsers()
        val withoutBio = newUser(users)
        val withBio = UUID.randomUUID().also { users.create(it, CreateUser("ñ@example.co", "Zoë 🚀", "")) }
        connect(Containers.valkey.url).use { a -> connect(Containers.valkey.url).use { b ->
            val first = SmartCachedUsers(users, a)
            val second = SmartCachedUsers(users, b)
            for (id in listOf(withoutBio, withBio)) {
                first.find(id)
                val before = users.finds.get()
                // The value may reach Valkey just after the first find returned.
                eventually("the key in valkey", 2_000) { rawShared { it.exists("users:profiles:$id") } }
                assertEquals(users.rows[id], second.find(id))
                assertEquals(before, users.finds.get(), "the second instance must read valkey")
                assertTrue(rawShared { it.ttl("users:profiles:$id") } in 1..50)
            }
            assertNull(second.find(withoutBio)!!.bio)
        } }
    }

    @Test
    fun `an unreadable value in valkey is a miss that is replaced`(): Unit = connect(Containers.valkey.url).use { caches ->
        val users = CountingUsers()
        val id = newUser(users)
        val key = "users:profiles:$id"
        val garbage = "{not protobuf".toByteArray()
        rawShared { it.set(key, garbage) }
        assertEquals(users.rows[id], SmartCachedUsers(users, caches).find(id))
        assertEquals(1, users.finds.get(), "the repository must answer")
        eventually("the good value in valkey", 2_000) { !garbage.contentEquals(rawShared { it.get(key) } ?: garbage) }
        Unit // JUnit ignores a test that returns a value
    }

    @Test
    fun `what one instance patches the other sees before its local TTL`() {
        val users = CountingUsers()
        val id = newUser(users)
        connect(Containers.valkey.url).use { a -> connect(Containers.valkey.url).use { b ->
            val one = SmartCachedUsers(users, a)
            val two = SmartCachedUsers(users, b)
            assertEquals("Cache", one.find(id)!!.displayName)
            assertEquals("Cache", two.find(id)!!.displayName)
            two.find(id)
            assertEquals(1, users.finds.get())
            one.patch(id, PatchUser(displayName = "From one"))
            val ms = eventually("the notice", 3_000) { two.find(id)!!.displayName == "From one" }
            println("MEASURE other instance saw the patch after $ms ms")
        } }
    }

    @Test
    fun `valkey stopped and started again never breaks reads or patches, and the cache recovers`() = OwnValkey().use { valkey ->
        val users = CountingUsers()
        val id = newUser(users)
        val other = newUser(users)
        connect(valkey.url).use { caches ->
            val cached = SmartCachedUsers(users, caches)
            cached.find(id)
            eventually("the key in valkey", 2_000) { valkey.raw { it.exists("users:profiles:$id") } }

            valkey.stop()
            val started = System.nanoTime()
            assertEquals(users.rows[other], timed(1_000) { cached.find(other) })
            assertEquals("Down", timed(1_000) { cached.patch(id, PatchUser(displayName = "Down")) }!!.displayName)
            assertEquals("Down", timed(1_000) { cached.find(id) }!!.displayName)
            println("MEASURE find, patch and find during the outage took ${(System.nanoTime() - started) / 1_000_000} ms")

            valkey.start()
            // Every read while it recovers must be right; it is back when a new key reaches Valkey again.
            val ms = eventually("the recovery", 30_000) {
                assertEquals("Down", timed(1_000) { cached.find(id) }!!.displayName)
                val probe = newUser(users)
                cached.find(probe)
                Thread.sleep(50)
                runCatching { valkey.raw { it.exists("users:profiles:$probe") } }.getOrDefault(false)
            }
            println("MEASURE recovered $ms ms after the start order")
            cached.patch(id, PatchUser(displayName = "Up"))
            assertEquals("Up", cached.find(id)!!.displayName)
        }
    }

    @Test
    fun `a value left in valkey by an outage is deleted when the instance recovers`() = OwnValkey().use { valkey ->
        val users = CountingUsers()
        val id = newUser(users)
        connect(valkey.url).use { caches ->
            val cached = SmartCachedUsers(users, caches)
            cached.find(id)
            val key = "users:profiles:$id"
            eventually("the key in valkey", 2_000) { valkey.raw { it.exists(key) } }
            val old = valkey.raw { it.get(key) }
            valkey.stop()
            cached.patch(id, PatchUser(displayName = "Down"))
            valkey.start()
            // This server has no persistence, so put the old value back by hand, as a partition would have kept it.
            eventually("valkey up", 10_000) { runCatching { valkey.raw { it.set(key, assertNotNull(old)) } }.isSuccess }
            val ms = eventually("the pending delete", 30_000) { valkey.raw { it.get(key) }?.contentEquals(old) != true }
            println("MEASURE pending key deleted $ms ms after valkey was back")
            assertEquals("Down", cached.find(id)!!.displayName)
        }
    }

    @Test
    fun `a committed patch is returned even when valkey refuses the delete`(): Unit = OwnValkey().use { valkey ->
        val users = CountingUsers()
        val id = newUser(users)
        connect(valkey.url).use { caches ->
            val cached = SmartCachedUsers(users, caches)
            cached.find(id)
            valkey.raw { it.denyDelete() }
            val logger = LoggerFactory.getLogger("jobboard.users.cache") as Logger
            val lines = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(lines)
            // logback-test.xml silences this logger's warnings.
            val level = logger.level
            logger.level = Level.WARN
            try {
                assertEquals("Renamed", cached.patch(id, PatchUser(displayName = "Renamed"))!!.displayName)
                assertEquals("Renamed", users.rows[id]!!.displayName)
                // The listener runs on a thread of smart-cache. toTypedArray: that thread may still be appending.
                eventually("the warning of the listener", 5_000) {
                    lines.list.toTypedArray().any { "valkey refused changes of cache profiles" in (it as ILoggingEvent).formattedMessage }
                }
            } finally {
                logger.level = level
                logger.detachAppender(lines)
            }
            Unit // JUnit ignores a test that returns a value
        }
    }

    @Test
    fun `a failed patch keeps its own error when valkey also refuses the delete`(): Unit = OwnValkey().use { valkey ->
        val users = CountingUsers()
        val id = newUser(users)
        val failing = object : UserRepository by users {
            override fun patch(id: UUID, p: PatchUser): User? = throw java.sql.SQLException("db down")
        }
        connect(valkey.url).use { caches ->
            val cached = SmartCachedUsers(failing, caches)
            cached.find(id)
            valkey.raw { it.denyDelete() }
            assertFailsWith<java.sql.SQLException> { cached.patch(id, PatchUser(displayName = "Lost")) }
            Unit // JUnit ignores a test that returns a value
        }
    }

    @Test
    fun `starting with valkey stopped works and the cache recovers alone`() = OwnValkey().use { valkey ->
        startsWithoutValkey(valkey, OwnValkey::stop, OwnValkey::start)
    }

    @Test
    fun `starting with valkey hung works and the cache recovers alone`() = OwnValkey().use { valkey ->
        startsWithoutValkey(valkey, OwnValkey::pause, OwnValkey::unpause)
    }

    private fun startsWithoutValkey(valkey: OwnValkey, down: OwnValkey.() -> Unit, up: OwnValkey.() -> Unit) {
        val users = CountingUsers()
        val id = newUser(users)
        valkey.down()
        val started = System.nanoTime()
        val caches = timed(5_000) { connect(valkey.url) }
        println("MEASURE connecting without an answer took ${(System.nanoTime() - started) / 1_000_000} ms")
        caches.use {
            val cached = SmartCachedUsers(users, it)
            assertEquals("Cache", timed(1_000) { cached.find(id) }!!.displayName)
            assertEquals("Down", timed(1_000) { cached.patch(id, PatchUser(displayName = "Down")) }!!.displayName)
            assertEquals("Down", timed(1_000) { cached.find(id) }!!.displayName)
            valkey.up()
            val ms = eventually("the recovery", 30_000) {
                assertEquals("Down", timed(1_000) { cached.find(id) }!!.displayName)
                val probe = newUser(users)
                cached.find(probe)
                Thread.sleep(50)
                runCatching { valkey.raw { raw -> raw.exists("users:profiles:$probe") } }.getOrDefault(false)
            }
            println("MEASURE recovered $ms ms after the start without valkey")
        }
    }

    @Test
    fun `a wrong password starts without a cache instead of failing`() {
        val url = "redis://:wrong@${Containers.valkey.host}:${Containers.valkey.port}/0"
        assertNull(connectProfileCaches(profileValkeyConfig(url)))
    }

    private fun <T> rawShared(block: (RawValkey) -> T): T = Containers.valkey.let { rawValkey(it.host, it.port, it.password, block) }
}
