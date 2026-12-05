package jobboard.applications.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;

/** 401 and 403 answers of the security chain: problem+json, and WWW-Authenticate: Bearer on every 401. */
public final class SecurityHandlers {

    public static final AuthenticationEntryPoint ENTRY_POINT = SecurityHandlers::unauthorized;
    public static final AccessDeniedHandler ACCESS_DENIED = SecurityHandlers::forbidden;

    private SecurityHandlers() {
    }

    private static void unauthorized(HttpServletRequest request, HttpServletResponse response,
            org.springframework.security.core.AuthenticationException ex) throws IOException {
        response.setHeader("WWW-Authenticate", "Bearer");
        Problems.write(response, 401, "Unauthorized", "a valid bearer token is required");
    }

    private static void forbidden(HttpServletRequest request, HttpServletResponse response,
            AccessDeniedException ex) throws IOException {
        Problems.write(response, 403, "Forbidden", "the caller may not perform this action");
    }
}
