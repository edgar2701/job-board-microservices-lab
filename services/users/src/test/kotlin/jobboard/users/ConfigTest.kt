package jobboard.users

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigTest {

    @Test
    fun `fromEnv without DATABASE_URL fails naming the variable`() {
        val ex = assertFailsWith<IllegalArgumentException> {
            AppConfig.fromEnv(emptyMap())
        }
        assertTrue(ex.message!!.contains("DATABASE_URL"), "message was: ${ex.message}")
    }

    @Test
    fun `PORT defaults to 8082`() {
        val config = AppConfig.fromEnv(mapOf("DATABASE_URL" to "postgresql://u:p@127.0.0.1:5432/users"))
        assertEquals(8082, config.port)
    }

    @Test
    fun `toJdbc builds a JDBC url and credentials`() {
        val creds = toJdbc("postgresql://users_svc:pw@127.0.0.1:5432/users")
        assertEquals("jdbc:postgresql://127.0.0.1:5432/users", creds.jdbcUrl)
        assertEquals("users_svc", creds.user)
        assertEquals("pw", creds.password)
    }

    @Test
    fun `toJdbc URL-decodes the password`() {
        val creds = toJdbc("postgresql://users_svc:p%40ss@127.0.0.1:5432/users")
        assertEquals("p@ss", creds.password)
    }

    private val fixedMessage = "DATABASE_URL is invalid (not echoed)"

    @Test
    fun `a password with a hash or a space fails with the fixed message and no password text`() {
        for (url in listOf(
            "postgresql://users_svc:s3cretPW#frag@127.0.0.1:5432/users",
            "postgresql://users_svc:s3cret PW@127.0.0.1:5432/users",
            "postgresql://users_svc:s3cretPW@/users",
        )) {
            val ex = assertFailsWith<IllegalArgumentException> { toJdbc(url) }
            assertEquals(fixedMessage, ex.message)
            assertFalse(ex.toString().contains("s3cretPW"), "exception text leaked the password")
            assertFalse(ex.stackTraceToString().contains("s3cretPW"), "stack trace leaked the password")
        }
    }

    @Test
    fun `a missing port defaults to 5432`() {
        assertEquals("jdbc:postgresql://127.0.0.1:5432/users", toJdbc("postgresql://u:p@127.0.0.1/users").jdbcUrl)
    }

    @Test
    fun `AppConfig toString never shows the database url, the valkey url or the password`() {
        val config = AppConfig.fromEnv(
            mapOf(
                "DATABASE_URL" to "postgresql://users_svc:dbSECRET@127.0.0.1:5432/users",
                "VALKEY_URL" to "redis://:cacheSECRET@127.0.0.1:6379/0",
            ),
        )
        val text = config.toString()
        assertFalse(text.contains("dbSECRET"), text)
        assertFalse(text.contains("cacheSECRET"), text)
        assertTrue(text.contains("***"), text)
    }

    @Test
    fun `JdbcCreds toString never shows the password`() {
        val text = toJdbc("postgresql://users_svc:pwSECRET@127.0.0.1:5432/users").toString()
        assertFalse(text.contains("pwSECRET"), text)
        assertTrue(text.contains("users_svc"), "the user name is not a secret: $text")
    }

    private val urlOnly = mapOf("DATABASE_URL" to "postgresql://u:p@127.0.0.1:5432/users")

    @Test
    fun `BIND_ADDRESS defaults to loopback IPv4`() {
        assertEquals("127.0.0.1", AppConfig.fromEnv(urlOnly).bindAddress)
    }

    @Test
    fun `BIND_ADDRESS override is used`() {
        assertEquals("0.0.0.0", AppConfig.fromEnv(urlOnly + ("BIND_ADDRESS" to "0.0.0.0")).bindAddress)
    }

    @Test
    fun `BIND_ADDRESS accepts an IPv6 literal`() {
        assertEquals("::", AppConfig.fromEnv(urlOnly + ("BIND_ADDRESS" to "::")).bindAddress)
    }

    @Test
    fun `an unparsable BIND_ADDRESS fails naming the variable and without echoing the value`() {
        val ex = assertFailsWith<IllegalArgumentException> {
            AppConfig.fromEnv(urlOnly + ("BIND_ADDRESS" to "not-an-ip-SECRETADDR"))
        }
        assertTrue(ex.message!!.contains("BIND_ADDRESS"), "message was: ${ex.message}")
        assertFalse(ex.message!!.contains("SECRETADDR"), "message echoes the value: ${ex.message}")
    }

    @Test
    fun `a hostname BIND_ADDRESS is rejected without a DNS lookup`() {
        assertFailsWith<IllegalArgumentException> {
            AppConfig.fromEnv(urlOnly + ("BIND_ADDRESS" to "localhost"))
        }
    }
}
