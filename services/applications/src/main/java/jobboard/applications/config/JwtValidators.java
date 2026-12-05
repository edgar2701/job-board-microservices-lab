package jobboard.applications.config;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;

/** The token rules of service-contract section 3, on top of the RS256 signature check. */
public final class JwtValidators {

    public static final String ISSUER = "job-board-auth";
    public static final String AUDIENCE = "job-board";
    public static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    private static final Pattern CANONICAL_UUID =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private JwtValidators() {
    }

    public static OAuth2TokenValidator<Jwt> standard() {
        return new DelegatingOAuth2TokenValidator<>(List.of(
                new JwtTimestampValidator(CLOCK_SKEW),
                new JwtIssuerValidator(ISSUER),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                        aud -> aud != null && aud.contains(AUDIENCE)),
                // The stock timestamp validator accepts a missing exp; the contract requires it.
                new JwtClaimValidator<Instant>(JwtClaimNames.EXP, Objects::nonNull),
                new JwtClaimValidator<String>(JwtClaimNames.SUB,
                        sub -> sub != null && CANONICAL_UUID.matcher(sub).matches()),
                new JwtClaimValidator<Object>("role",
                        role -> "candidate".equals(role) || "recruiter".equals(role))));
    }
}
