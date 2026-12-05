package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jobboard.applications.config.JwtKeyLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JwtKeyLoaderTest {

    @TempDir
    Path dir;

    @Test
    void loadsRsa2048SpkiPem() throws Exception {
        RSAPublicKey key = JwtKeyLoader.load(TestKeys.PUBLIC_PEM_FILE);
        assertThat(key.getModulus().bitLength()).isEqualTo(2048);
    }

    @Test
    void rejectsRsaBelow2048Bits() throws Exception {
        String pem = TestKeys.pem("PUBLIC KEY", TestKeys.rsa(1024).getPublic().getEncoded());
        assertRejected(pem, "at least 2048 bits");
    }

    @Test
    void rejectsEcKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        String pem = TestKeys.pem("PUBLIC KEY", generator.generateKeyPair().getPublic().getEncoded());
        assertRejected(pem, "not a valid RSA");
    }

    @Test
    void rejectsPkcs1PublicKey() {
        String pem = TestKeys.pem("RSA PUBLIC KEY", TestKeys.KEYS.getPublic().getEncoded());
        assertRejected(pem, "PEM X.509 SPKI");
    }

    @Test
    void rejectsPrivateKeyPem() {
        String pem = TestKeys.pem("PRIVATE KEY", TestKeys.KEYS.getPrivate().getEncoded());
        assertRejected(pem, "PEM X.509 SPKI");
    }

    @Test
    void rejectsGarbage() {
        assertRejected("this is not a key at all", "PEM X.509 SPKI");
    }

    @Test
    void rejectsInvalidBase64WithoutEchoingIt() {
        String pem = "-----BEGIN PUBLIC KEY-----\n@@@not-base64@@@\n-----END PUBLIC KEY-----\n";
        assertRejected(pem, "not valid base64");
    }

    @Test
    void unreadableFileGivesFixedMessage() {
        assertThatThrownBy(() -> JwtKeyLoader.load(dir.resolve("missing.pem")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JWT public key file is unreadable");
    }

    private void assertRejected(String pem, String messagePart) {
        String base64 = Base64.getEncoder().encodeToString(TestKeys.KEYS.getPublic().getEncoded()).substring(0, 20);
        assertThatThrownBy(() -> JwtKeyLoader.parse(pem))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(messagePart)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(base64));
    }
}
