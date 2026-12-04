package agendo.operation;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import phasefixtures.OperationActionsFixture;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OperationConfirmationTest {
    @Test
    void previewIsReadyWithoutCreatingTheTodo() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var jdbc = PhaseTestContext.jdbc(application);
            var client = client(application);
            var reply = preview(client);

            assertEquals(201, reply.status());
            assertEquals("READY", reply.text("/phase"));
            assertEquals("PENDING", reply.text("/steps/0/status"));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM todo", Integer.class));
        }
    }

    @Test
    void staleConfirmationCannotAuthorizeTheRevisedPlan() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = client(application);
            var first = preview(client);
            assertEquals(201, first.status());
            String path = "/operations/" + first.text("/id");
            var revised = client.json("PUT", path + "/plan", Map.of("revision", first.text("/revision"),
                    "steps", steps("Revised sample")));
            assertEquals(200, revised.status());
            assertEquals("2", revised.text("/planVersion"));
            var oldConfirmation = client.json("POST", path + "/confirm", Map.of(
                    "revision", first.text("/revision"), "planVersion", 1, "fingerprint", first.text("/fingerprint")));
            assertEquals(409, oldConfirmation.status());
            assertEquals("PLAN_CHANGED", oldConfirmation.text("/code"));
            var current = client.json("GET", path, null);
            assertEquals(200, current.status());
            assertEquals("READY", current.text("/phase"));
            assertEquals(revised.text("/fingerprint"), current.text("/fingerprint"));
        }
    }

    @Test
    void repeatedConfirmationExecutesTheApprovedActionOnce() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = client(application);
            var first = preview(client);
            assertEquals(201, first.status());
            String path = "/operations/" + first.text("/id");
            var confirmation = Map.of("revision", first.text("/revision"), "planVersion", 1,
                    "fingerprint", first.text("/fingerprint"));
            var accepted = client.json("POST", path + "/confirm", confirmation);
            var repeated = client.json("POST", path + "/confirm", confirmation);
            assertEquals(202, accepted.status());
            assertEquals(202, repeated.status());
            assertEquals(accepted.body(), repeated.body());

            var viewed = client.json("GET", path, null);
            for (int attempt = 0; attempt < 40 && !"FINISHED".equals(viewed.text("/phase")); attempt++) {
                Thread.sleep(50);
                viewed = client.json("GET", path, null);
            }
            assertEquals("FINISHED", viewed.text("/phase"));
            assertEquals("SUCCEEDED", viewed.text("/steps/0/status"));
            assertEquals(1, PhaseTestContext.jdbc(application).queryForObject("SELECT COUNT(*) FROM todo", Integer.class));
        }
    }

    @Test
    void committedResultSurvivesLossOfTheGovernanceUpdate() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = client(application);
            var jdbc = PhaseTestContext.jdbc(application);
            jdbc.execute("""
                    CREATE TRIGGER fail_governance_update BEFORE UPDATE ON operation_step FOR EACH ROW
                    BEGIN
                        IF NEW.state = 'SUCCEEDED' THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'simulated lost result update';
                        END IF;
                    END
                    """);
            var first = preview(client);
            String path = "/operations/" + first.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", first.text("/revision"),
                    "planVersion", 1, "fingerprint", first.text("/fingerprint"))).status());
            var viewed = client.json("GET", path, null);
            for (int attempt = 0; attempt < 40 && !"COMMITTED".equals(viewed.text("/steps/0/evidence")); attempt++) {
                Thread.sleep(50);
                viewed = client.json("GET", path, null);
            }
            assertEquals("COMMITTED", viewed.text("/steps/0/evidence"));
            assertEquals("SUCCEEDED", viewed.text("/steps/0/status"));
            assertEquals("1", viewed.text("/steps/0/output/target/id"));
            jdbc.update("UPDATE todo SET title='User edit',revision=revision+1,deleted_at=UTC_TIMESTAMP(3)");
            assertEquals(viewed.body(), client.json("GET", path, null).body());
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM todo", Integer.class));
        }
    }

    private static PhaseHttp.Reply preview(Client client) throws Exception {
        var headers = new java.util.HashMap<>(client.headers());
        headers.put("Idempotency-Key", UUID.randomUUID().toString());
        return client.http().raw("POST", "/operations", headers, Map.of("steps", steps("Phase 5 sample")));
    }

    private static List<Map<String, Object>> steps(String title) {
        return List.of(Map.of("stepId", "create", "action", "TODO_CREATE",
                "args", Map.of("title", title), "dependsOn", List.of()));
    }

    static Client client(ConfigurableApplicationContext application) throws Exception {
        var password = "synthetic-phase05-test";
        var passwords = application.getBean(PasswordEncoder.class);
        PhaseTestContext.jdbc(application).update(
                "INSERT INTO user_account(login_name,password_hash,created_at) VALUES (?,?,UTC_TIMESTAMP(3))",
                "phase05_test", passwords.encode(password));
        var http = new PhaseHttp(application);
        var login = http.as("phase05_test").json("POST", "/session",
                Map.of("username", "phase05_test", "password", password));
        assertEquals(200, login.status());
        return new Client(http, Map.of("Origin", PhaseHttp.ORIGIN, "Cookie", login.cookie(),
                "X-CSRF-Token", login.text("/csrfToken")));
    }

    record Client(PhaseHttp http, Map<String, String> headers) {
        PhaseHttp.Reply json(String method, String path, Object body) throws Exception {
            return http.raw(method, path, headers, body);
        }
    }
}
