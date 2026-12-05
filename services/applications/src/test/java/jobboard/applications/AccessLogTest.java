package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import jobboard.applications.web.AccessLogFilter;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/**
 * Access log fields (service-contract section 4), checked on the JSON line the Logstash encoder writes: the contract
 * fields must sit at the top level, and nothing from the query, headers or token may appear.
 */
@AutoConfigureMockMvc
@Tag("integration")
class AccessLogTest extends AbstractAppTest {

    static final String SUB = "0f8fad5b-d9cb-469f-a165-70867728950e";
    static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    static final String SPAN_ID = "b7ad6b7169203331";

    @Autowired
    MockMvc mvc;

    private final JsonMapper json = JsonMapper.builder().build();
    private ListAppender<ILoggingEvent> appender;
    private Logger logger;
    private LogstashEncoder encoder;

    @BeforeEach
    void attach() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        logger = context.getLogger(AccessLogFilter.LOGGER_NAME);
        appender = new ListAppender<>();
        appender.setContext(context);
        appender.start();
        logger.addAppender(appender);
        encoder = new LogstashEncoder();
        encoder.setContext(context);
        encoder.start();
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        encoder.stop();
        MDC.clear();
    }

    @Test
    void accessLineHasTheContractFieldsAtTopLevel() throws Exception {
        // The OpenTelemetry agent normally fills these; the test stands in for it.
        MDC.put("trace_id", TRACE_ID);
        MDC.put("span_id", SPAN_ID);
        String token = Tokens.valid(SUB, "candidate");

        mvc.perform(get("/probe/any").header("Authorization", "Bearer " + token)
                        .header("X-Request-Id", "req-log-1").queryParam("secret", "qvalue-xyz"))
                .andExpect(status().isOk());

        Map<String, Object> line = accessLine();
        assertThat(line).containsEntry("message", "request")
                .containsEntry("method", "GET")
                .containsEntry("path", "/probe/any")
                .containsEntry("status", 200)
                .containsEntry("request_id", "req-log-1")
                .containsEntry("trace_id", TRACE_ID)
                .containsEntry("span_id", SPAN_ID);
        assertThat(line.get("duration_ms")).isInstanceOf(Number.class);
        String everything = json.writeValueAsString(line);
        assertThat(everything).doesNotContain("qvalue-xyz").doesNotContain(token).doesNotContain("Bearer");
    }

    @Test
    void traceFieldsAreAbsentWithoutAnAgent() throws Exception {
        mvc.perform(get("/health")).andExpect(status().isOk());

        Map<String, Object> line = accessLine();
        assertThat(line).doesNotContainKeys("trace_id", "span_id");
        assertThat(line).containsEntry("status", 200);
    }

    private Map<String, Object> accessLine() throws Exception {
        ILoggingEvent event = appender.list.stream()
                .filter(e -> "request".equals(e.getFormattedMessage()))
                .reduce((first, second) -> second)
                .orElseThrow();
        String encoded = new String(encoder.encode(event), StandardCharsets.UTF_8);
        return json.readValue(encoded, json.getTypeFactory().constructMapType(Map.class, String.class, Object.class));
    }
}
