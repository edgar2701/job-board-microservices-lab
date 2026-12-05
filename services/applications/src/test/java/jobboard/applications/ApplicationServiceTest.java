package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import jobboard.applications.applications.ApplicationRecord;
import jobboard.applications.applications.ApplicationService;
import jobboard.applications.applications.ConflictException;
import jobboard.applications.applications.NotFoundException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** State machine, outbox rows and races, checked against Postgres through the service (no HTTP). */
@Tag("integration")
class ApplicationServiceTest extends DbTest {

    static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    static final String SPAN_ID = "b7ad6b7169203331";

    @Autowired
    ApplicationService service;

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void applyWritesOneSubmittedRowWithTheEnvelopeAndTheRecruiterFromTheJob() throws Exception {
        UUID recruiter = UUID.randomUUID();
        UUID candidate = UUID.randomUUID();
        UUID job = seedJob(recruiter, "open");

        ApplicationRecord app = service.apply(candidate, job);

        assertThat(app.status()).isEqualTo("submitted");
        assertThat(app.recruiterId()).isEqualTo(recruiter);
        assertThat(count("outbox")).isEqualTo(1);
        var row = jdbc.sql("SELECT id, aggregate_id, type, payload::text AS payload, traceparent FROM outbox")
                .query((rs, n) -> new Object[] {rs.getObject("id", UUID.class), rs.getObject("aggregate_id", UUID.class),
                        rs.getString("type"), rs.getString("payload"), rs.getString("traceparent")})
                .single();
        assertThat(row[1]).isEqualTo(app.id());
        assertThat(row[2]).isEqualTo("application.submitted");
        assertThat(row[4]).isNull();
        JsonNode envelope = json.readTree((String) row[3]);
        assertThat(envelope.get("id").asText()).isEqualTo(row[0].toString());
        assertThat(envelope.get("type").asText()).isEqualTo("application.submitted");
        assertThat(envelope.get("version").asInt()).isEqualTo(1);
        assertThat(envelope.get("occurred_at").asText()).endsWith("Z");
        assertThat(envelope.get("trace_id").isNull()).isTrue();
        assertThat(envelope.get("data").get("id").asText()).isEqualTo(app.id().toString());
        assertThat(envelope.get("data").get("status").asText()).isEqualTo("submitted");
        assertThat(envelope.get("data").get("recruiter_id").asText()).isEqualTo(recruiter.toString());
        assertThat(envelope.get("data").get("created_at").asText()).endsWith("Z");
    }

    @Test
    void activeSpanFillsTheTraceFieldsOfTheRowAndTheEnvelope() throws Exception {
        UUID job = seedJob(UUID.randomUUID(), "open");
        Span span = Span.wrap(SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault()));
        try (Scope ignored = span.makeCurrent()) {
            service.apply(UUID.randomUUID(), job);
        }

        String traceparent = jdbc.sql("SELECT traceparent FROM outbox").query(String.class).single();
        assertThat(traceparent).isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");
        String payload = jdbc.sql("SELECT payload::text FROM outbox").query(String.class).single();
        assertThat(json.readTree(payload).get("trace_id").asText()).isEqualTo(TRACE_ID);
    }

    @Test
    void repeatedDecisionIsIdempotentAndWritesNoSecondEvent() {
        UUID recruiter = UUID.randomUUID();
        UUID candidate = UUID.randomUUID();
        UUID job = seedJob(recruiter, "open");
        ApplicationRecord app = service.apply(candidate, job);

        service.decide(app.id(), recruiter, "accepted");
        ApplicationRecord again = service.decide(app.id(), recruiter, "accepted");

        assertThat(again.status()).isEqualTo("accepted");
        assertThat(count("outbox")).isEqualTo(2);
        assertThat(types()).containsExactly("application.submitted", "application.accepted");
    }

    @Test
    void repeatedWithdrawIsIdempotent() {
        UUID candidate = UUID.randomUUID();
        UUID job = seedJob(UUID.randomUUID(), "open");
        ApplicationRecord app = service.apply(candidate, job);

        service.withdraw(app.id(), candidate);
        service.withdraw(app.id(), candidate);

        assertThat(types()).containsExactly("application.submitted", "application.withdrawn");
    }

    @Test
    void conflictingTransitionsFromATerminalStateAre409AndWriteNothing() {
        UUID recruiter = UUID.randomUUID();
        UUID candidate = UUID.randomUUID();
        UUID job = seedJob(recruiter, "open");
        ApplicationRecord app = service.apply(candidate, job);
        service.decide(app.id(), recruiter, "rejected");

        assertThatThrownBy(() -> service.decide(app.id(), recruiter, "accepted")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> service.withdraw(app.id(), candidate)).isInstanceOf(ConflictException.class);
        assertThat(statusOf(app.id())).isEqualTo("rejected");
        assertThat(types()).containsExactly("application.submitted", "application.rejected");
    }

    @Test
    void missingApplicationIsNotFound() {
        assertThatThrownBy(() -> service.withdraw(UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void failingOutboxInsertLeavesNoApplicationBehind() throws Exception {
        UUID job = seedJob(UUID.randomUUID(), "open");
        UUID candidate = UUID.randomUUID();
        jdbc.sql("CREATE OR REPLACE FUNCTION fail_outbox() RETURNS trigger AS $$ BEGIN "
                + "RAISE EXCEPTION 'outbox unavailable'; END $$ LANGUAGE plpgsql").update();
        jdbc.sql("CREATE TRIGGER fail_outbox BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION fail_outbox()").update();
        try {
            assertThatThrownBy(() -> service.apply(candidate, job)).isInstanceOf(DataAccessException.class);
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS fail_outbox ON outbox").update();
            jdbc.sql("DROP FUNCTION IF EXISTS fail_outbox()").update();
        }
        assertThat(applicationCount(job, candidate)).isZero();
        assertThat(count("outbox")).isZero();
    }

    /**
     * Forced overlap: an uncommitted insert of the same (job, candidate) on another connection makes the service insert
     * wait on the unique index. When the holder commits, the service gets SQLSTATE 23505 and must answer ConflictException.
     */
    @Test
    void twoConcurrentAppliesGiveOneWinnerAndOne409Over20Rounds() throws Exception {
        UUID job = seedJob(UUID.randomUUID(), "open");
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            for (int round = 0; round < 20; round++) {
                UUID candidate = UUID.randomUUID();
                try (Connection held = dataSource.getConnection()) {
                    held.setAutoCommit(false);
                    try (PreparedStatement insert = held.prepareStatement(
                            "INSERT INTO applications (id, job_id, candidate_id, recruiter_id, status) "
                                    + "VALUES (?, ?, ?, ?, 'submitted')")) {
                        insert.setObject(1, UUID.randomUUID());
                        insert.setObject(2, job);
                        insert.setObject(3, candidate);
                        insert.setObject(4, UUID.randomUUID());
                        insert.executeUpdate();
                    }
                    Future<ApplicationRecord> racing = pool.submit(() -> service.apply(candidate, job));
                    awaitLockWaiters(1);
                    held.commit();
                    assertThatThrownBy(racing::get).hasCauseInstanceOf(ConflictException.class);
                }
                assertThat(applicationCount(job, candidate)).isEqualTo(1);
            }
            assertThat(count("outbox")).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Forced overlap of a decision and a withdrawal: both block on the application row lock held by another session.
     * Releasing the lock lets exactly one of them win; the other sees the terminal state and gets 409.
     */
    @Test
    void concurrentDecisionAndWithdrawHaveExactlyOneWinnerOver20Rounds() throws Exception {
        UUID recruiter = UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 20; round++) {
                UUID candidate = UUID.randomUUID();
                UUID job = seedJob(recruiter, "open");
                ApplicationRecord app = service.apply(candidate, job);
                try (Connection holder = dataSource.getConnection()) {
                    holder.setAutoCommit(false);
                    try (PreparedStatement lock = holder.prepareStatement(
                            "SELECT id FROM applications WHERE id = ? FOR UPDATE")) {
                        lock.setObject(1, app.id());
                        lock.executeQuery().close();
                    }
                    Future<ApplicationRecord> decision = pool.submit(() -> service.decide(app.id(), recruiter, "accepted"));
                    Future<ApplicationRecord> withdrawal = pool.submit(() -> service.withdraw(app.id(), candidate));
                    awaitLockWaiters(2);
                    holder.commit();
                    List<Object> outcomes = new ArrayList<>();
                    outcomes.add(outcome(decision));
                    outcomes.add(outcome(withdrawal));
                    assertThat(outcomes).containsExactlyInAnyOrder("ok", "conflict");
                }
                String status = statusOf(app.id());
                assertThat(status).isIn("accepted", "withdrawn");
                assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE aggregate_id = :id AND type <> 'application.submitted'")
                        .param("id", app.id()).query(Long.class).single()).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private String outcome(Future<ApplicationRecord> future) throws Exception {
        try {
            future.get(20, TimeUnit.SECONDS);
            return "ok";
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof ConflictException) {
                return "conflict";
            }
            throw e;
        }
    }

    private List<String> types() {
        return jdbc.sql("SELECT type FROM outbox ORDER BY seq").query(String.class).list();
    }
}
