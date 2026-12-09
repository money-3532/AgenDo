package agendo.user;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import agendo.user.service.VerificationDelivery;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Primary;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class AccountApiTest {
    private static final String OLD = "oldpass123";
    private static final String NEW = "newpass456";
    private static final Map<String, String> EMAIL = Map.of("email", "person+test@example.test");
    private static final Map<String, String> PHONE = Map.of("phone", "13800138000");
    @Test
    void publicRegistrationCanBeDisabledWithoutBreakingLogin() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start()) {
            SessionApiTest.seed(app, "existing", "existing123");
            var http = new PhaseHttp(app);
            var request = Map.of("purpose", "REGISTER", "email", "person@example.test");
            assertEquals(403, http.as("guest").json("POST", "/account-verifications", request).status());
            assertEquals(200, http.as("existing").json("POST", "/session",
                    SessionApiTest.credentials("existing", "existing123")).status());
        }
    }

    @Test
    void emailRegistrationBindingAndResetUseSameAccountAndInvalidateSessions() throws Exception {
        try (var app = enabled()) {
            var http = new PhaseHttp(app);
            var delivery = app.getBean(Recorder.class);
            var guest = http.as("guest");
            assertEquals(403, http.raw("POST", "/account-verifications", Map.of(),
                    fields(EMAIL, "purpose", "REGISTER")).status());
            var issue = request(http, "REGISTER", EMAIL, "192.0.2.1");
            assertEquals(202, issue.status());
            String code = delivery.code("REGISTER", EMAIL.get("email"));
            var inputs = fields(Map.of("email", "PERSON+TEST@EXAMPLE.TEST"), "verificationId", issue.text("/verificationId"),
                    "code", code, "username", "Álice", "password", OLD, "confirmPassword", OLD);
            assertEquals(400, guest.json("POST", "/accounts", fields(inputs, "confirmPassword", NEW)).status());
            assertEquals(400, guest.json("POST", "/accounts", fields(inputs, "code", wrong(code))).status());
            var account = guest.json("POST", "/accounts", inputs);
            assertEquals(201, account.status(), account.body().toString());
            assertEquals("", account.setCookie());
            assertEquals(400, guest.json("POST", "/accounts", inputs).status());
            var one = http.as("one");
            var two = http.as("two");
            var first = one.json("POST", "/session", fields(EMAIL, "password", OLD));
            var second = two.json("POST", "/session", Map.of("username", "alice", "password", OLD));
            assertEquals(account.text("/id"), first.text("/user/id"));
            assertEquals(first.text("/user/id"), second.text("/user/id"));
            assertEquals(400, guest.json("POST", "/session", fields(EMAIL, "username", "Alice", "password", OLD)).status());

            var issueBind = one.json("POST", "/account-verifications", fields(PHONE, "purpose", "BIND"));
            assertEquals(202, issueBind.status(), issueBind.body().toString());
            String bindCode = delivery.code("BIND", "+8613800138000");
            var binding = fields(PHONE, "verificationId", issueBind.text("/verificationId"), "code", bindCode, "currentPassword", OLD);
            assertEquals(401, guest.json("POST", "/account/contact-bindings", binding).status());
            assertEquals(400, one.json("POST", "/account/contact-bindings", fields(binding, "currentPassword", NEW)).status());
            assertEquals(204, one.json("POST", "/account/contact-bindings", binding).status());
            assertTrue(one.json("GET", "/account/contact-bindings", null).body().path("phone").asBoolean());
            var three = http.as("three");
            assertEquals(account.text("/id"), three.json("POST", "/session", fields(PHONE, "password", OLD)).text("/user/id"));
            assertEquals(204, three.json("DELETE", "/session", null).status());
            assertEquals(200, two.json("GET", "/session", null).status());

            // The contact cooldown is global across uses. Move the isolated clock past its first minute.
            app.getBean(TestClock.class).advance(61);
            var resetIssue = request(http, "RESET", PHONE, "192.0.2.2");
            assertEquals(202, resetIssue.status(), resetIssue.body().toString());
            var reset = fields(PHONE, "verificationId", resetIssue.text("/verificationId"),
                    "code", delivery.code("RESET", "+8613800138000"), "password", NEW, "confirmPassword", NEW);
            assertEquals(400, guest.json("POST", "/password-resets", fields(reset, "confirmPassword", OLD)).status());
            assertEquals(200, one.json("GET", "/session", null).status());
            assertEquals(204, guest.json("POST", "/password-resets", reset).status());
            assertEquals(401, one.json("GET", "/session", null).status());
            assertEquals(401, two.json("GET", "/session", null).status());
            assertEquals(401, guest.json("POST", "/session", fields(EMAIL, "password", OLD)).status());
            assertEquals(200, guest.json("POST", "/session", fields(EMAIL, "password", NEW)).status());
            assertEquals(400, http.as("guest2").json("POST", "/password-resets", reset).status());
        }
    }

    @Test
    void registrationCollisionRateLimitsAndRecoveryPrivacy() throws Exception {
        try (var app = enabled()) {
            SessionApiTest.seed(app, "Alice", OLD);
            var http = new PhaseHttp(app);
            var delivery = app.getBean(Recorder.class);
            var guest = http.as("guest");
            var sms = request(http, "REGISTER", PHONE, "192.0.2.1");
            assertEquals(202, sms.status(), sms.body().toString());
            assertEquals(429, request(http, "REGISTER", PHONE, "192.0.2.1").status());
            String code = delivery.code("REGISTER", "+8613800138000");
            var registration = fields(PHONE, "verificationId", sms.text("/verificationId"), "code", code,
                    "username", "áLiCe", "password", OLD, "confirmPassword", OLD);
            assertEquals("USERNAME_TAKEN", guest.json("POST", "/accounts", registration).text("/code"));
            assertEquals(201, guest.json("POST", "/accounts", fields(registration, "username", "手机用户")).status());
            assertEquals(200, guest.json("POST", "/session", fields(PHONE, "password", OLD)).status());

            var reset = request(http, "RESET", EMAIL, "192.0.2.2");
            assertEquals(202, reset.status());
            assertNotNull(reset.text("/verificationId"));
            assertNull(delivery.codes.get("RESET:" + EMAIL.get("email")));
            assertEquals(400, guest.json("POST", "/password-resets", fields(EMAIL, "verificationId", sms.text("/verificationId"),
                    "code", code, "password", NEW, "confirmPassword", NEW)).status());

            app.getBean(TestClock.class).advance(61);
            var first = request(http, "REGISTER", EMAIL, "192.0.2.3");
            var firstCode = delivery.code("REGISTER", EMAIL.get("email"));
            app.getBean(TestClock.class).advance(61);
            var latest = request(http, "REGISTER", EMAIL, "192.0.2.3");
            var latestCode = delivery.code("REGISTER", EMAIL.get("email"));
            var emailRegistration = fields(EMAIL, "verificationId", first.text("/verificationId"), "code", firstCode,
                    "username", "emailuser", "password", OLD, "confirmPassword", OLD);
            assertEquals(400, guest.json("POST", "/accounts", emailRegistration).status());
            var invalid = fields(emailRegistration, "verificationId", latest.text("/verificationId"), "code", wrong(latestCode));
            for (int attempt = 0; attempt < 5; attempt++) {
                assertEquals("VERIFICATION_INVALID", guest.json("POST", "/accounts", invalid).text("/code"));
            }
            assertEquals(400, guest.json("POST", "/accounts", fields(invalid, "code", latestCode)).status());
            app.getBean(TestClock.class).advance(601);
            var expired = request(http, "REGISTER", EMAIL, "192.0.2.5");
            String expiredCode = delivery.code("REGISTER", EMAIL.get("email"));
            app.getBean(TestClock.class).advance(601);
            assertEquals(400, guest.json("POST", "/accounts", fields(emailRegistration,
                    "verificationId", expired.text("/verificationId"), "code", expiredCode)).status());
            for (int attempt = 0; attempt < 5; attempt++) {
                assertEquals(202, request(http, "RESET", Map.of("email", "unknown" + attempt + "@example.test"), "192.0.2.4").status());
            }
            assertEquals(429, request(http, "RESET", EMAIL, "192.0.2.4").status());

            var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var jobs = new java.util.ArrayList<java.util.concurrent.Callable<Integer>>();
                for (String email : java.util.List.of("race1@example.test", "race2@example.test")) {
                    var contact = Map.of("email", email);
                    var issued = request(http, "REGISTER", contact, "192.0.2.6");
                    assertEquals(202, issued.status());
                    var payload = fields(contact, "verificationId", issued.text("/verificationId"),
                            "code", delivery.code("REGISTER", email), "username", "Concurrent",
                            "password", OLD, "confirmPassword", OLD);
                    jobs.add(() -> http.raw("POST", "/accounts", Map.of("Origin", PhaseHttp.ORIGIN), payload).status());
                }
                var completed = executor.invokeAll(jobs);
                var statuses = new java.util.ArrayList<Integer>();
                for (var result : completed) statuses.add(result.get());
                statuses.sort(Integer::compareTo);
                assertEquals(java.util.List.of(201, 409), statuses);
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static PhaseHttp.Reply request(PhaseHttp http, String purpose, Map<String, String> contact, String ip) throws Exception {
        return http.raw("POST", "/account-verifications", Map.of("Origin", PhaseHttp.ORIGIN, "X-Agendo-Client-IP", ip),
                fields(contact, "purpose", purpose));
    }

    private static Map<String, String> fields(Map<String, String> base, String... additions) {
        var fields = new HashMap<>(base);
        for (int i = 0; i < additions.length; i += 2) fields.put(additions[i], additions[i + 1]);
        return fields;
    }

    private static String wrong(String code) { return code.equals("000000") ? "111111" : "000000"; }

    private static org.springframework.context.ConfigurableApplicationContext enabled() throws Exception {
        return PhaseTestContext.emptyMySql().startWith(Fixture.class, "--agendo.account.registration-enabled=true",
                "--agendo.account.verification-secret=synthetic-test-only-key-0123456789",
                "--agendo.account.trusted-proxy=true");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean @Primary Recorder verificationRecorder() { return new Recorder(); }
        @Bean @Primary TestClock accountTestClock() { return new TestClock(); }
    }

    static final class TestClock extends java.time.Clock {
        private final java.util.concurrent.atomic.AtomicReference<java.time.Instant> time =
                new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        void advance(long seconds) { time.updateAndGet(now -> now.plusSeconds(seconds)); }
        @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
        @Override public java.time.Clock withZone(java.time.ZoneId zone) { return java.time.Clock.fixed(instant(), zone); }
        @Override public java.time.Instant instant() { return time.get(); }
    }

    static final class Recorder implements VerificationDelivery {
        private final Map<String, String> codes = new ConcurrentHashMap<>();
        @Override public boolean available(Channel channel) { return true; }
        @Override public void enqueue(Channel channel, String contact, String purpose, String code) {
            codes.put(purpose + ":" + contact, code);
        }
        String code(String purpose, String contact) {
            String code = codes.get(purpose + ":" + contact);
            assertNotNull(code);
            return code;
        }
    }
}
