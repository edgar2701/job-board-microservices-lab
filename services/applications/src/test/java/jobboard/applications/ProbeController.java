package jobboard.applications;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Test-only stub routes for the security chain and the body limit. */
@RestController
@RequestMapping("/probe")
public class ProbeController {

    @GetMapping("/any")
    public String any() {
        return "ok";
    }

    @GetMapping("/candidate")
    @PreAuthorize("hasRole('CANDIDATE')")
    public String candidate() {
        return "ok";
    }

    @GetMapping("/recruiter")
    @PreAuthorize("hasRole('RECRUITER')")
    public String recruiter() {
        return "ok";
    }

    @PostMapping("/echo")
    public String echo(@RequestBody String body) {
        return "ok";
    }

    /** A JSON route, so trailing tokens after a JSON body are decoded (and must be rejected). */
    @PostMapping("/json")
    public String json(@RequestBody java.util.Map<String, Object> body) {
        return "ok";
    }
}
