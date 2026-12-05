package jobboard.applications;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

/** Test key material, generated per JVM. The public key is written to a temp PEM file for app.jwt.public-key-file. */
public final class TestKeys {

    public static final KeyPair KEYS = rsa(2048);
    public static final KeyPair OTHER = rsa(2048);
    public static final String PUBLIC_PEM = pem("PUBLIC KEY", KEYS.getPublic().getEncoded());
    public static final Path PUBLIC_PEM_FILE = writePublicPem();

    private TestKeys() {
    }

    public static KeyPair rsa(int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(bits);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    private static Path writePublicPem() {
        try {
            Path path = Files.createTempFile("applications-test-public", ".pem");
            path.toFile().deleteOnExit();
            Files.writeString(path, PUBLIC_PEM);
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
