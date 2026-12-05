package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jobboard.applications.web.DbPing;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** /health answers 503 when the database check fails or hangs, and the 2 s bound holds. */
@AutoConfigureMockMvc
@Tag("integration")
class HealthDownTest extends AbstractAppTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    DbPing dbPing;

    @AfterEach
    void restore() {
        reset(dbPing);
    }

    @Test
    void failingCheckIs503Down() throws Exception {
        doThrow(new IllegalStateException("db said no")).when(dbPing).ping();
        mvc.perform(get("/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("down"));
    }

    @Test
    void hangingCheckIsCutAt2sAndThenTheServiceRecovers() throws Exception {
        doAnswer(invocation -> {
            Thread.sleep(10_000);
            return null;
        }).when(dbPing).ping();

        long start = System.nanoTime();
        mvc.perform(get("/health")).andExpect(status().isServiceUnavailable());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertThat(elapsedMs).isLessThan(4_000L);

        doNothing().when(dbPing).ping();
        mvc.perform(get("/health")).andExpect(status().isOk());
    }
}
