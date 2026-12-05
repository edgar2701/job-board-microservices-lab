package jobboard.applications.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import jobboard.applications.DbTest;
import jobboard.applications.events.JobEventProcessor.Outcome;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The consumer's database effects, checked without Kafka: the processor is called with hand-made records. */
@Tag("integration")
class JobEventProcessorTest extends DbTest {

    static final String CONSUMER = "applications.jobs";

    @Autowired
    JobEventProcessor processor;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void createdInsertsAnOpenJobWithItsOwner() {
        UUID job = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        assertThat(processor.process(record(job, envelope(UUID.randomUUID(), "job.created", job, owner, "open"))))
                .isEqualTo(Outcome.APPLIED);

        assertThat(knownStatus(job)).isEqualTo("open");
        assertThat(knownOwner(job)).isEqualTo(owner);
        assertThat(count("processed_events")).isEqualTo(1);
    }

    @Test
    void closedSetsTheJobClosed() {
        UUID job = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        processor.process(record(job, envelope(UUID.randomUUID(), "job.created", job, owner, "open")));

        assertThat(processor.process(record(job, envelope(UUID.randomUUID(), "job.closed", job, owner, "closed"))))
                .isEqualTo(Outcome.APPLIED);

        assertThat(knownStatus(job)).isEqualTo("closed");
    }

    @Test
    void aLateCreatedAfterClosedDoesNotReopenTheJob() {
        UUID job = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        processor.process(record(job, envelope(UUID.randomUUID(), "job.closed", job, owner, "closed")));

        processor.process(record(job, envelope(UUID.randomUUID(), "job.created", job, owner, "open")));

        assertThat(knownStatus(job)).isEqualTo("closed");
    }

    @Test
    void theSameEventIdTwiceChangesNothingAndInsertsOneProcessedRow() {
        UUID job = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        ConsumerRecord<String, byte[]> closed = record(job,
                envelope(UUID.randomUUID(), "job.closed", job, owner, "closed"));
        processor.process(closed);
        OffsetDateTime before = updatedAt(job);

        assertThat(processor.process(closed)).isEqualTo(Outcome.DUPLICATE);

        assertThat(count("processed_events")).isEqualTo(1);
        assertThat(count("known_jobs")).isEqualTo(1);
        assertThat(knownStatus(job)).isEqualTo("closed");
        assertThat(updatedAt(job)).isEqualTo(before);
    }

    @Test
    void anUnknownTypeIsSkippedAndWritesNothing() {
        UUID job = UUID.randomUUID();

        assertThat(processor.process(record(job,
                envelope(UUID.randomUUID(), "job.updated", job, UUID.randomUUID(), "open"))))
                .isEqualTo(Outcome.SKIPPED);

        assertThat(count("processed_events")).isZero();
        assertThat(count("known_jobs")).isZero();
    }

    @Test
    void junkIsPoisonAndLeavesNothingWritten() {
        UUID job = UUID.randomUUID();
        byte[][] junk = {
            "not json".getBytes(StandardCharsets.UTF_8),
            new byte[] {(byte) 0xFF, (byte) 0xFE, 'j', 'u', 'n', 'k'},
            "{\"id\":1} trailing".getBytes(StandardCharsets.UTF_8),
            "".getBytes(StandardCharsets.UTF_8),
            "[1,2]".getBytes(StandardCharsets.UTF_8),
        };
        for (byte[] value : junk) {
            assertThatThrownBy(() -> processor.process(new ConsumerRecord<>("jobs.events", 0, 0L, job.toString(), value)))
                    .isInstanceOf(PoisonMessageException.class);
        }
        assertThat(count("processed_events")).isZero();
        assertThat(count("known_jobs")).isZero();
    }

    @Test
    void aValidEnvelopeFollowedByTrailingGarbageIsPoisonAndLeavesNothingWritten() {
        UUID job = UUID.randomUUID();
        byte[] valid = JSON.writeValueAsBytes(envelope(UUID.randomUUID(), "job.created", job, UUID.randomUUID(), "open"));
        byte[] withTrailer = (new String(valid, StandardCharsets.UTF_8) + " trailing").getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> processor.process(new ConsumerRecord<>("jobs.events", 0, 0L, job.toString(), withTrailer)))
                .isInstanceOf(PoisonMessageException.class).hasMessage("value is not valid JSON");
        assertThat(count("processed_events")).isZero();
        assertThat(count("known_jobs")).isZero();
    }

    @Test
    void versionTwoIsPoisonAndLeavesNothingWritten() {
        UUID job = UUID.randomUUID();
        ObjectNode envelope = envelope(UUID.randomUUID(), "job.created", job, UUID.randomUUID(), "open");
        envelope.put("version", 2);

        assertThatThrownBy(() -> processor.process(record(job, envelope)))
                .isInstanceOf(PoisonMessageException.class);
        assertThat(count("processed_events")).isZero();
        assertThat(count("known_jobs")).isZero();
    }

    @Test
    void missingFieldsArePoison() {
        UUID job = UUID.randomUUID();
        String[] missing = {"id", "type", "version", "occurred_at", "trace_id", "data"};
        for (String field : missing) {
            ObjectNode envelope = envelope(UUID.randomUUID(), "job.created", job, UUID.randomUUID(), "open");
            envelope.remove(field);
            assertThatThrownBy(() -> processor.process(record(job, envelope)))
                    .as("missing %s", field).isInstanceOf(PoisonMessageException.class);
        }
        ObjectNode noOwner = envelope(UUID.randomUUID(), "job.created", job, UUID.randomUUID(), "open");
        ((ObjectNode) noOwner.get("data")).remove("owner_id");
        assertThatThrownBy(() -> processor.process(record(job, noOwner)))
                .isInstanceOf(PoisonMessageException.class);
        assertThat(count("processed_events")).isZero();
        assertThat(count("known_jobs")).isZero();
    }

    @Test
    void aKeyThatDoesNotMatchTheDataIdIsPoison() {
        UUID job = UUID.randomUUID();
        UUID other = UUID.randomUUID();

        assertThatThrownBy(() -> processor.process(record(other,
                envelope(UUID.randomUUID(), "job.created", job, UUID.randomUUID(), "open"))))
                .isInstanceOf(PoisonMessageException.class);
        assertThat(count("known_jobs")).isZero();
    }

    @Test
    void aFailingKnownJobsWriteRollsBackTheProcessedEventRow() throws Exception {
        UUID job = UUID.randomUUID();
        jdbc.sql("CREATE OR REPLACE FUNCTION fail_known_jobs() RETURNS trigger AS $$ BEGIN "
                + "RAISE EXCEPTION 'known_jobs unavailable'; END $$ LANGUAGE plpgsql").update();
        jdbc.sql("CREATE TRIGGER fail_known_jobs BEFORE INSERT ON known_jobs FOR EACH ROW "
                + "EXECUTE FUNCTION fail_known_jobs()").update();
        try {
            assertThatThrownBy(() -> processor.process(record(job,
                    envelope(UUID.randomUUID(), "job.created", job, UUID.randomUUID(), "open"))))
                    .isInstanceOf(DataAccessException.class).hasMessageContaining("known_jobs unavailable");
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS fail_known_jobs ON known_jobs").update();
            jdbc.sql("DROP FUNCTION IF EXISTS fail_known_jobs()").update();
        }
        assertThat(count("processed_events")).isZero();
        assertThat(count("known_jobs")).isZero();
    }

    @Test
    void closedForAnUnseenJobInsertsItClosedWithTheOwnerFromTheData() {
        UUID job = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        processor.process(record(job, envelope(UUID.randomUUID(), "job.closed", job, owner, "closed")));

        assertThat(knownStatus(job)).isEqualTo("closed");
        assertThat(knownOwner(job)).isEqualTo(owner);
    }

    private String knownStatus(UUID job) {
        return jdbc.sql("SELECT status FROM known_jobs WHERE job_id = :job").param("job", job)
                .query(String.class).single();
    }

    private OffsetDateTime updatedAt(UUID job) {
        return jdbc.sql("SELECT updated_at FROM known_jobs WHERE job_id = :job").param("job", job)
                .query(OffsetDateTime.class).single();
    }

    private UUID knownOwner(UUID job) {
        return jdbc.sql("SELECT owner_id FROM known_jobs WHERE job_id = :job").param("job", job)
                .query(UUID.class).single();
    }

    /** A record of jobs.events keyed by the job id (the aggregate id), value the UTF-8 JSON envelope. */
    private static ConsumerRecord<String, byte[]> record(UUID key, ObjectNode envelope) {
        return new ConsumerRecord<>("jobs.events", 0, 0L, key.toString(),
                JSON.writeValueAsBytes(envelope));
    }

    /** The envelope of service-contract section 1 with the Jobs snapshot as data. */
    private ObjectNode envelope(UUID eventId, String type, UUID job, UUID owner, String status) {
        ObjectNode data = JSON.createObjectNode();
        data.put("id", job.toString());
        data.put("owner_id", owner.toString());
        data.put("title", "t");
        data.put("status", status);
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("id", eventId.toString());
        envelope.put("type", type);
        envelope.put("version", 1);
        envelope.put("occurred_at", Instant.parse("2026-11-25T10:00:00Z").toString());
        envelope.putNull("trace_id");
        envelope.set("data", data);
        return envelope;
    }
}
