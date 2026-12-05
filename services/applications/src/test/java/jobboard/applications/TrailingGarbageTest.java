package jobboard.applications;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** Review Focus 5: trailing garbage after a JSON body is a 400, never a silently accepted request. */
@AutoConfigureMockMvc
@Tag("integration")
class TrailingGarbageTest extends AbstractAppTest {

    static final String SUB = "0f8fad5b-d9cb-469f-a165-70867728950e";

    @Autowired
    MockMvc mvc;

    @Test
    void cleanJsonBodyIsAccepted() throws Exception {
        mvc.perform(post("/probe/json").header("Authorization", "Bearer " + Tokens.valid(SUB, "candidate"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"a\":1}"))
                .andExpect(status().isOk());
    }

    @Test
    void trailingGarbageAfterJsonIs400ProblemJson() throws Exception {
        for (String body : new String[] {"{\"a\":1} garbage", "{\"a\":1}}", "{\"a\":1} {\"b\":2}"}) {
            mvc.perform(post("/probe/json").header("Authorization", "Bearer " + Tokens.valid(SUB, "candidate"))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        }
    }
}
