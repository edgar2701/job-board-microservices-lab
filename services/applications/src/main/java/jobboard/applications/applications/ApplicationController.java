package jobboard.applications.applications;

import com.fasterxml.jackson.annotation.JsonProperty;
import jobboard.applications.config.CurrentUser;
import jobboard.applications.config.Principals;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The five routes. Role gating (403) is in SecurityConfig, so it happens before any body is read; participant checks
 * (404) and state checks (409) are in ApplicationService.
 */
@RestController
public class ApplicationController {

    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 100;
    private static final Pattern CANONICAL_UUID =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern LIMIT = Pattern.compile("[0-9]{1,3}");

    private final ApplicationService service;

    public ApplicationController(ApplicationService service) {
        this.service = service;
    }

    public record ApplyRequest(@JsonProperty("job_id") String jobId) {
    }

    public record DecisionRequest(String decision) {
    }

    @PostMapping(path = "/", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApplicationRecord> apply(@RequestBody ApplyRequest body) {
        CurrentUser me = Principals.current();
        UUID jobId = canonicalId(body.jobId());
        return ResponseEntity.status(201).body(service.apply(me.id(), jobId));
    }

    @GetMapping("/")
    public List<ApplicationRecord> listOwn(@RequestParam(name = "limit", required = false) String limit) {
        CurrentUser me = Principals.current();
        return service.listOwn(me.id(), parseLimit(limit));
    }

    @GetMapping("/{id}")
    public ApplicationRecord get(@PathVariable("id") String id) {
        UUID applicationId = canonicalId(id);
        return service.get(applicationId, Principals.current());
    }

    @PostMapping("/{id}/withdraw")
    public ApplicationRecord withdraw(@PathVariable("id") String id) {
        UUID applicationId = canonicalId(id);
        return service.withdraw(applicationId, Principals.current().id());
    }

    @PostMapping(path = "/{id}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApplicationRecord decide(@PathVariable("id") String id, @RequestBody DecisionRequest body) {
        UUID applicationId = canonicalId(id);
        String decision = body.decision();
        if (!ApplicationStatus.ACCEPTED.equals(decision) && !ApplicationStatus.REJECTED.equals(decision)) {
            throw new BadRequestException("decision must be accepted or rejected");
        }
        return service.decide(applicationId, Principals.current().id(), decision);
    }

    static UUID canonicalId(String text) {
        if (text == null || !CANONICAL_UUID.matcher(text).matches()) {
            throw new BadRequestException("id must be a lowercase canonical UUID");
        }
        return UUID.fromString(text);
    }

    static int parseLimit(String text) {
        if (text == null) {
            return DEFAULT_LIMIT;
        }
        if (!LIMIT.matcher(text).matches()) {
            throw new BadRequestException("limit must be an integer from 1 to 100");
        }
        int limit = Integer.parseInt(text);
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BadRequestException("limit must be an integer from 1 to 100");
        }
        return limit;
    }
}
