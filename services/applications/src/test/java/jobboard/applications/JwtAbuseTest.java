package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

/** Review Focus 5: the token abuse list is 401 problem+json with WWW-Authenticate; role gating is 403 problem+json. */
@AutoConfigureMockMvc
@Tag("integration")
class JwtAbuseTest extends AbstractAppTest {

    static final String SUB = "0f8fad5b-d9cb-469f-a165-70867728950e";

    @Autowired
    MockMvc mvc;

    @Test
    void validCandidateTokenReachesTheStub() throws Exception {
        mvc.perform(get("/probe/any").header("Authorization", "Bearer " + Tokens.valid(SUB, "candidate")))
                .andExpect(status().isOk());
    }

    @Test
    void leewayAcceptsAnExpiryTenSecondsAgo() throws Exception {
        Map<String, Object> claims = Tokens.claims(SUB, "candidate");
        claims.put("iat", Instant.now().getEpochSecond() - 3600);
        claims.put("exp", Instant.now().getEpochSecond() - 10);
        mvc.perform(get("/probe/any").header("Authorization", "Bearer " + Tokens.rs256(claims, TestKeys.KEYS.getPrivate())))
                .andExpect(status().isOk());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("abuse")
    void abusiveTokensAre401ProblemJson(String name, String authorization) throws Exception {
        var request = get("/probe/any");
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        mvc.perform(request)
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.title").value("Unauthorized"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("eyJ"))));
    }

    @Test
    void candidateTokenOnRecruiterRouteIs403ProblemJson() throws Exception {
        mvc.perform(get("/probe/recruiter").header("Authorization", "Bearer " + Tokens.valid(SUB, "candidate")))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void recruiterTokenOnCandidateRouteIs403ProblemJson() throws Exception {
        mvc.perform(get("/probe/candidate").header("Authorization", "Bearer " + Tokens.valid(SUB, "recruiter")))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    static Stream<Arguments> abuse() {
        String sub = SUB;
        Stream.Builder<Arguments> cases = Stream.builder();
        cases.add(Arguments.of("no Authorization header", null));
        cases.add(Arguments.of("Basic scheme", "Basic dXNlcjpwYXNz"));
        cases.add(Arguments.of("garbage token", "Bearer abc.def.ghi"));
        cases.add(Arguments.of("expired", "Bearer " + Tokens.rs256(with(sub, c -> c.put("exp", now() - 3600)), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("wrong iss", "Bearer " + Tokens.rs256(with(sub, c -> c.put("iss", "someone-else")), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("wrong aud", "Bearer " + Tokens.rs256(with(sub, c -> c.put("aud", "other-service")), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("other key", "Bearer " + Tokens.rs256(Tokens.claims(sub, "candidate"), TestKeys.OTHER.getPrivate())));
        cases.add(Arguments.of("alg none", "Bearer " + Tokens.algNone(Tokens.claims(sub, "candidate"))));
        cases.add(Arguments.of("HS256 with the public key", "Bearer " + Tokens.hs256WithPublicKey(Tokens.claims(sub, "candidate"))));
        cases.add(Arguments.of("missing exp", "Bearer " + Tokens.rs256(with(sub, c -> c.remove("exp")), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("future nbf", "Bearer " + Tokens.rs256(with(sub, c -> c.put("nbf", now() + 3600)), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("uppercase sub", "Bearer " + Tokens.rs256(with(sub.toUpperCase(), c -> { }), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("lenient 1-1-1-1-1 sub", "Bearer " + Tokens.rs256(with("1-1-1-1-1", c -> { }), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("missing sub", "Bearer " + Tokens.rs256(with(sub, c -> c.remove("sub")), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("missing role", "Bearer " + Tokens.rs256(with(sub, c -> c.remove("role")), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("numeric role", "Bearer " + Tokens.rs256(with(sub, c -> c.put("role", 1)), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("array role", "Bearer " + Tokens.rs256(with(sub, c -> c.put("role", java.util.List.of("candidate"))), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("unknown role", "Bearer " + Tokens.rs256(with(sub, c -> c.put("role", "admin")), TestKeys.KEYS.getPrivate())));
        cases.add(Arguments.of("tampered signature", "Bearer " + Tokens.tampered(Tokens.valid(sub, "candidate"))));
        return cases.build();
    }

    private static Map<String, Object> with(String sub, java.util.function.Consumer<Map<String, Object>> change) {
        Map<String, Object> claims = new HashMap<>(Tokens.claims(sub, "candidate"));
        change.accept(claims);
        return claims;
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }
}
