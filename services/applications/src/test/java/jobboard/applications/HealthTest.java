package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** /health with the real database, and the pool settings of the DataSource. */
@AutoConfigureMockMvc
@Tag("integration")
class HealthTest extends AbstractAppTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    DataSource dataSource;

    @Test
    void healthIsUpWithoutAToken() throws Exception {
        mvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("up"));
    }

    @Test
    void healthIgnoresAnInvalidOrExpiredBearerToken() throws Exception {
        mvc.perform(get("/health").header("Authorization", "Bearer abc.def.ghi"))
                .andExpect(status().isOk());
        mvc.perform(get("/health").header("Authorization", "Bearer " + Tokens.rs256(
                        with(c -> c.put("exp", java.time.Instant.now().getEpochSecond() - 3600)), TestKeys.KEYS.getPrivate())))
                .andExpect(status().isOk());
    }

    private static java.util.Map<String, Object> with(java.util.function.Consumer<java.util.Map<String, Object>> change) {
        java.util.Map<String, Object> claims = Tokens.claims("0f8fad5b-d9cb-469f-a165-70867728950e", "candidate");
        change.accept(claims);
        return claims;
    }

    @Test
    void poolHasASocketTimeoutSoAHungReadCannotHoldAConnectionForever() {
        HikariDataSource hikari = (HikariDataSource) dataSource;
        assertThat(hikari.getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("5");
    }

    @Test
    void postToHealthIsProblem405NotAuthError() throws Exception {
        mvc.perform(post("/health"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(header().exists("Allow"));
    }

    @Test
    void poolIsCappedAtFourWithA3sTimeoutAndWorks() throws Exception {
        HikariDataSource hikari = (HikariDataSource) dataSource;
        assertThat(hikari.getMaximumPoolSize()).isEqualTo(4);
        assertThat(hikari.getConnectionTimeout()).isEqualTo(3000);
        try (Connection connection = dataSource.getConnection()) {
            assertThat(connection.isValid(2)).isTrue();
        }
    }
}
