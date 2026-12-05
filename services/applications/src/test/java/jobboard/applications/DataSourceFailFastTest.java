package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.pool.HikariPool;
import jobboard.applications.config.DataSourceConfig;
import org.junit.jupiter.api.Test;

/**
 * With the database unreachable the DataSource fails at construction (Hikari's default fail-fast), so the context does
 * not start on a dead database. Migrations need the database at boot anyway.
 */
class DataSourceFailFastTest {

    @Test
    void unreachableDatabaseFailsTheDataSourceAtStartup() {
        assertThatThrownBy(() -> new DataSourceConfig().dataSource("postgresql://u:p@127.0.0.1:1/applications"))
                .satisfiesAnyOf(
                        e -> org.assertj.core.api.Assertions.assertThat(e).isInstanceOf(com.zaxxer.hikari.pool.HikariPool.PoolInitializationException.class),
                        e -> org.assertj.core.api.Assertions.assertThat(e).isInstanceOf(RuntimeException.class));
    }
}
