package jobboard.applications.applications;

import java.util.UUID;

/** The local replica of a job: who owns it and whether it accepts applications. Filled from jobs.events. */
public record KnownJob(UUID jobId, UUID ownerId, String status) {

    public static final String OPEN = "open";
    public static final String CLOSED = "closed";

    public boolean isOpen() {
        return OPEN.equals(status);
    }
}
