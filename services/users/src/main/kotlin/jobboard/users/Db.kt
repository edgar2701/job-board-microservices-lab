package jobboard.users

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** Pool size 4 and a 3 s wait for a free connection (Hikari defaults to 30 s, far too long for a request). */
fun createDataSource(creds: JdbcCreds, maxPool: Int = 4, connectionTimeoutMs: Long = 3_000): HikariDataSource {
    val config = HikariConfig().apply {
        jdbcUrl = creds.jdbcUrl
        username = creds.user
        password = creds.password
        maximumPoolSize = maxPool
        connectionTimeout = connectionTimeoutMs
    }
    return HikariDataSource(config)
}

fun migrate(ds: DataSource) {
    Flyway.configure()
        .dataSource(ds)
        .locations("classpath:db/migration")
        .load()
        .migrate()
}

/**
 * Runs [work] in one transaction on one pooled connection: commit when it returns, rollback when it throws.
 * A failing rollback is added as suppressed and never masks the original exception. autoCommit is restored
 * before the connection goes back to the pool, except after a failed rollback (committing would keep the
 * half-done work).
 */
internal fun <T> DataSource.inTransaction(work: (Connection) -> T): T = connection.use { conn ->
    conn.autoCommit = false
    var transactionOpen = true
    try {
        val result = work(conn)
        conn.commit()
        transactionOpen = false
        result
    } catch (e: Throwable) {
        try {
            conn.rollback()
            transactionOpen = false
        } catch (rollbackFailure: Throwable) {
            e.addSuppressed(rollbackFailure)
        }
        throw e
    } finally {
        if (!transactionOpen) conn.autoCommit = true
    }
}

/** `SELECT 1` on a pooled connection. Any SQL failure means "down". */
fun pingDatabase(ds: DataSource): Boolean = try {
    ds.connection.use { c ->
        c.createStatement().use { st -> st.executeQuery("SELECT 1").use { rs -> rs.next() } }
    }
} catch (e: SQLException) {
    false
}
