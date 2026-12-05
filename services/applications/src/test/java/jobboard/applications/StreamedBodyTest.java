package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * A streamed (chunked, no Content-Length) body is counted while it is read: 64 KB is accepted, one byte more is 413.
 * Real HTTP, because MockMvc always knows the length.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "app.kafka.bootstrap-servers=")
@Tag("integration")
class StreamedBodyTest extends AbstractAppTest {

    static final String SUB = "0f8fad5b-d9cb-469f-a165-70867728950e";

    @LocalServerPort
    int port;


    @Test
    void chunkedBodyAt64KbIsAcceptedAndOneMoreIs413() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        String token = Tokens.valid(SUB, "candidate");
        assertThat(post(client, token, 65_536)).isEqualTo(200);
        assertThat(post(client, token, 65_537)).isEqualTo(413);
    }

    private int post(HttpClient client, String token, int size) throws Exception {
        byte[] body = "a".repeat(size).getBytes();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/probe/echo"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode();
    }
}
