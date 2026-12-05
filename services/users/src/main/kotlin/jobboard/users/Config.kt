package jobboard.users

import java.net.URI
import java.net.URISyntaxException

/** The only text printed for an invalid DATABASE_URL. The input itself carries the password and is never echoed. */
const val DATABASE_URL_INVALID = "DATABASE_URL is invalid (not echoed)"

data class AppConfig(
    val port: Int,
    val bindAddress: String,
    val databaseUrl: String,
    val valkeyUrl: String?,
    val kafkaBootstrap: String?,
    val jwtPublicKeyFile: String?,
    val eventsTopic: String,
) {
    /** Secrets are masked: the database and cache URLs carry passwords. */
    override fun toString(): String =
        "AppConfig(port=$port, databaseUrl=***, valkeyUrl=${valkeyUrl?.let { "***" }}, " +
            "kafkaBootstrap=$kafkaBootstrap, jwtPublicKeyFile=$jwtPublicKeyFile, eventsTopic=$eventsTopic)"

    companion object {
        private const val DEFAULT_PORT = 8082
        private const val DEFAULT_BIND_ADDRESS = "127.0.0.1"
        private const val DEFAULT_EVENTS_TOPIC = "users.events"

        fun fromEnv(env: Map<String, String>): AppConfig {
            val databaseUrl = env.nonBlank("DATABASE_URL")
                ?: throw IllegalArgumentException("DATABASE_URL is required")
            val port = env.nonBlank("PORT")?.let {
                it.toIntOrNull() ?: throw IllegalArgumentException("PORT must be an integer, got '$it'")
            } ?: DEFAULT_PORT
            // The message never echoes the value: it is configuration, but the rule is the same as for secrets.
            val bindAddress = env.nonBlank("BIND_ADDRESS")?.also {
                if (!isIpLiteral(it)) {
                    throw IllegalArgumentException("BIND_ADDRESS must be an IP address (127.0.0.1 by default, 0.0.0.0 in containers)")
                }
            } ?: DEFAULT_BIND_ADDRESS
            return AppConfig(
                port = port,
                bindAddress = bindAddress,
                databaseUrl = databaseUrl,
                valkeyUrl = env.nonBlank("VALKEY_URL"),
                kafkaBootstrap = env.nonBlank("KAFKA_BOOTSTRAP_SERVERS"),
                jwtPublicKeyFile = env.nonBlank("JWT_PUBLIC_KEY_FILE"),
                eventsTopic = env.nonBlank("USERS_EVENTS_TOPIC") ?: DEFAULT_EVENTS_TOPIC,
            )
        }

        private fun Map<String, String>.nonBlank(key: String): String? =
            this[key]?.takeIf { it.isNotBlank() }

        private val IPV4_LITERAL = Regex("""(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}""")

        /**
         * True for an IPv4 or IPv6 literal. A hostname is never accepted: it would need a DNS lookup at startup.
         * IPv6 is checked by its characters first, so a name with no colon never reaches InetAddress.
         */
        private fun isIpLiteral(value: String): Boolean {
            if (IPV4_LITERAL.matches(value)) return true
            val ipv6Chars = value.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
            if (!ipv6Chars || value.count { it == ':' } < 2) return false
            return try {
                java.net.InetAddress.getByName(value)
                true
            } catch (e: java.net.UnknownHostException) {
                false
            }
        }
    }
}

data class JdbcCreds(val jdbcUrl: String, val user: String, val password: String) {
    override fun toString(): String = "JdbcCreds(jdbcUrl=$jdbcUrl, user=$user, password=***)"
}

private fun invalidDatabaseUrl(): Nothing = throw IllegalArgumentException(DATABASE_URL_INVALID)

/**
 * Converts `postgresql://user:password@host:port/db` into a JDBC URL and credentials. Every failure throws the same
 * fixed message with no cause: URISyntaxException echoes the whole input, and the input holds the password.
 * A password with a raw `#` or a space is one such failure (percent-encode those characters).
 */
fun toJdbc(databaseUrl: String): JdbcCreds {
    val uri = try {
        URI(databaseUrl)
    } catch (e: URISyntaxException) {
        invalidDatabaseUrl()
    }
    if (uri.scheme != "postgresql" && uri.scheme != "postgres") invalidDatabaseUrl()
    val host = uri.host ?: invalidDatabaseUrl()
    val userInfo = uri.userInfo ?: invalidDatabaseUrl()
    val user = userInfo.substringBefore(':')
    if (user.isEmpty()) invalidDatabaseUrl()
    val password = userInfo.substringAfter(':', missingDelimiterValue = "")
    val port = if (uri.port == -1) 5432 else uri.port
    val query = uri.rawQuery?.let { "?$it" } ?: ""
    return JdbcCreds(
        jdbcUrl = "jdbc:postgresql://$host:$port${uri.rawPath}$query",
        user = user,
        password = password,
    )
}
