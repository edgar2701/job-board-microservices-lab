package jobboard.applications.events;

import java.net.ConnectException;
import java.net.SocketException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

/**
 * Which failures are an infrastructure outage (the database or the network is unavailable) rather than a problem with
 * the record. An outage is retried without end and never reaches the dead-letter topic; anything else is a record
 * failure. The whole cause chain is walked, so a wrapped outage is still an outage.
 */
public final class InfrastructureFailures {

    private static final List<Class<? extends Throwable>> OUTAGES = List.of(
            TransientDataAccessException.class,
            DataAccessResourceFailureException.class,
            CannotGetJdbcConnectionException.class,
            RecoverableDataAccessException.class,
            SQLTransientException.class,
            SQLRecoverableException.class,
            ConnectException.class,
            SocketException.class);

    private InfrastructureFailures() {
    }

    public static boolean isInfrastructure(Throwable failure) {
        for (Throwable cur : causeChain(failure)) {
            for (Class<? extends Throwable> outage : OUTAGES) {
                if (outage.isInstance(cur)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The throwable and its causes, each once; a cycle in the chain ends the walk. */
    private static List<Throwable> causeChain(Throwable failure) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable cur = failure; cur != null && !chain.contains(cur); cur = cur.getCause()) {
            chain.add(cur);
        }
        return chain;
    }
}
