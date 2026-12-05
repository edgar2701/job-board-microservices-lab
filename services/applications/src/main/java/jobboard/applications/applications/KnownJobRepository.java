package jobboard.applications.applications;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class KnownJobRepository {

    private final JdbcClient jdbc;

    public KnownJobRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<KnownJob> find(UUID jobId) {
        return jdbc.sql("SELECT job_id, owner_id, status FROM known_jobs WHERE job_id = :job")
                .param("job", jobId)
                .query((rs, n) -> new KnownJob(rs.getObject("job_id", UUID.class),
                        rs.getObject("owner_id", UUID.class), rs.getString("status")))
                .optional();
    }
}
