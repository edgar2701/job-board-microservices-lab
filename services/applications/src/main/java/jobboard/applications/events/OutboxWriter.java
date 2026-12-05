package jobboard.applications.events;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes one envelope row into the outbox. Call it INSIDE the business transaction, after the write, so the event
 * exists if and only if the change does. The row id is the envelope id; trace fields are NULL without a valid span.
 */
@Component
public class OutboxWriter {

    static final int ENVELOPE_VERSION = 1;

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    public OutboxWriter(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public void insert(UUID aggregateId, String type, Object snapshot) {
        UUID id = UUID.randomUUID();
        SpanContext span = Span.current().getSpanContext();
        String traceId = span.isValid() ? span.getTraceId() : null;
        String traceparent = span.isValid()
                ? "00-" + span.getTraceId() + "-" + span.getSpanId() + "-" + span.getTraceFlags().asHex()
                : null;
        String payload = json.writeValueAsString(new Envelope(id.toString(), type, ENVELOPE_VERSION,
                clock.instant(), traceId, snapshot));
        jdbc.sql("INSERT INTO outbox (id, aggregate_id, type, payload, traceparent) "
                        + "VALUES (:id, :aggregate, :type, CAST(:payload AS jsonb), :traceparent)")
                .param("id", id)
                .param("aggregate", aggregateId)
                .param("type", type)
                .param("payload", payload)
                .param("traceparent", traceparent)
                .update();
    }

    /** The envelope of service-contract section 1, with data = the full snapshot. */
    record Envelope(String id, String type, int version,
            @JsonProperty("occurred_at") Instant occurredAt,
            @JsonProperty("trace_id") String traceId,
            Object data) {
    }
}
