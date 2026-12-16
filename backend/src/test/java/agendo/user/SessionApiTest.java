package agendo.user;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import phasefixtures.SessionExitFixture;
import phasefixtures.SessionExitFixture.ExitRecorder;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.util.HexFormat;
import java.util.Map;

import static agendo.support.PhaseHttp.ORIGIN;
import static agendo.support.PhaseHttp.SESSION;
import static org.junit.jupiter.api.Assertions.*;

class SessionApiTest {
    private static final String A_PASSWORD = " phase01-test-a only ";
    private static final String B_PASSWORD = "phase01-test-b only";

    @Test
    void sessionRoundTrip() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            seed(application, "a", A_PASSWORD);
            var http = new PhaseHttp(application);
            var login = http.as("a").json("POST", SESSION, credentials(" a ", A_PASSWORD));
            assertEquals(200, login.status());
            assertTrue(login.cookie().startsWith("JSESSIONID="));
            assertTrue(login.setCookie().contains("HttpOnly"));
            assertTrue(login.setCookie().contains("SameSite=Lax"));
            assertTrue(login.setCookie().contains("Path=/"));
            assertFalse(login.setCookie().contains("Domain="));
            assertTrue(login.text("/csrfToken").matches("[A-Za-z0-9_-]{43}"));
            var current = http.as("a").json("GET", SESSION, null);
            assertEquals(200, current.status());
            assertEquals(login.text("/user/id"), current.text("/user/id"));
            assertEquals("a", current.text("/user/username"));
            assertEquals(login.text("/csrfToken"), current.text("/csrfToken"));
            var logout = http.as("a").json("DELETE", SESSION, null);
            assertEquals(204, logout.status());
            assertTrue(logout.setCookie().contains("Max-Age=0"));
            var oldSession = http.raw("GET", SESSION, Map.of("Cookie", login.cookie()), null);
            assertEquals(401, oldSession.status());
            assertEquals("AUTH_REQUIRED", oldSession.text("/code"));
            assertFalse(oldSession.headers().containsKey("www-authenticate"));
        }
    }

    @Test
    void validatesOriginAndCsrf() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start("--agendo.session.secure-cookie=true")) {
            seed(application, "a", A_PASSWORD);
            seed(application, "b", B_PASSWORD);
            var http = new PhaseHttp(application);
            var foreign = http.raw("POST", SESSION, Map.of("Origin", "http://other.test"), credentials("a", A_PASSWORD));
            assertEquals(403, foreign.status());
            assertEquals("FORBIDDEN", foreign.text("/code"));
            assertEquals(403, http.raw("POST", SESSION, Map.of(), credentials("a", A_PASSWORD)).status());
            var invalid = http.as("a").json("POST", SESSION, credentials("a", A_PASSWORD.trim()));
            assertEquals(401, invalid.status());
            assertEquals("AUTH_INVALID", invalid.text("/code"));
            assertFalse(invalid.headers().containsKey("www-authenticate"));
            var missingFields = http.as("a").json("POST", SESSION, Map.of("password", true));
            assertEquals(400, missingFields.status());
            assertEquals("username", missingFields.text("/fieldErrors/0/field"));
            assertEquals("password", missingFields.text("/fieldErrors/1/field"));
            var a = http.as("a").json("POST", SESSION, credentials("a", A_PASSWORD));
            var b = http.as("b").json("POST", SESSION, credentials("b", B_PASSWORD));
            assertEquals(200, a.status());
            assertEquals(200, b.status());
            assertTrue(a.setCookie().contains("; Secure"));
            assertNotEquals(a.text("/csrfToken"), b.text("/csrfToken"));
            var missing = http.raw("DELETE", SESSION, Map.of("Cookie", a.cookie()), null);
            assertEquals(403, missing.status());
            assertEquals("CSRF_INVALID", missing.text("/code"));
            var other = http.raw("DELETE", SESSION, Map.of("Cookie", b.cookie(), "X-CSRF-Token", a.text("/csrfToken")), null);
            assertEquals(403, other.status());
            assertEquals("CSRF_INVALID", other.text("/code"));
            assertEquals(200, http.as("b").json("GET", SESSION, null).status());
        }
    }

    @Test
    void revocationStopsOwnSession() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(SessionExitFixture.class)) {
            seed(application, "a", A_PASSWORD);
            seed(application, "b", B_PASSWORD);
            var http = new PhaseHttp(application);
            var a = http.as("a").json("POST", SESSION, credentials("a", A_PASSWORD));
            var anotherA = http.as("anotherA").json("POST", SESSION, credentials("a", A_PASSWORD));
            var b = http.as("b").json("POST", SESSION, credentials("b", B_PASSWORD));
            assertEquals(200, a.status());
            assertEquals(200, anotherA.status());
            assertEquals(200, b.status());
            assertEquals(204, http.as("a").json("DELETE", SESSION, null).status());
            assertEquals(401, http.raw("GET", SESSION, Map.of("Cookie", a.cookie()), null).status());
            assertEquals(200, http.as("anotherA").json("GET", SESSION, null).status());
            var exits = application.getBean(ExitRecorder.class);
            assertEquals(1, exits.actors().size());
            assertEquals(a.text("/user/id"), exits.actors().get(0).userId().decimal());

            PhaseTestContext.jdbc(application).update("UPDATE user_account SET enabled = FALSE WHERE login_name = ?", "a");
            assertEquals(401, http.as("anotherA").json("GET", SESSION, null).status());
            assertEquals(200, http.as("b").json("GET", SESSION, null).status());
            assertEquals(1, exits.actors().size());
        }
    }

    static Map<String, String> credentials(String username, String password) {
        return Map.of("username", username, "password", password);
    }

    static void seed(ConfigurableApplicationContext application, String username, String password) throws Exception {
        byte[] salt = HexFormat.of().parseHex("6557f6f908bd93e64ebd2658017b0571");
        var spec = new PBEKeySpec(password.toCharArray(), salt, 310000, 256);
        byte[] hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        var hex = HexFormat.of();
        PhaseTestContext.jdbc(application).update("""
                INSERT INTO user_account(login_name,password_hash,created_at) VALUES (?,?,UTC_TIMESTAMP(3))
                """, username, hex.formatHex(salt) + hex.formatHex(hash));
    }
}
