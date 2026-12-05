package jobboard.applications.applications;

import jobboard.applications.web.ProblemException;
import org.springframework.http.HttpStatus;

public class NotFoundException extends ProblemException {
    public NotFoundException(String detail) {
        super(HttpStatus.NOT_FOUND, detail);
    }
}
