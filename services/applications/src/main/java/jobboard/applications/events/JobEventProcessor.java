package jobboard.applications.events;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Applies one jobs.events record to the local replica (known_jobs). Idempotent on the envelope id: the processed_events
 * row and the replica write share one transaction, so a redelivered id changes nothing. Decoding and validation happen
 * here (the listener passes the raw bytes), so junk is a {@link PoisonMessageException} and never a crash loop.
 */
@Service
public class JobEventProcessor {

    public enum Outcome { APPLIED, DUPLICATE, SKIPPED }

    static final String CONSUMER = "applications.jobs";
    static final int SUPPORTED_VERSION = 1;
    static final String CREATED = "job.created";
    static final String CLOSED = "job.closed";
    private static final Set<String> KNOWN_TYPES = Set.of(CREATED, CLOSED);
    private static final Pattern CANONICAL_UUID =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final JdbcClient jdbc;

    public JobEventProcessor(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Applies one record in one transaction. Throws {@link PoisonMessageException} before any write when the record is
     * not a valid envelope. An unknown type is SKIPPED; a repeated envelope id is DUPLICATE.
     */
    @Transactional
    public Outcome process(ConsumerRecord<String, byte[]> record) {
        JsonNode envelope = decode(record.value());
        String eventId = canonicalUuid(envelope, "id");
        String type = requiredText(envelope, "type");
        checkVersion(envelope);
        requiredText(envelope, "occurred_at");
        if (!envelope.has("trace_id")) {
            throw new PoisonMessageException("envelope has no trace_id");
        }
        JsonNode data = envelope.get("data");
        if (data == null || !data.isObject()) {
            throw new PoisonMessageException("envelope has no data object");
        }
        if (!KNOWN_TYPES.contains(type)) {
            return Outcome.SKIPPED;
        }
        String jobId = canonicalUuid(data, "id");
        if (!jobId.equals(record.key())) {
            throw new PoisonMessageException("record key does not match data.id");
        }
        String owner = canonicalUuid(data, "owner_id");
        String status = requiredText(data, "status");
        if (!"open".equals(status) && !"closed".equals(status)) {
            throw new PoisonMessageException("data.status is not open or closed");
        }

        int inserted = jdbc.sql("INSERT INTO processed_events (event_id, consumer) VALUES (:event, :consumer) "
                        + "ON CONFLICT DO NOTHING")
                .param("event", UUID.fromString(eventId))
                .param("consumer", CONSUMER)
                .update();
        if (inserted == 0) {
            return Outcome.DUPLICATE;
        }
        if (CREATED.equals(type)) {
            // A replayed or late created never reopens a job that is already known.
            jdbc.sql("INSERT INTO known_jobs (job_id, owner_id, status) VALUES (:job, :owner, 'open') "
                            + "ON CONFLICT (job_id) DO NOTHING")
                    .param("job", UUID.fromString(jobId))
                    .param("owner", UUID.fromString(owner))
                    .update();
        } else {
            // A closed job never reopens: closed wins over any earlier state.
            jdbc.sql("INSERT INTO known_jobs (job_id, owner_id, status) VALUES (:job, :owner, 'closed') "
                            + "ON CONFLICT (job_id) DO UPDATE SET status = 'closed', updated_at = now()")
                    .param("job", UUID.fromString(jobId))
                    .param("owner", UUID.fromString(owner))
                    .update();
        }
        return Outcome.APPLIED;
    }

    /** Strict UTF-8, then one JSON object with no trailing tokens. */
    static JsonNode decode(byte[] value) {
        if (value == null) {
            throw new PoisonMessageException("record has no value");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(value))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new PoisonMessageException("value is not valid UTF-8");
        }
        JsonNode root;
        try {
            root = JSON.readTree(text);
        } catch (JacksonException e) {
            throw new PoisonMessageException("value is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new PoisonMessageException("value is not a JSON object");
        }
        return root;
    }

    private static void checkVersion(JsonNode envelope) {
        JsonNode version = envelope.get("version");
        if (version == null || !version.isIntegralNumber() || !version.canConvertToInt()) {
            throw new PoisonMessageException("envelope has no integer version");
        }
        int value = version.intValue();
        if (value > SUPPORTED_VERSION) {
            throw new PoisonMessageException("envelope version is newer than supported");
        }
        if (value < 1) {
            throw new PoisonMessageException("envelope version is not positive");
        }
    }

    private static String requiredText(JsonNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isString() || node.asString().isBlank()) {
            throw new PoisonMessageException("missing field " + field);
        }
        return node.asString();
    }

    private static String canonicalUuid(JsonNode parent, String field) {
        String text = requiredText(parent, field);
        if (!CANONICAL_UUID.matcher(text).matches()) {
            throw new PoisonMessageException("field " + field + " is not a canonical UUID");
        }
        return text;
    }
}
