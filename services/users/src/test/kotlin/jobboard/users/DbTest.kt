package jobboard.users

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

/** Real Postgres: migrations, constraints and locks. Runs in the integration tier. */
@Tag("integration")
class DbTest {

    private fun java.sql.Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    @Test
    fun `lowercased duplicate email violates the unique index`() {
        freshDataSource().use { ds ->
            ds.connection.use { c ->
                c.exec("INSERT INTO users (id, email, display_name) VALUES (gen_random_uuid(), 'A@b.co', 'Ada')")
                val ex = assertFailsWith<SQLException> {
                    c.exec("INSERT INTO users (id, email, display_name) VALUES (gen_random_uuid(), 'a@B.co', 'Ada2')")
                }
                assertEquals("23505", ex.sqlState)
            }
        }
    }

    @Test
    fun `an 81 character display name violates the check`() {
        freshDataSource().use { ds ->
            ds.connection.use { c ->
                val name = "x".repeat(81)
                val ex = assertFailsWith<SQLException> {
                    c.exec("INSERT INTO users (id, email, display_name) VALUES (gen_random_uuid(), 'z@b.co', '$name')")
                }
                assertEquals("23514", ex.sqlState)
            }
        }
    }

    @Test
    fun `a 501 character bio violates the check and an empty display name too`() {
        freshDataSource().use { ds ->
            ds.connection.use { c ->
                val bio = "b".repeat(501)
                val bioEx = assertFailsWith<SQLException> {
                    c.exec("INSERT INTO users (id, email, display_name, bio) VALUES (gen_random_uuid(), 'bio@b.co', 'Ada', '$bio')")
                }
                assertEquals("23514", bioEx.sqlState)
                val nameEx = assertFailsWith<SQLException> {
                    c.exec("INSERT INTO users (id, email, display_name) VALUES (gen_random_uuid(), 'e@b.co', '')")
                }
                assertEquals("23514", nameEx.sqlState)
            }
        }
    }

    @Test
    fun `migrate twice is a no-op`() {
        freshDataSource(migrated = false).use { ds ->
            migrate(ds)
            migrate(ds)
        }
    }

    @Test
    fun `createDataSource honours the pool size`() {
        val creds = JdbcCreds(
            jdbcUrl = "jdbc:postgresql://${Containers.postgres.host}:${Containers.postgres.firstMappedPort}/postgres",
            user = Containers.postgres.username,
            password = Containers.postgres.password,
        )
        createDataSource(creds, maxPool = 4).use { ds ->
            assertEquals(4, ds.maximumPoolSize)
        }
    }

    /** Sentinel: the hook did not handle the call, so the real target runs it. */
    private object PassThrough

    /** A dynamic proxy over [target]; [hook] may answer a call or throw, or return [PassThrough]. */
    private fun <T : Any> proxied(target: Any, iface: Class<T>, hook: (String, Array<Any?>?) -> Any?): T {
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            val hooked = hook(method.name, args)
            if (hooked !== PassThrough) {
                hooked
            } else {
                try {
                    method.invoke(target, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        } as T
    }

    /** Every connection from [ds] is wrapped by [hook]; the hook sees each call before the real connection does. */
    private fun dataSourceHooked(ds: DataSource, hook: (Connection, String, Array<Any?>?) -> Any?): DataSource =
        proxied(ds, DataSource::class.java) { name, _ ->
            if (name == "getConnection") {
                val real = ds.connection
                proxied(real, Connection::class.java) { method, args -> hook(real, method, args) }
            } else {
                PassThrough
            }
        }

    private fun isSelectForUpdate(name: String, args: Array<Any?>?) =
        name == "prepareStatement" && (args?.firstOrNull() as? String)?.contains("FOR UPDATE") == true

    @Test
    fun `patch leaves autoCommit on for the connection on success and on failure`() {
        freshDataSource().use { real ->
            val repo = JdbcUserRepository(real)
            val id = UUID.randomUUID()
            repo.create(id, CreateUser("tx@example.co", "Ada"))

            var autoCommitAtCloseOnSuccess: Boolean? = null
            val okDs = dataSourceHooked(real) { conn, name, _ ->
                if (name == "close") autoCommitAtCloseOnSuccess = conn.autoCommit
                PassThrough
            }
            JdbcUserRepository(okDs).patch(id, PatchUser(displayName = "Ada L"))
            assertEquals(true, autoCommitAtCloseOnSuccess, "success path must restore autoCommit")

            var autoCommitAtCloseOnFailure: Boolean? = null
            val failDs = dataSourceHooked(real) { conn, name, args ->
                when {
                    isSelectForUpdate(name, args) -> throw SQLException("select-boom")
                    name == "close" -> autoCommitAtCloseOnFailure = conn.autoCommit
                    else -> Unit
                }
                PassThrough
            }
            assertFailsWith<SQLException> { JdbcUserRepository(failDs).patch(id, PatchUser(displayName = "Nope")) }
            assertEquals(true, autoCommitAtCloseOnFailure, "failure path must restore autoCommit")
        }
    }

    @Test
    fun `a failing rollback is added as suppressed and does not mask the original failure`() {
        freshDataSource().use { real ->
            val repo = JdbcUserRepository(real)
            val id = UUID.randomUUID()
            repo.create(id, CreateUser("rb@example.co", "Ada"))

            val failDs = dataSourceHooked(real) { _, name, args ->
                when {
                    isSelectForUpdate(name, args) -> throw SQLException("select-boom")
                    name == "rollback" -> throw SQLException("rollback-boom")
                    else -> PassThrough
                }
            }
            val thrown = assertFailsWith<SQLException> {
                JdbcUserRepository(failDs).patch(id, PatchUser(displayName = "Nope"))
            }
            assertEquals("select-boom", thrown.message)
            assertEquals(listOf("rollback-boom"), thrown.suppressed.map { it.message })
        }
    }

    @Test
    fun `createDataSource gives up on a connection after 3 seconds`() {
        val creds = JdbcCreds(
            jdbcUrl = "jdbc:postgresql://${Containers.postgres.host}:${Containers.postgres.firstMappedPort}/postgres",
            user = Containers.postgres.username,
            password = Containers.postgres.password,
        )
        createDataSource(creds).use { ds ->
            assertEquals(4, ds.maximumPoolSize)
            assertEquals(3000L, ds.connectionTimeout)
        }
    }

    /**
     * Transaction A starts first (its now() is the earlier transaction start), then waits. Transaction B patches
     * and commits in between. A then updates the same row. With now() A would stamp updated_at with its earlier
     * start and move it backwards; clock_timestamp() keeps it at or after every returned value.
     */
    @Test
    fun `concurrent patches never move updated_at backwards`() {
        freshDataSource().use { real ->
            val id = UUID.randomUUID()
            JdbcUserRepository(real).create(id, CreateUser("clock@example.co", "Ada"))

            val aStarted = java.util.concurrent.CountDownLatch(1)
            val bCommitted = java.util.concurrent.CountDownLatch(1)
            val aHooked = dataSourceHooked(real) { conn, name, args ->
                if (isSelectForUpdate(name, args) && aStarted.count == 1L) {
                    // First statement of A's transaction: BEGIN (and now()) happen here, before B runs.
                    conn.createStatement().use { it.execute("SELECT 1") }
                    aStarted.countDown()
                    check(bCommitted.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "B never committed" }
                }
                PassThrough
            }

            var fromA: User? = null
            val a = kotlin.concurrent.thread { fromA = JdbcUserRepository(aHooked).patch(id, PatchUser(displayName = "A")) }
            check(aStarted.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val fromB = JdbcUserRepository(real).patch(id, PatchUser(displayName = "B"))!!
            bCommitted.countDown()
            a.join(15_000)

            val returnedMax = listOf(fromA!!.updatedAt, fromB.updatedAt).maxOf { java.time.Instant.parse(it) }
            val stored = java.time.Instant.parse(JdbcUserRepository(real).find(id)!!.updatedAt)
            assertTrue(!stored.isBefore(returnedMax), "stored updated_at $stored is before a returned value $returnedMax")
        }
    }
}
