package jobboard.applications.applications;

import java.util.List;
import java.util.UUID;
import jobboard.applications.config.CurrentUser;
import jobboard.applications.events.OutboxWriter;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applications and their transitions. Every write runs in one transaction with its outbox row. Transitions lock the
 * application row first, so a decision and a withdrawal on the same application have exactly one winner.
 */
@Service
public class ApplicationService {

    static final String UNIQUE_VIOLATION = "23505";
    static final String ROLE_CANDIDATE = "candidate";
    static final String ROLE_RECRUITER = "recruiter";

    private final ApplicationRepository applications;
    private final KnownJobRepository knownJobs;
    private final OutboxWriter outbox;

    public ApplicationService(ApplicationRepository applications, KnownJobRepository knownJobs, OutboxWriter outbox) {
        this.applications = applications;
        this.knownJobs = knownJobs;
        this.outbox = outbox;
    }

    /**
     * The recruiter is copied from the replica of the job. A duplicate (job, candidate) is 409: the unique violation is
     * turned into ConflictException inside the method, so the transaction rolls back before the exception leaves it.
     */
    @Transactional
    public ApplicationRecord apply(UUID candidateId, UUID jobId) {
        KnownJob job = knownJobs.find(jobId).orElseThrow(() -> new NotFoundException("job not found"));
        if (!job.isOpen()) {
            throw new ConflictException("job closed");
        }
        ApplicationRecord app;
        try {
            app = applications.insert(UUID.randomUUID(), jobId, candidateId, job.ownerId());
        } catch (DataAccessException e) {
            if (isUniqueViolation(e)) {
                throw new ConflictException("already applied to this job");
            }
            throw e;
        }
        outbox.insert(app.id(), "application.submitted", app);
        return app;
    }

    /** Visible to the applicant (candidate role) and to the job's recruiter; anyone else gets 404. */
    @Transactional(readOnly = true)
    public ApplicationRecord get(UUID id, CurrentUser caller) {
        ApplicationRecord app = applications.findById(id).orElseThrow(() -> new NotFoundException("application not found"));
        boolean applicant = ROLE_CANDIDATE.equals(caller.role()) && app.candidateId().equals(caller.id());
        boolean recruiter = ROLE_RECRUITER.equals(caller.role()) && app.recruiterId().equals(caller.id());
        if (!applicant && !recruiter) {
            throw new NotFoundException("application not found");
        }
        return app;
    }

    @Transactional(readOnly = true)
    public List<ApplicationRecord> listOwn(UUID candidateId, int limit) {
        return applications.listByCandidate(candidateId, limit);
    }

    @Transactional
    public ApplicationRecord withdraw(UUID id, UUID candidateId) {
        ApplicationRecord app = lockForUpdate(id);
        if (!app.candidateId().equals(candidateId)) {
            throw new NotFoundException("application not found");
        }
        if (ApplicationStatus.WITHDRAWN.equals(app.status())) {
            return app;
        }
        if (!ApplicationStatus.SUBMITTED.equals(app.status())) {
            throw new ConflictException("application is already " + app.status());
        }
        ApplicationRecord updated = applications.updateStatus(id, ApplicationStatus.WITHDRAWN);
        outbox.insert(id, "application.withdrawn", updated);
        return updated;
    }

    /** decision is "accepted" or "rejected" (validated by the controller). */
    @Transactional
    public ApplicationRecord decide(UUID id, UUID recruiterId, String decision) {
        ApplicationRecord app = lockForUpdate(id);
        if (!app.recruiterId().equals(recruiterId)) {
            throw new NotFoundException("application not found");
        }
        if (decision.equals(app.status())) {
            return app;
        }
        if (!ApplicationStatus.SUBMITTED.equals(app.status())) {
            throw new ConflictException("application is already " + app.status());
        }
        ApplicationRecord updated = applications.updateStatus(id, decision);
        outbox.insert(id, "application." + decision, updated);
        return updated;
    }

    private ApplicationRecord lockForUpdate(UUID id) {
        return applications.findByIdForUpdate(id).orElseThrow(() -> new NotFoundException("application not found"));
    }

    private static boolean isUniqueViolation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql && UNIQUE_VIOLATION.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
