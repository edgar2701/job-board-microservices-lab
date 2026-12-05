package jobboard.applications.applications;

import jobboard.applications.web.ProblemException;
import org.springframework.http.HttpStatus;

public class ConflictException extends ProblemException {
    public ConflictException(String detail) {
        super(HttpStatus.CONFLICT, detail);
    }
}
