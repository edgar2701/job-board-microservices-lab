package jobboard.users

import glide.api.logging.Logger
import io.github.edgar2701.smartcache.InvalidationFailedException
import io.github.edgar2701.smartcache.SmartCache
import io.github.edgar2701.smartcache.SmartCacheException
import io.github.edgar2701.smartcache.SmartCaches
import io.github.edgar2701.smartcache.ValkeyConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val log = LoggerFactory.getLogger("jobboard.users.cache")
private val REQUEST_TIMEOUT = Duration.ofMillis(200)

internal const val VALKEY_URL_INVALID = "VALKEY_URL is invalid: expected redis://:password@host:port/0"

/**
 * The smart-cache settings of `VALKEY_URL`. Every failure throws the same fixed message: the URL carries the password.
 * smart-cache cannot select a database, so only database 0 is accepted. `redis://` means no TLS (loopback lab).
 */
fun profileValkeyConfig(url: String): ValkeyConfig {
    val uri = try {
        URI(url)
    } catch (e: URISyntaxException) {
        throw IllegalArgumentException(VALKEY_URL_INVALID)
    }
    val host = uri.host
    val password = decodePassword(uri.rawUserInfo)
    val database = uri.path.orEmpty().trim('/')
    if (uri.scheme != "redis" || host == null || password == null || database !in setOf("", "0")) {
        throw IllegalArgumentException(VALKEY_URL_INVALID)
    }
    return ValkeyConfig.host(host)
        .withPort(if (uri.port == -1) 6379 else uri.port)
        .withPassword(password)
        .withTls(false)
        .withRequestTimeout(REQUEST_TIMEOUT)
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
 * Connects, or returns null (no cache, reads go to Postgres) when Valkey refuses the credentials. A Valkey that does
 * not answer is not a failure: smart-cache starts in outage mode and recovers alone. Close the result on shutdown.
 */
fun connectProfileCaches(config: ValkeyConfig): SmartCaches? = try {
    // GLIDE writes coloured text to stdout, where this service promises one JSON object per line. smart-cache logs the
    // outages itself.
    Logger.setLoggerConfig(Logger.Level.OFF)
    SmartCaches.tiered(config, prefix = "users")
} catch (e: SmartCacheException) {
    log.warn("valkey refused the connection ({}); running without the profile cache until a restart", e.javaClass.simpleName)
    null
}

/**
 * Profiles through smart-cache: memory, then Valkey (`users:profiles:<id>`), then [inner]. `ttl` plus `localTtl` is
 * 60 s, the staleness this service documents. Call it from an IO thread, like any [UserRepository]: it blocks.
 */
class SmartCachedUsers(private val inner: UserRepository, caches: SmartCaches?) : UserRepository {

    // Callers block an IO thread each while they wait for a load. Loads on plain Dispatchers.IO could then find no free
    // thread; a limited view of it has threads of its own. Four, like the database pool.
    private val loads = Dispatchers.IO.limitedParallelism(4)

    private val profiles: SmartCache<UUID, User>? = caches?.cache<UUID, User>(
        "profiles",
        source = { id -> withContext(loads) { inner.find(id) } },
    ) {
        ttl = 50.seconds
        localTtl = 10.seconds
    }

    /** No invalidation: a profile that does not exist is never cached. */
    override fun create(id: UUID, c: CreateUser): User = inner.create(id, c)

    override fun find(id: UUID): User? {
        val cache = profiles ?: return inner.find(id)
        return runBlocking { cache.get(id) }
    }

    /**
     * [inner] commits before it returns, so the commit is inside the block. The block stays on the calling thread, where
     * the caller's span is current (the outbox row needs it).
     */
    override fun patch(id: UUID, p: PatchUser): User? {
        val cache = profiles ?: return inner.patch(id, p)
        var committed = false
        var user: User? = null
        try {
            runBlocking {
                cache.write(id) {
                    user = inner.patch(id, p)
                    committed = true
                }
            }
        } catch (e: InvalidationFailedException) {
            // Valkey refused the delete. The change is in Postgres, so it is not an error of the request.
            if (!committed) throw e
            log.warn("valkey refused a profile invalidation ({}); it may be stale up to 60 s", e.javaClass.simpleName)
        }
        return user
    }
}
