package jobboard.applications;

import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Base for tests that touch the schema: empty tables before each test, and seeding helpers for known_jobs. */
@Tag("integration")
public abstract class DbTest extends AbstractAppTest {

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected DataSource dataSource;

    @BeforeEach
    void emptyTables() {
        jdbc.sql("TRUNCATE outbox, processed_events, applications, known_jobs").update();
    }

    /** A job the replica knows as open or closed, owned by the given recruiter. Returns the job id. */
    protected UUID seedJob(UUID owner, String status) {
        UUID jobId = UUID.randomUUID();
        jdbc.sql("INSERT INTO known_jobs (job_id, owner_id, status) VALUES (:job, :owner, :status)")
                .param("job", jobId).param("owner", owner).param("status", status).update();
        return jobId;
    }

    protected long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    protected long applicationCount(UUID jobId, UUID candidateId) {
        return jdbc.sql("SELECT count(*) FROM applications WHERE job_id = :job AND candidate_id = :cand")
                .param("job", jobId).param("cand", candidateId).query(Long.class).single();
    }

    protected UUID applicationId(UUID jobId, UUID candidateId) {
        return jdbc.sql("SELECT id FROM applications WHERE job_id = :job AND candidate_id = :cand")
                .param("job", jobId).param("cand", candidateId).query(UUID.class).single();
    }

    protected String statusOf(UUID applicationId) {
        return jdbc.sql("SELECT status FROM applications WHERE id = :id")
                .param("id", applicationId).query(String.class).single();
    }

    /** Waits until at least {@code waiters} sessions of this database wait on a lock (forced overlap). */
    protected void awaitLockWaiters(int waiters) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (lockWaiters() < waiters) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("no session waited on a lock within 10 s");
            }
            Thread.sleep(20);
        }
    }

    private long lockWaiters() {
        return jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                        + "AND wait_event_type = 'Lock'")
                .query(Long.class).single();
    }
}
