package jobboard.applications.config;

import java.util.UUID;

/** The authenticated caller: id from the verified sub claim, role from the verified role claim. */
public record CurrentUser(UUID id, String role) {
}
