package jobboard.applications;

import org.junit.jupiter.api.Tag;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared base for Spring tests: one Postgres container per JVM, the app's own DataSource pointed at it through
 * app.database-url, the test key as the verification key, and Kafka switched off (blank bootstrap servers) so no
 * test joins a real consumer group, even when applications-test exports KAFKA_BOOTSTRAP_SERVERS.
 */
@SpringBootTest(properties = "app.kafka.bootstrap-servers=")
@Tag("integration")
public abstract class AbstractAppTest {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.database-url", AbstractAppTest::databaseUrl);
        registry.add("app.jwt.public-key-file", () -> TestKeys.PUBLIC_PEM_FILE.toString());
        registry.add("app.kafka.bootstrap-servers", () -> "");
    }

    /** The same postgresql:// form that DATABASE_URL uses in the real service. */
    static String databaseUrl() {
        return "postgresql://" + POSTGRES.getUsername() + ":" + POSTGRES.getPassword()
                + "@" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + POSTGRES.getDatabaseName();
    }
}
