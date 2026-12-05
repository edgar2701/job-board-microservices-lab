package jobboard.applications.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class DataSourceConfig {

    static final int MAX_POOL = 4;
    static final long CONNECTION_TIMEOUT_MS = 3_000;
    static final int SOCKET_TIMEOUT_SECONDS = 5;

    /**
     * Built from app.database-url (DATABASE_URL). Hikari's default fail-fast applies: an unreachable database stops the
     * start (Flyway needs it at boot anyway). socketTimeout (seconds, pgjdbc) aborts a hung read so it cannot hold a
     * pool connection forever.
     */
    @Bean(destroyMethod = "close")
    public HikariDataSource dataSource(@Value("${app.database-url:}") String databaseUrl) {
        if (databaseUrl.isBlank()) {
            throw new IllegalStateException("DATABASE_URL is required");
        }
        JdbcCreds creds = DatabaseUrl.toJdbc(databaseUrl);
        HikariConfig config = new HikariConfig();
        config.setPoolName("applications");
        config.setJdbcUrl(creds.jdbcUrl());
        config.setUsername(creds.user());
        config.setPassword(creds.password());
        config.setMaximumPoolSize(MAX_POOL);
        config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        config.addDataSourceProperty("socketTimeout", String.valueOf(SOCKET_TIMEOUT_SECONDS));
        return new HikariDataSource(config);
    }
}
