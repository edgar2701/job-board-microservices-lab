package jobboard.applications.applications;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Plain SQL with named parameters only. Callers provide the transaction. */
@Repository
public class ApplicationRepository {

    private static final String COLUMNS = "id, job_id, candidate_id, recruiter_id, status, created_at, updated_at";

    private static final RowMapper<ApplicationRecord> ROW = (rs, n) -> new ApplicationRecord(
            rs.getObject("id", UUID.class),
            rs.getObject("job_id", UUID.class),
            rs.getObject("candidate_id", UUID.class),
            rs.getObject("recruiter_id", UUID.class),
            rs.getString("status"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant());

    private final JdbcClient jdbc;

    public ApplicationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public ApplicationRecord insert(UUID id, UUID jobId, UUID candidateId, UUID recruiterId) {
        return jdbc.sql("INSERT INTO applications (id, job_id, candidate_id, recruiter_id, status) "
                        + "VALUES (:id, :job, :candidate, :recruiter, :status) RETURNING " + COLUMNS)
                .param("id", id).param("job", jobId).param("candidate", candidateId)
                .param("recruiter", recruiterId).param("status", ApplicationStatus.SUBMITTED)
                .query(ROW).single();
    }

    public Optional<ApplicationRecord> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM applications WHERE id = :id")
                .param("id", id).query(ROW).optional();
    }

    /** Takes the row lock for the rest of the transaction: transitions on one application are serialized. */
    public Optional<ApplicationRecord> findByIdForUpdate(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM applications WHERE id = :id FOR UPDATE")
                .param("id", id).query(ROW).optional();
    }

    public List<ApplicationRecord> listByCandidate(UUID candidateId, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM applications WHERE candidate_id = :candidate "
                        + "ORDER BY created_at DESC, id DESC LIMIT :limit")
                .param("candidate", candidateId).param("limit", limit)
                .query(ROW).list();
    }

    public ApplicationRecord updateStatus(UUID id, String status) {
        return jdbc.sql("UPDATE applications SET status = :status, updated_at = clock_timestamp() "
                        + "WHERE id = :id RETURNING " + COLUMNS)
                .param("status", status).param("id", id)
                .query(ROW).single();
    }
}
