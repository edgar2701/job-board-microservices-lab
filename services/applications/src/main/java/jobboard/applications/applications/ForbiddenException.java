package jobboard.applications.applications;

import jobboard.applications.web.ProblemException;
import org.springframework.http.HttpStatus;

public class ForbiddenException extends ProblemException {
    public ForbiddenException(String detail) {
        super(HttpStatus.FORBIDDEN, detail);
    }
}
