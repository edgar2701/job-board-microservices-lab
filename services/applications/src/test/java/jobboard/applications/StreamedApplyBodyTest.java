package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * A chunked body on POST / (no Content-Length) is counted while it is read: exactly 64 KB reaches the service,
 * one byte more is 413. Real HTTP, because MockMvc always knows the length.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "app.kafka.bootstrap-servers=")
@Tag("integration")
class StreamedApplyBodyTest extends DbTest {

    @LocalServerPort
    int port;

    @Test
    void chunkedApplyBodyAt64KbReachesTheServiceAndOneMoreIs413() throws Exception {
        UUID candidate = UUID.randomUUID();
        UUID job = seedJob(UUID.randomUUID(), "open");
        HttpClient client = HttpClient.newHttpClient();
        String token = "Bearer " + Tokens.valid(candidate.toString(), "candidate");
        String prefix = "{\"job_id\":\"" + job + "\",\"pad\":\"";
        String suffix = "\"}";
        int padding = 65_536 - prefix.length() - suffix.length();

        assertThat(post(client, token, prefix + "a".repeat(padding) + suffix)).isEqualTo(201);
        assertThat(post(client, token, prefix + "a".repeat(padding + 1) + suffix)).isEqualTo(413);
    }

    private int post(HttpClient client, String token, String body) throws Exception {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                .header("Authorization", token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes)))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode();
    }
}
