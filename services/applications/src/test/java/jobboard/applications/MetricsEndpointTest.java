package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** GET /metrics (Prometheus text, no token) and the cardinality and auth rules around it. */
@AutoConfigureMockMvc
@Tag("integration")
class MetricsEndpointTest extends AbstractAppTest {

    static final String SUB = "0f8fad5b-d9cb-469f-a165-70867728950e";
    static final String CANDIDATE = "Bearer " + Tokens.valid(SUB, "candidate");
    static final Pattern URI_LABEL = Pattern.compile("http_server_requests_seconds_count\\{[^}]*uri=\"([^\"]*)\"");

    @Autowired
    MockMvc mvc;

    @Test
    void metricsAnswers200WithoutToken() throws Exception {
        mvc.perform(get("/")).andExpect(status().isUnauthorized());
        mvc.perform(get("/").header("Authorization", CANDIDATE)).andExpect(status().isOk());
        MvcResult result = mvc.perform(get("/metrics"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/plain"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).contains("http_server_requests_seconds_count");
    }

    @Test
    void otherPathsStillNeedAToken() throws Exception {
        mvc.perform(get("/")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health")).andExpect(status().isUnauthorized());
        // With a token, GET /actuator matches the existing GET /{id} route (malformed id: 400), never an actuator 200.
        assertNotOk(mvc.perform(get("/actuator").header("Authorization", CANDIDATE)).andReturn().getResponse().getStatus());
        assertNotOk(mvc.perform(get("/actuator/health").header("Authorization", CANDIDATE)).andReturn().getResponse().getStatus());
    }

    private static void assertNotOk(int status) {
        assertThat(status).isIn(400, 404);
    }

    @Test
    void invalidAuthorizationHeaderOnMetricsIsHarmless() throws Exception {
        mvc.perform(get("/metrics").header("Authorization", "Bearer junk"))
                .andExpect(status().isOk());
    }

    @Test
    void uriLabelIsTheTemplate() throws Exception {
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/{id}/withdraw", UUID.randomUUID()).header("Authorization", CANDIDATE));
        }
        String body = scrape();
        assertThat(body).contains("uri=\"/{id}/withdraw\"");
        for (String uri : uriLabels(body)) {
            assertThat(uri).doesNotMatch(".*[0-9a-f]{8}-[0-9a-f]{4}-.*");
        }
    }

    @Test
    void unknownPathsDoNotCreateSeriesPerPath() throws Exception {
        Set<String> before = uriLabels(scrape());
        for (int i = 0; i < 50; i++) {
            String junk = "/junk-" + UUID.randomUUID() + "/" + i;
            if (i % 2 == 0) {
                mvc.perform(get(junk).header("Authorization", CANDIDATE));
            } else {
                mvc.perform(get(junk));
            }
        }
        String body = scrape();
        assertThat(body).doesNotContain("junk-");
        // The context is shared, so earlier tests may already own NOT_FOUND or UNKNOWN: the rule is that no new label exists.
        Set<String> after = uriLabels(body);
        assertThat(after).isSubsetOf(union(before, "NOT_FOUND", "UNKNOWN"));
        assertThat(after).containsAnyOf("NOT_FOUND", "UNKNOWN");
    }

    @Test
    void healthAndMetricsAreNotCounted() throws Exception {
        mvc.perform(get("/health"));
        mvc.perform(get("/metrics"));
        String body = scrape();
        assertThat(body).doesNotContain("uri=\"/health\"");
        assertThat(body).doesNotContain("uri=\"/metrics\"");
    }

    private String scrape() throws Exception {
        return mvc.perform(get("/metrics")).andReturn().getResponse().getContentAsString();
    }

    private static Set<String> union(Set<String> base, String... extra) {
        Set<String> all = new HashSet<>(base);
        all.addAll(java.util.List.of(extra));
        return all;
    }

    private static Set<String> uriLabels(String body) {
        Set<String> uris = new HashSet<>();
        Matcher matcher = URI_LABEL.matcher(body);
        while (matcher.find()) {
            uris.add(matcher.group(1));
        }
        return uris;
    }
}
