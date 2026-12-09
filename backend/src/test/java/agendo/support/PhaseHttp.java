package agendo.support;

import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

public final class PhaseHttp {
    public static final String ORIGIN = "http://agendo.test";
    public static final String SESSION = "/session";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final String root;
    private final Map<String, Reply> sessions = new HashMap<>();

    public PhaseHttp(ConfigurableApplicationContext application) {
        this(((WebServerApplicationContext) application).getWebServer().getPort());
    }

    public PhaseHttp(int port) {
        this.root = "http://127.0.0.1:" + port + "/api/v1";
    }

    public Reply raw(String method, String path, Map<String, String> headers, Object body)
            throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(URI.create(root + path))
                .timeout(Duration.ofSeconds(8)).header("Accept", "application/json");
        headers.forEach(builder::header);
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        JsonNode responseBody = response.body().isEmpty()
                ? JSON.nullNode() : JSON.readTree(response.body());
        return new Reply(response.statusCode(), responseBody, response.headers().map());
    }

    public UserClient as(String username) {
        return new UserClient(username);
    }

    public final class UserClient {
        private final String username;

        private UserClient(String username) {
            this.username = username;
        }

        public Reply json(String method, String path, Object body) throws IOException, InterruptedException {
            var headers = new LinkedHashMap<String, String>();
            headers.put("Origin", ORIGIN);
            var session = sessions.get(username);
            if (session != null) {
                headers.put("Cookie", session.cookie());
                if (!"GET".equals(method)) {
                    headers.put("X-CSRF-Token", session.text("/csrfToken"));
                }
            }
            Reply result = raw(method, path, headers, body);
            if (SESSION.equals(path) && "POST".equals(method) && result.status() == 200) {
                sessions.put(username, result);
            }
            if (SESSION.equals(path) && "DELETE".equals(method) && result.status() == 204) {
                sessions.remove(username);
            }
            return result;
        }
    }

    public record Reply(int status, JsonNode body, Map<String, java.util.List<String>> headers) {
        public String text(String pointer) {
            return body.at(pointer).asString();
        }

        public String cookie() {
            return setCookie().split(";", 2)[0];
        }

        public String setCookie() {
            return headers.getOrDefault("set-cookie", java.util.List.of("")).get(0);
        }
    }
}
