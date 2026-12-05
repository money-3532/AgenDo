package phasefixtures;

import agendo.support.PhaseHttp;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;

public final class AssetHttpFixtures {
    private AssetHttpFixtures() {}

    public static String saveFile(ConfigurableApplicationContext app, PhaseHttp http,
                                   PhaseHttp.Reply session) throws Exception {
        return saveUpload(http, session, uploadFile(app, session));
    }

    public static String uploadFile(ConfigurableApplicationContext app, PhaseHttp.Reply session) throws Exception {
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();
        var pixel = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jvVsAAAAASUVORK5CYII=");
        var body = HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(
                        "--fixture\r\nContent-Disposition: form-data; name=\"file\"; filename=\"sample.png\"\r\n"
                                + "Content-Type: image/png\r\n\r\n"),
                HttpRequest.BodyPublishers.ofByteArray(pixel),
                HttpRequest.BodyPublishers.ofString("\r\n--fixture--\r\n"));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/uploads"))
                .header("Cookie", session.cookie()).header("X-CSRF-Token", session.text("/csrfToken"))
                .header("Content-Type", "multipart/form-data; boundary=fixture").POST(body).build();
        var upload = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(201, upload.statusCode(), upload.body());
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(upload.body())
                .path("id").asString();
    }

    public static String saveUpload(PhaseHttp http, PhaseHttp.Reply session, String uploadId) throws Exception {
        var saved = http.raw("POST", "/assets", Map.of("Cookie", session.cookie(),
                "X-CSRF-Token", session.text("/csrfToken"), "Idempotency-Key", UUID.randomUUID().toString()),
                Map.of("uploadId", uploadId));
        assertEquals(201, saved.status(), saved.body().toString());
        return saved.text("/id");
    }

}
