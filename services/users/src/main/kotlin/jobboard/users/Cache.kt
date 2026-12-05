package jobboard.users

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.apache.commons.pool2.impl.GenericObjectPoolConfig
import org.slf4j.LoggerFactory
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.Jedis
import redis.clients.jedis.JedisPool
import redis.clients.jedis.exceptions.JedisException
import redis.clients.jedis.params.SetParams
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.NoSuchElementException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Read-through cache for profiles. Every method is best effort: a miss or a failure always means "ask Postgres". */
interface ProfileCache {
    fun get(id: UUID): User?
    fun put(u: User)
    fun evict(id: UUID)
}

/** The cache used when `VALKEY_URL` is not set. */
object NoCache : ProfileCache {
    override fun get(id: UUID): User? = null
    override fun put(u: User) = Unit
    override fun evict(id: UUID) = Unit
}

private val log = LoggerFactory.getLogger("jobboard.users.cache")
private val cacheJson = Json { ignoreUnknownKeys = true }
private const val COOLDOWN_NANOS = 5_000_000_000L
private const val TIMEOUT_MS = 200

internal const val VALKEY_URL_INVALID = "VALKEY_URL is invalid: expected redis://:password@host:port/db"

/**
 * Cache-aside over Valkey (protocol compatible with Redis). Calls time out after 200 ms and the pool never
 * blocks. After one connection or IO failure every call returns at once for 5 s, so a dead Valkey costs at most
 * one slow call per cooldown. Pool exhaustion and unreadable values are misses that do not arm the cooldown.
 * A PATCH during the cooldown skips the eviction, so the profile may stay stale up to the TTL; the cache stores
 * plaintext `email` for 60 s (accepted).
 * Failures are logged by exception class only: messages and URLs can carry the password.
 *
 * [clock] is injectable so the cooldown can be tested without sleeping.
 */
class ValkeyProfileCache(
    url: String,
    private val ttlSeconds: Long = 60,
    private val clock: () -> Long = System::nanoTime,
) : ProfileCache, AutoCloseable {

    /** Cooldown end in [clock] nanoseconds. Starts at "now", so the first call is never held back. */
    private val cooldownUntil = AtomicLong(clock())
    internal val pool: JedisPool = newPool(url)

    override fun get(id: UUID): User? {
        if (coolingDown()) return null
        val raw = guarded("get", null) {
            pool.resource.use { jedis -> jedis.get(key(id)) }
        } ?: return null
        val user = decodeOrNull(raw)
        if (user == null || user.id != id.toString()) {
            // Unreadable for this id: a miss. Drop the key so the next reader does not decode it again.
            log.warn("valkey profile value unreadable, key dropped")
            guarded("drop", Unit) { pool.resource.use { jedis -> jedis.del(key(id)) }; Unit }
            return null
        }
        return user
    }

    /** SET with EX, so every key carries the TTL and a value can never outlive [ttlSeconds]. */
    override fun put(u: User) {
        if (coolingDown()) return
        guarded("put", Unit) {
            pool.resource.use { jedis ->
                jedis.set(key(UUID.fromString(u.id)), cacheJson.encodeToString(User.serializer(), u), SetParams.setParams().ex(ttlSeconds))
            }
            Unit
        }
    }

    override fun evict(id: UUID) {
        if (coolingDown()) return
        guarded("evict", Unit) {
            pool.resource.use { jedis -> jedis.del(key(id)) }
            Unit
        }
    }

    override fun close() {
        pool.close()
    }

    /** Overflow-safe: the difference of two nanoTime values is valid even when the clock wraps. */
    private fun coolingDown(): Boolean = clock() - cooldownUntil.get() < 0

    private fun <T> guarded(op: String, fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (e: Exception) {
            if (e.isPoolExhausted()) {
                // Concurrency, not a dead Valkey: a miss, and the next call may use a free connection.
                log.debug("valkey pool exhausted during {}, treated as a miss", op)
                return fallback
            }
            cooldownUntil.set(clock() + COOLDOWN_NANOS)
            log.warn("valkey {} failed ({}); profile cache paused for 5 s", op, e.javaClass.simpleName)
            fallback
        }
    }

    /** Jedis 8 reports an exhausted pool (blockWhenExhausted=false) as a JedisException caused by NoSuchElementException. */
    private fun Exception.isPoolExhausted(): Boolean = this is JedisException && cause is NoSuchElementException

    private fun decodeOrNull(raw: String): User? = try {
        cacheJson.decodeFromString(User.serializer(), raw)
    } catch (e: SerializationException) {
        null
    }

    // JedisPool is deprecated in Jedis 8 in favour of UnifiedJedis, but UnifiedJedis's only public constructor is
    // deprecated too and connects eagerly. JedisPool connects lazily, so a dead Valkey never delays startup.
    @Suppress("DEPRECATION")
    private fun newPool(url: String): JedisPool {
        // Every failure throws the same fixed message: URISyntaxException and its neighbours echo the input,
        // which contains the password.
        val uri = try {
            URI(url)
        } catch (e: URISyntaxException) {
            throw IllegalArgumentException(VALKEY_URL_INVALID)
        }
        val host = uri.host
        val password = decodePassword(uri.rawUserInfo)
        if (uri.scheme != "redis" || host == null || password == null) throw IllegalArgumentException(VALKEY_URL_INVALID)
        val database = uri.path?.trim('/')?.toIntOrNull() ?: 0
        val config = GenericObjectPoolConfig<Jedis>().apply {
            maxTotal = 2
            setBlockWhenExhausted(false)
        }
        val client = DefaultJedisClientConfig.builder()
            .connectionTimeoutMillis(TIMEOUT_MS)
            .socketTimeoutMillis(TIMEOUT_MS)
            .database(database)
            .password(password)
            .build()
        return JedisPool(config, HostAndPort(host, if (uri.port == -1) 6379 else uri.port), client)
    }

    private fun key(id: UUID): String = "users:profile:$id"
}

/**
 * The password of `redis://:password@host` from the raw userinfo, percent-decoded strictly: a malformed escape or
 * malformed UTF-8 is rejected (null) instead of being replaced silently. Null when there is no password.
 */
private fun decodePassword(rawUserInfo: String?): String? {
    val raw = rawUserInfo?.substringAfter(':', missingDelimiterValue = "")?.takeIf { it.isNotEmpty() } ?: return null
    val src = raw.toByteArray(UTF_8)
    val out = ByteArrayOutputStream(src.size)
    var i = 0
    while (i < src.size) {
        if (src[i] == '%'.code.toByte()) {
            if (i + 2 >= src.size) return null
            val hi = Character.digit(src[i + 1].toInt(), 16)
            val lo = Character.digit(src[i + 2].toInt(), 16)
            if (hi < 0 || lo < 0) return null
            out.write(hi * 16 + lo)
            i += 3
        } else {
            out.write(src[i].toInt())
            i++
        }
    }
    return try {
        UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString().takeIf { it.isNotEmpty() }
    } catch (e: CharacterCodingException) {
        null
    }
}

/**
 * Cache-aside around a repository. Reads go through the cache. Patches evict only after the repository
 * has returned, so the row is already committed. Cache failures never reach the caller.
 *
 * Accepted staleness (see Decisions): a reader that loaded the row before a patch may put the old value after
 * the eviction. That value expires within the cache TTL, so read-your-writes is not guaranteed.
 */
class CachedUsers(private val inner: UserRepository, private val cache: ProfileCache) : UserRepository {

    override fun create(id: UUID, c: CreateUser): User = inner.create(id, c)

    override fun find(id: UUID): User? {
        safely("get") { cache.get(id) }?.let { return it }
        val user = inner.find(id) ?: return null // a 404 is never cached
        safely("put") { cache.put(user) }
        return user
    }

    override fun patch(id: UUID, p: PatchUser): User? {
        val user = inner.patch(id, p)
        safely("evict") { cache.evict(id) }
        return user
    }

    private fun <T> safely(op: String, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        log.warn("profile cache {} failed ({})", op, e.javaClass.simpleName)
        null
    }
}
