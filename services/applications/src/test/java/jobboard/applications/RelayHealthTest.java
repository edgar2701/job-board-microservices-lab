package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jobboard.applications.events.OutboxRelay;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** /health reports a relay whose loop died as down; a live loop leaves /health up. */
@AutoConfigureMockMvc
@Tag("integration")
class RelayHealthTest extends AbstractAppTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    OutboxRelay relay;

    @Test
    void deadRelayLoopIs503WithRelayStopped() throws Exception {
        when(relay.isAlive()).thenReturn(false);

        mvc.perform(get("/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("down"))
                .andExpect(jsonPath("$.relay").value("stopped"));
    }

    @Test
    void liveRelayLoopLeavesHealthUp() throws Exception {
        when(relay.isAlive()).thenReturn(true);

        mvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("up"));
        assertThat(relay).isNotNull();
    }
}
