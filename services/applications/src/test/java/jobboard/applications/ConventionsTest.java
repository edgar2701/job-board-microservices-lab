package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** Contract section 4: request ids, problem+json for 404/405/413, the 64 KB cap for declared bodies. */
@AutoConfigureMockMvc
@Tag("integration")
class ConventionsTest extends AbstractAppTest {

    static final String SUB = "0f8fad5b-d9cb-469f-a165-70867728950e";
    static final String CANDIDATE = "Bearer " + Tokens.valid(SUB, "candidate");

    @Autowired
    MockMvc mvc;

    @Test
    void wellFormedRequestIdIsReusedAndEchoed() throws Exception {
        mvc.perform(get("/health").header("X-Request-Id", "abc-123.X_9"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "abc-123.X_9"));
    }

    @Test
    void absentRequestIdIsGenerated() throws Exception {
        MvcResult result = mvc.perform(get("/health")).andReturn();
        String id = result.getResponse().getHeader("X-Request-Id");
        assertThat(id).isNotBlank();
        assertThat(java.util.UUID.fromString(id)).isNotNull();
    }

    @Test
    void malformedRequestIdIsReplacedNotEchoed() throws Exception {
        String tooLong = "a".repeat(129);
        for (String bad : new String[] {"bad id with space", tooLong, "semi;colon"}) {
            MvcResult result = mvc.perform(get("/health").header("X-Request-Id", bad)).andReturn();
            String echoed = result.getResponse().getHeader("X-Request-Id");
            assertThat(echoed).isNotEqualTo(bad);
            assertThat(echoed).matches("[0-9a-f-]{36}");
        }
    }

    @Test
    void requestIdIsEchoedOn401() throws Exception {
        mvc.perform(get("/probe/any").header("X-Request-Id", "req-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("X-Request-Id", "req-401"));
    }

    @Test
    void requestIdIsEchoedOn404And405And413() throws Exception {
        mvc.perform(get("/no/such/route").header("Authorization", CANDIDATE).header("X-Request-Id", "req-404"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Request-Id", "req-404"));
        mvc.perform(post("/health").header("X-Request-Id", "req-405"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("X-Request-Id", "req-405"));
        mvc.perform(post("/probe/echo").header("Authorization", CANDIDATE).header("X-Request-Id", "req-413")
                        .contentType(MediaType.APPLICATION_JSON).content("a".repeat(65_537)))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(header().string("X-Request-Id", "req-413"));
    }

    @Test
    void unknownPathWithValidTokenIs404ProblemJson() throws Exception {
        mvc.perform(get("/no/such/route").header("Authorization", CANDIDATE))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.title").value("Not Found"))
                .andExpect(jsonPath("$.status").value(404));
    }

    @Test
    void unknownPathWithoutTokenIs401() throws Exception {
        mvc.perform(get("/nope")).andExpect(status().isUnauthorized());
    }

    @Test
    void postToHealthIs405ProblemJsonWithAllow() throws Exception {
        mvc.perform(post("/health"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(header().string("Allow", org.hamcrest.Matchers.containsString("GET")))
                .andExpect(jsonPath("$.status").value(405));
    }

    @Test
    void exactly64KbIsAcceptedWithAToken() throws Exception {
        mvc.perform(post("/probe/echo").header("Authorization", CANDIDATE)
                        .contentType(MediaType.APPLICATION_JSON).content("a".repeat(65_536)))
                .andExpect(status().isOk());
    }

    @Test
    void oneByteOver64KbIsRejectedWith413ProblemJson() throws Exception {
        mvc.perform(post("/probe/echo").header("Authorization", CANDIDATE)
                        .contentType(MediaType.APPLICATION_JSON).content("a".repeat(65_537)))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(413));
    }

    @Test
    void declaredOversizeBodyIs413BeforeAuthentication() throws Exception {
        mvc.perform(post("/probe/echo").contentType(MediaType.APPLICATION_JSON).content("a".repeat(65_537)))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }
}
