package jobboard.applications.applications;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.UUID;

/** One application as the API and the outbox envelope show it. Timestamps serialize as UTC ISO-8601 with Z. */
public record ApplicationRecord(
        UUID id,
        @JsonProperty("job_id") UUID jobId,
        @JsonProperty("candidate_id") UUID candidateId,
        @JsonProperty("recruiter_id") UUID recruiterId,
        String status,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("updated_at") Instant updatedAt) {
}
