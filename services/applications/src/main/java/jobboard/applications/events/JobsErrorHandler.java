package jobboard.applications.events;

import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.ErrorHandlingUtils;
import org.springframework.util.backoff.BackOff;

/**
 * The jobs.events error handler. It exposes the retry classification it applies, so the dead-letter headers
 * (x-attempts) are computed from the same decision that retried the record.
 */
class JobsErrorHandler extends DefaultErrorHandler {

    private final int maxRetries;

    /** The record back-off is the one the handler uses for every failure that is not an infrastructure outage. */
    JobsErrorHandler(DeadLetterPublishingRecoverer recoverer, BackOff recordBackOff, int maxRetries) {
        super(recoverer, recordBackOff);
        this.maxRetries = maxRetries;
    }

    /**
     * True when the handler retries the failure. The handler's matcher is an allow-list: it matches the retryable
     * failures and not the fatal defaults (ClassCastException, MessageConversionException...) or PoisonMessageException.
     */
    boolean retries(Exception failure) {
        return getExceptionMatcher().match(ErrorHandlingUtils.unwrapIfNeeded(failure));
    }

    /** One attempt for a failure that is not retried; the retries plus the first attempt for one that is. */
    int attemptsFor(Exception failure) {
        return retries(failure) ? maxRetries + 1 : 1;
    }
}
