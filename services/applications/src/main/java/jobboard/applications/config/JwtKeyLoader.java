package jobboard.applications.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Loads the RS256 verification key: X.509 SPKI PEM, RSA of at least 2048 bits. Messages never contain key material. */
public final class JwtKeyLoader {

    static final String BEGIN = "-----BEGIN PUBLIC KEY-----";
    static final String END = "-----END PUBLIC KEY-----";
    static final int MIN_RSA_BITS = 2048;

    private JwtKeyLoader() {
    }

    public static RSAPublicKey load(Path path) {
        String pem;
        try {
            pem = Files.readString(path);
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("JWT public key file is unreadable");
        }
        return parse(pem);
    }

    public static RSAPublicKey parse(String pem) {
        int begin = pem.indexOf(BEGIN);
        int end = pem.indexOf(END);
        if (begin < 0 || end < 0 || end < begin) {
            throw new IllegalArgumentException("JWT public key must be PEM X.509 SPKI (-----BEGIN PUBLIC KEY-----)");
        }
        byte[] der;
        try {
            der = Base64.getMimeDecoder().decode(pem.substring(begin + BEGIN.length(), end));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("JWT public key is not valid base64");
        }
        try {
            var key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
            if (!(key instanceof RSAPublicKey rsa)) {
                throw new IllegalArgumentException("JWT public key is not an RSA key");
            }
            if (rsa.getModulus().bitLength() < MIN_RSA_BITS) {
                throw new IllegalArgumentException("JWT public key must be an RSA key of at least " + MIN_RSA_BITS + " bits");
            }
            return rsa;
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("JWT public key is not a valid RSA X.509 key");
        }
    }
}
