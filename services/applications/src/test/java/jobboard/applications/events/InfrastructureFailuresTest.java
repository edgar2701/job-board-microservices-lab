package jobboard.applications.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.SocketException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;

/** Which failures are infrastructure outages (retried without end) and which are record problems. */
class InfrastructureFailuresTest {

    @Test
    void infrastructureOutagesAreInfrastructure() {
        assertThat(InfrastructureFailures.isInfrastructure(new QueryTimeoutException("slow"))).isTrue();
        assertThat(InfrastructureFailures.isInfrastructure(new DataAccessResourceFailureException("down"))).isTrue();
        assertThat(InfrastructureFailures.isInfrastructure(new CannotGetJdbcConnectionException("no pool"))).isTrue();
        assertThat(InfrastructureFailures.isInfrastructure(new RecoverableDataAccessException("again"))).isTrue();
        assertThat(InfrastructureFailures.isInfrastructure(new SQLTransientException("transient"))).isTrue();
        assertThat(InfrastructureFailures.isInfrastructure(new SQLRecoverableException("recoverable"))).isTrue();
        assertThat(InfrastructureFailures.isInfrastructure(new ConnectException("refused"))).isTrue();
        assertThat(InfrastructureFailures.isInfrastructure(new SocketException("reset"))).isTrue();
    }

    @Test
    void theCauseChainIsWalked() {
        assertThat(InfrastructureFailures.isInfrastructure(
                new RuntimeException(new CannotGetJdbcConnectionException("no pool")))).isTrue();
        assertThat(InfrastructureFailures.isInfrastructure(
                new IllegalArgumentException(new RuntimeException(new SocketException("reset"))))).isTrue();
    }

    @Test
    void aListenerFailureWrappingAnOutageIsInfrastructure() {
        assertThat(InfrastructureFailures.isInfrastructure(new ListenerExecutionFailedException("listener failed",
                new DataAccessResourceFailureException("down")))).isTrue();
    }

    @Test
    void recordProblemsAreNotInfrastructure() {
        assertThat(InfrastructureFailures.isInfrastructure(new PoisonMessageException("junk"))).isFalse();
        assertThat(InfrastructureFailures.isInfrastructure(new DuplicateKeyException("23505"))).isFalse();
        assertThat(InfrastructureFailures.isInfrastructure(new DataIntegrityViolationException("check"))).isFalse();
        assertThat(InfrastructureFailures.isInfrastructure(new IllegalStateException("bad state"))).isFalse();
        assertThat(InfrastructureFailures.isInfrastructure(new RuntimeException("plain"))).isFalse();
    }

    @Test
    void aListenerFailureWrappingARecordProblemIsNotInfrastructure() {
        assertThat(InfrastructureFailures.isInfrastructure(new ListenerExecutionFailedException("listener failed",
                new PoisonMessageException("junk")))).isFalse();
        assertThat(InfrastructureFailures.isInfrastructure(new ListenerExecutionFailedException("listener failed",
                new IllegalStateException("bad state")))).isFalse();
    }

}
