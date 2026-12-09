package agendo.user;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import java.util.Map;
import java.util.stream.Stream;

import static agendo.support.PhaseHttp.SESSION;
import static agendo.user.SessionApiTest.credentials;
import static org.junit.jupiter.api.Assertions.*;

class LocalApplicationTest {
    private static final String DEMO_PASSWORD = "phase01-test-local-only";

    @TempDir
    Path workingFiles;

    @Test
    void isolatedAccountsWithoutAi() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start(localOptions())) {
            var http = new PhaseHttp(application);
            var a = http.as("a").json("POST", SESSION, credentials("phase01_a", DEMO_PASSWORD));
            var b = http.as("b").json("POST", SESSION, credentials("phase01_b", DEMO_PASSWORD));
            assertEquals(200, a.status());
            assertEquals(200, b.status());
            assertNotEquals(a.text("/user/id"), b.text("/user/id"));
            assertEquals(403, http.raw("DELETE", SESSION,
                    Map.of("Cookie", a.cookie(), "X-CSRF-Token", b.text("/csrfToken")), null).status());
            assertEquals(204, http.as("a").json("DELETE", SESSION, null).status());
            assertEquals(401, http.raw("GET", SESSION, Map.of("Cookie", a.cookie()), null).status());
            assertEquals(200, http.as("b").json("GET", SESSION, null).status());
        }
    }

    @Test
    void readinessReusesMigratedDatabase() throws Exception {
        PhaseTestContext database = PhaseTestContext.emptyMySql();
        PhaseHttp.Reply first;
        try (var application = database.start(localOptions())) {
            assertEquals(200, readiness(application));
            assertTrue(Files.isDirectory(workingFiles.resolve("private")));
            first = new PhaseHttp(application).as("a").json("POST", SESSION, credentials("phase01_a", DEMO_PASSWORD));
            assertEquals(200, first.status());
        }
        try (var application = database.start(localOptions())) {
            assertEquals(200, readiness(application));
            var http = new PhaseHttp(application);
            var restored = http.raw("GET", SESSION, Map.of("Cookie", first.cookie()), null);
            assertEquals(200, restored.status());
            assertEquals(first.text("/user/id"), restored.text("/user/id"));
            assertEquals(first.text("/csrfToken"), restored.text("/csrfToken"));
            assertEquals(200, http.as("a").json("POST", SESSION, credentials("phase01_a", DEMO_PASSWORD)).status());
            assertEquals(1, PhaseTestContext.jdbc(application).queryForObject(
                    "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '001' AND success = TRUE", Integer.class));
            assertEquals(2, PhaseTestContext.jdbc(application).queryForObject("SELECT COUNT(*) FROM user_account", Integer.class));
        }
        try (var application = database.start()) {
            assertEquals(404, readiness(application));
        }
    }

    private static int readiness(ConfigurableApplicationContext application) throws Exception {
        int port = ((WebServerApplicationContext) application).getWebServer().getPort();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/ready")).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private String[] localOptions(String... extra) {
        return Stream.concat(Stream.of("--spring.profiles.active=local",
                "--agendo.ai.enabled=false",
                "--agendo.demo.password=" + DEMO_PASSWORD,
                "--agendo.files.root=" + workingFiles.resolve("private")), Stream.of(extra)).toArray(String[]::new);
    }
}
