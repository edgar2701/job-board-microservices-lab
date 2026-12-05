package jobboard.applications.events;

/**
 * A message that can never be applied: undecodable, an invalid envelope, a newer envelope version or a key that does
 * not match the payload. Never retried; the error handler sends it to the dead-letter topic at once.
 */
public class PoisonMessageException extends RuntimeException {

    public PoisonMessageException(String detail) {
        super(detail);
    }
}
