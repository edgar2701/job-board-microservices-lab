package jobboard.users

import com.zaxxer.hikari.HikariDataSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID

/** One Postgres container per test JVM, shared by all DB-backed tests. */
object Containers {
    val postgres: PostgreSQLContainer by lazy {
        PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine")).also { it.start() }
    }

    /** One password-protected Valkey per test JVM, same image as the dev stack. */
    val valkey: ValkeyServer by lazy {
        val password = "pw-" + UUID.randomUUID().toString()
        val container = GenericContainer(DockerImageName.parse("valkey/valkey:8.0-alpine"))
            .withExposedPorts(VALKEY_PORT)
            .withCommand("valkey-server", "--requirepass", password, "--save", "", "--appendonly", "no")
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1))
        container.start()
        ValkeyServer(container.host, container.getMappedPort(VALKEY_PORT), password)
    }
}

private const val VALKEY_PORT = 6379

/** Address and password of the shared test Valkey. Never print these outside test output. */
class ValkeyServer(val host: String, val port: Int, val password: String) {
    /** The same URL form as `VALKEY_URL`. */
    val url: String get() = "redis://:$password@$host:$port/0"
}

/**
 * A new empty database in the shared container. The caller closes the returned pool (`use {}`).
 * Pool max defaults to 2 so many tests can run without exhausting the container's max_connections.
 */
fun freshDataSource(migrated: Boolean = true, maxPool: Int = 2, connectionTimeoutMs: Long = 30_000): HikariDataSource {
    val container = Containers.postgres
    val dbName = "t_" + UUID.randomUUID().toString().replace("-", "")
    container.createConnection("").use { conn ->
        conn.createStatement().use { it.execute("CREATE DATABASE \"$dbName\"") }
    }
    val creds = JdbcCreds(
        jdbcUrl = "jdbc:postgresql://${container.host}:${container.firstMappedPort}/$dbName",
        user = container.username,
        password = container.password,
    )
    // Migration runs on its own pool, so a one-connection test pool does not starve Flyway.
    if (migrated) createDataSource(creds, maxPool = 2).use { migrate(it) }
    return createDataSource(creds, maxPool = maxPool, connectionTimeoutMs = connectionTimeoutMs)
}
