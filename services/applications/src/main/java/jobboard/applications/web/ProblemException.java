package jobboard.applications.web;

import org.springframework.http.HttpStatus;

/** An error answer with a fixed status and detail text. The detail never echoes input. */
public class ProblemException extends RuntimeException {

    private final HttpStatus status;

    public ProblemException(HttpStatus status, String detail) {
        super(detail);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
