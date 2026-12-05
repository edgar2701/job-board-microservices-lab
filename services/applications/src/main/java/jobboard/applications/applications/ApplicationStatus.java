package jobboard.applications.applications;

/** The state machine: submitted -> accepted | rejected | withdrawn, nothing else. */
public final class ApplicationStatus {

    public static final String SUBMITTED = "submitted";
    public static final String ACCEPTED = "accepted";
    public static final String REJECTED = "rejected";
    public static final String WITHDRAWN = "withdrawn";

    private ApplicationStatus() {
    }
}
