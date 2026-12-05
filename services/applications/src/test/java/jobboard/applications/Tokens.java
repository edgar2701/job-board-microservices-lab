package jobboard.applications;

import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.json.JsonMapper;

/** Builds JWTs for tests, including the broken ones of Review Focus 5. Every token is compact JWS text. */
public final class Tokens {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<String, Object> RS256 = Map.of("alg", "RS256", "typ", "JWT");

    private Tokens() {
    }

    /** A token the service must accept: issuer, audience, exp in one hour, the given sub and role. */
    public static String valid(String sub, String role) {
        return rs256(claims(sub, role), TestKeys.KEYS.getPrivate());
    }

    public static Map<String, Object> claims(String sub, String role) {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = new HashMap<>();
        claims.put("iss", "job-board-auth");
        claims.put("aud", "job-board");
        claims.put("sub", sub);
        claims.put("role", role);
        claims.put("iat", now);
        claims.put("exp", now + 3600);
        claims.put("jti", UUID.randomUUID().toString());
        return claims;
    }

    public static String rs256(Map<String, Object> claims, PrivateKey key) {
        try {
            String signingInput = encode(RS256) + "." + encode(claims);
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key);
            signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + encode(signature.sign());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** alg none: the header says none and the signature segment is empty. */
    public static String algNone(Map<String, Object> claims) {
        return encode(Map.of("alg", "none", "typ", "JWT")) + "." + encode(claims) + ".";
    }

    /** HS256 keyed with the public key bytes, the classic algorithm-confusion attack. */
    public static String hs256WithPublicKey(Map<String, Object> claims) {
        try {
            String signingInput = encode(Map.of("alg", "HS256", "typ", "JWT")) + "." + encode(claims);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(TestKeys.PUBLIC_PEM.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            return signingInput + "." + encode(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Replaces the whole signature segment with bytes of the same length, keeping header and claims. */
    public static String tampered(String token) {
        int last = token.lastIndexOf('.');
        return token.substring(0, last + 1) + encode(new byte[256]);
    }

    private static String encode(Object value) {
        try {
            return encode(JSON.writeValueAsBytes(value));
        } catch (RuntimeException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String encode(byte[] bytes) {
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
