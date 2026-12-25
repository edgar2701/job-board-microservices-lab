package jobboard.users

import io.github.edgar2701.smartcache.SmartCaches
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

fun main() {
    val config = try {
        AppConfig.fromEnv(System.getenv())
    } catch (e: IllegalArgumentException) {
        System.err.println("users: ${e.message}")
        exitProcess(1)
    }
    // No unauthenticated mode: without a verification key the service does not start.
    val publicKey = try {
        loadPublicKeyFromFile(config.jwtPublicKeyFile)
    } catch (e: IllegalArgumentException) {
        System.err.println("users: ${e.message}")
        exitProcess(1)
    }
    // Validated before the DataSource exists. The message never echoes the URL, which carries the password.
    val valkeyConfig = config.valkeyUrl?.let { url ->
        try {
            profileValkeyConfig(url)
        } catch (e: IllegalArgumentException) {
            System.err.println("users: VALKEY_URL is invalid (not echoed)")
            exitProcess(1)
        }
    }
    val creds = try {
        toJdbc(config.databaseUrl)
    } catch (e: IllegalArgumentException) {
        System.err.println("users: $DATABASE_URL_INVALID")
        exitProcess(1)
    }
    val ds = createDataSource(creds)
    var publisher: KafkaEventPublisher? = null
    var caches: SmartCaches? = null

    // A failed startup closes what was already created, then exits 1. Only class names are printed: messages can carry secrets.
    fun failStartup(message: String): Nothing {
        System.err.println("users: $message")
        ShutdownSteps(
            listOfNotNull(
                publisher?.let { ShutdownStep("kafka producer") { it.close() } },
                caches?.let { ShutdownStep("valkey") { it.close() } },
                ShutdownStep("database pool") { ds.close() },
            ),
        ).run()
        exitProcess(1)
    }

    try {
        migrate(ds)
    } catch (e: Exception) {
        failStartup("database migration failed (${e.javaClass.simpleName}); check DATABASE_URL and the database")
    }
    // Without VALKEY_URL there is no cache: reads go straight to Postgres.
    caches = valkeyConfig?.let(::connectProfileCaches)
    val users = SmartCachedUsers(JdbcUserRepository(ds), caches)
    // The relay runs only when a broker is configured; without KAFKA_BOOTSTRAP_SERVERS the outbox just fills up.
    publisher = try {
        config.kafkaBootstrap?.let { KafkaEventPublisher(it) }
    } catch (e: Exception) {
        failStartup("kafka producer could not be created (${e.javaClass.simpleName})")
    }
    val relay = publisher?.let { OutboxRelay(ds, it, config.eventsTopic, Clock.systemUTC()) }
    val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Loopback by default (BIND_ADDRESS); containers bind 0.0.0.0 and publish on 127.0.0.1 only.
    val server = embeddedServer(Netty, host = config.bindAddress, port = config.port) {
        module(
            Deps(
                ping = { pingDatabase(ds) },
                users = users,
                publicKey = publicKey,
                relayAlive = { relay?.isAlive ?: true },
            ),
        )
    }
    try {
        server.start(wait = false)
    } catch (e: Throwable) {
        // The port is bound before the relay starts, so a second instance never publishes.
        if (isBindFailure(e)) failStartup("port ${config.port} is already in use")
        failStartup("HTTP server failed to start (${e.javaClass.simpleName})")
    }
    relay?.start(relayScope)

    val relayStopped = AtomicBoolean(true)
    val shutdown = ShutdownSteps(
        listOf(
            ShutdownStep("http server") { server.stop(1_000, 5_000) },
            // The relay waits for its in-flight batch (it finishes or rolls back). A batch still blocked after 10 s
            // keeps the producer and the pool open; the process exits anyway.
            ShutdownStep("outbox relay") {
                if (relay != null) {
                    val stoppedInTime = runBlocking { relay.stop(10.seconds) }
                    relayStopped.set(stoppedInTime)
                    if (!stoppedInTime) {
                        System.err.println("users: outbox batch still in flight after 10 s, exiting without closing the producer or the pool")
                    }
                }
                relayScope.cancel()
            },
            ShutdownStep("kafka producer") { if (relayStopped.get()) publisher?.close() },
            ShutdownStep("valkey") { caches?.close() },
            ShutdownStep("database pool") { if (relayStopped.get()) ds.close() },
        ),
    )
    val mainExit = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(
        Thread({
            try {
                shutdown.run()
            } finally {
                mainExit.countDown()
            }
        }, "users-shutdown"),
    )
    // Blocks until the shutdown hook has run; then main returns and the JVM exits.
    mainExit.await()
}
