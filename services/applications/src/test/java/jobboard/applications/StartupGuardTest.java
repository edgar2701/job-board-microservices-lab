package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jobboard.applications.config.DataSourceConfig;
import jobboard.applications.config.SecurityConfig;
import org.junit.jupiter.api.Test;

/** The service refuses to start without a token key or a database URL (no Spring context needed). */
class StartupGuardTest {

    @Test
    void refusesToStartWithoutPublicKeyFile() {
        assertThatThrownBy(() -> new SecurityConfig().jwtDecoder(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_PUBLIC_KEY_FILE");
    }

    @Test
    void refusesToStartWithMissingPublicKeyFile() {
        assertThatThrownBy(() -> new SecurityConfig().jwtDecoder("/nonexistent/public.pem"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesToStartWithoutDatabaseUrl() {
        assertThatThrownBy(() -> new DataSourceConfig().dataSource(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("DATABASE_URL is required");
    }
}
