package jobboard.applications.applications;

import jobboard.applications.web.ProblemException;
import org.springframework.http.HttpStatus;

public class BadRequestException extends ProblemException {
    public BadRequestException(String detail) {
        super(HttpStatus.BAD_REQUEST, detail);
    }
}
