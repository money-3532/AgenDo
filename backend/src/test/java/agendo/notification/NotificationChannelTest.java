package agendo.notification;

import agendo.application.usecase.notification.ProcessDueReminders;
import agendo.application.usecase.notification.DeliverDuePush;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.notification.api.NotificationModuleApi;
import agendo.notification.service.PushGateway;
import agendo.notification.trigger.RocketReminderTrigger;
import agendo.support.PhaseClock;
import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import phasefixtures.ReminderDispatchFixture;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NotificationChannelTest {
    private static final String PASSWORD = "phase06-unit-test";
    @TempDir
    Path files;

    @Test
    void sameLogicalNotificationAcrossDevicesIsVisibleOnlyToTheOwner() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(ReminderDispatchFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=" + PASSWORD,
                "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var first = http.as("first");
            var second = http.as("second");
            var other = http.as("other");
            var owner = first.json("POST", "/session", credentials("phase01_a"));
            assertEquals(200, owner.status());
            assertEquals(200, second.json("POST", "/session", credentials("phase01_a")).status());
            assertEquals(200, other.json("POST", "/session", credentials("phase01_b")).status());
            var actor = new SessionActor(PosId.parse(owner.text("/user/id")), UUID.randomUUID());
            var target = new ReminderTarget(new Ref(ResourceType.TODO, PosId.parse("7")), Optional.empty());
            var due = Instant.parse("2026-11-29T09:00:00Z");
            app.getBean(PhaseClock.class).set(due);
            var writer = app.getBean(ReminderScheduleWriter.class);
            var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            transaction.executeWithoutResult(status -> writer.replace(actor, target,
                    List.of(new ScheduleIntent("TODO_DUE", "1", due))));
            var schedule = app.getBean(NotificationModuleApi.class).schedules(actor.userId(), target).get(0);
            assertEquals(ProcessDueReminders.Outcome.SETTLED, app.getBean(ProcessDueReminders.class)
                    .process(new RocketReminderTrigger(schedule.id(), schedule.version(), due)));

            var firstList = first.json("GET", "/notifications", null);
            assertEquals(200, firstList.status());
            assertEquals(1, firstList.body().path("items").size());
            assertEquals("7", firstList.text("/items/0/target/id"));
            String path = "/notifications/" + firstList.text("/items/0/id");
            var same = second.json("GET", "/notifications", null);
            assertEquals(firstList.text("/items/0/id"), same.text("/items/0/id"));
            assertEquals(0, other.json("GET", "/notifications", null).body().path("items").size());
            assertEquals(404, other.json("PATCH", path, Map.of("read", true)).status());
            assertEquals(403, http.raw("PATCH", path, Map.of("Cookie", owner.cookie()), Map.of("read", true)).status());
            var crossOrigin = http.raw("PATCH", path, Map.of("Cookie", owner.cookie(),
                    "X-CSRF-Token", owner.text("/csrfToken"), "Origin", "https://untrusted.example"), Map.of("read", true));
            assertEquals(403, crossOrigin.status());
            assertEquals("FORBIDDEN", crossOrigin.text("/code"));
            var updated = first.json("PATCH", path, Map.of("read", true, "dismissed", true));
            assertEquals(200, updated.status());
            assertEquals(true, updated.body().path("read").asBoolean());
            assertEquals(true, updated.body().path("dismissed").asBoolean());
            assertEquals(0, second.json("GET", "/notifications", null).body().path("items").size());
            assertEquals(1, second.json("GET", "/notifications?includeDismissed=true", null).body().path("items").size());
        }
    }

    private static Map<String, String> credentials(String username) {
        return Map.of("username", username, "password", PASSWORD);
    }

    @Test
    void unknownProviderOutcomeIsNeverResentAndPayloadContainsOnlyTheReminderIdentity() throws Exception {
        try (var app = pushApp()) {
            var clock = app.getBean(PhaseClock.class);
            var due = clock.instant();
            var id = createReminderForSubscribedDevice(app);
            var delivery = app.getBean(DeliverDuePush.class);
            delivery.deliverDue();
            clock.set(due.plusSeconds(80));
            delivery.deliverDue();
            assertEquals(List.of(new Sent("{\"notificationId\":\"" + id + "\"}", 120)), app.getBean(RecordingPush.class).sent);
        }
    }

    @Test
    void cancelsRetryWhenTheSourceChangedAfterTheFirstAttempt() throws Exception {
        try (var app = pushApp()) {
            var clock = app.getBean(PhaseClock.class);
            var due = clock.instant();
            var id = createReminderForSubscribedDevice(app);
            var push = app.getBean(RecordingPush.class);
            push.outcome = PushGateway.Result.RETRYABLE_FAILURE;
            var delivery = app.getBean(DeliverDuePush.class);
            delivery.deliverDue();
            clock.set(due.plusSeconds(14));
            delivery.deliverDue();
            assertEquals(1, push.sent.size());
            clock.set(due.plusSeconds(15));
            delivery.deliverDue();
            assertEquals(2, push.sent.size());
            app.getBean(AtomicBoolean.class).set(false);
            clock.set(due.plusSeconds(75));
            delivery.deliverDue();
            assertEquals(List.of(new Sent("{\"notificationId\":\"" + id + "\"}", 120),
                    new Sent("{\"notificationId\":\"" + id + "\"}", 120)), push.sent);
        }
    }

    @Test
    void retriesOnlyTwiceAndShortensEachTtlToTheRemainingWindow() throws Exception {
        try (var app = pushApp()) {
            var clock = app.getBean(PhaseClock.class);
            var due = clock.instant();
            var id = createReminderForSubscribedDevice(app);
            var push = app.getBean(RecordingPush.class);
            push.outcome = PushGateway.Result.RETRYABLE_FAILURE;
            var delivery = app.getBean(DeliverDuePush.class);
            var payload = "{\"notificationId\":\"" + id + "\"}";
            clock.set(due.plusSeconds(180));
            delivery.deliverDue();
            clock.set(due.plusSeconds(195));
            delivery.deliverDue();
            clock.set(due.plusSeconds(254));
            delivery.deliverDue();
            assertEquals(List.of(new Sent(payload, 120), new Sent(payload, 105)), push.sent);
            clock.set(due.plusSeconds(255));
            delivery.deliverDue();
            clock.set(due.plusSeconds(299));
            delivery.deliverDue();
            assertEquals(List.of(new Sent(payload, 120), new Sent(payload, 105), new Sent(payload, 45)), push.sent);
        }
    }

    private ConfigurableApplicationContext pushApp() throws Exception {
        return PhaseTestContext.emptyMySql().startWith(PushFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=" + PASSWORD,
                "--agendo.files.root=" + files, "--agendo.push.allowed-hosts=push.example.invalid");
    }

    private static String createReminderForSubscribedDevice(ConfigurableApplicationContext app) throws Exception {
        var browser = new PhaseHttp(app).as("device");
        var user = browser.json("POST", "/session", credentials("phase01_a"));
        assertEquals(200, user.status());
        var keys = Map.of("p256dh", "BA" + "A".repeat(85), "auth", "A".repeat(22));
        assertEquals(201, browser.json("POST", "/push-subscriptions",
                Map.of("endpoint", "https://push.example.invalid/device", "keys", keys)).status());
        var actor = new SessionActor(PosId.parse(user.text("/user/id")), UUID.randomUUID());
        var target = new ReminderTarget(new Ref(ResourceType.TODO, PosId.parse("7")), Optional.empty());
        var due = app.getBean(PhaseClock.class).instant();
        var writer = app.getBean(ReminderScheduleWriter.class);
        new TransactionTemplate(app.getBean(PlatformTransactionManager.class)).executeWithoutResult(status ->
                writer.replace(actor, target, List.of(new ScheduleIntent("TODO_DUE", "1", due))));
        var schedule = app.getBean(NotificationModuleApi.class).schedules(actor.userId(), target).get(0);
        assertEquals(ProcessDueReminders.Outcome.SETTLED, app.getBean(ProcessDueReminders.class)
                .process(new RocketReminderTrigger(schedule.id(), schedule.version(), due)));
        return browser.json("GET", "/notifications", null).text("/items/0/id");
    }

    static class PushFixture {
        @Bean
        static org.springframework.beans.factory.config.BeanFactoryPostProcessor isolateFixtureEligibility() {
            return PhaseTestContext.replaceProviders("todoReminderEligibility");
        }

        @Bean
        RecordingPush recordingPush() { return new RecordingPush(); }

        @Bean @Primary
        PhaseClock pushClock() { return new PhaseClock(); }

        @Bean
        AtomicBoolean eligible() { return new AtomicBoolean(true); }

        @Bean
        TypedProvider<ReminderEligibility> reminderEligibility(AtomicBoolean eligible) {
            return new TypedProvider<>(ResourceType.TODO, (user, target, intent) -> eligible.get());
        }
    }

    private record Sent(String payload, int ttl) {}

    static class RecordingPush implements PushGateway {
        final List<Sent> sent = new ArrayList<>();
        Result outcome = Result.UNKNOWN;

        @Override
        public Result send(java.net.URI endpoint, byte[] publicKey, byte[] authSecret, String payload, int ttlSeconds) {
            sent.add(new Sent(payload, ttlSeconds));
            return outcome;
        }
    }

    @Test
    void registrationMovesOnlyTheSameAccountsDeviceToTheCurrentSession() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files,
                "--agendo.push.allowed-hosts=push.example.invalid")) {
            var http = new PhaseHttp(app);
            var first = http.as("first");
            var second = http.as("second");
            var other = http.as("other");
            assertEquals(200, first.json("POST", "/session", credentials("phase01_a")).status());
            assertEquals(200, second.json("POST", "/session", credentials("phase01_a")).status());
            assertEquals(200, other.json("POST", "/session", credentials("phase01_b")).status());
            var keys = Map.of("p256dh", "BA" + "A".repeat(85), "auth", "A".repeat(22));
            var body = Map.of("endpoint", "https://push.example.invalid/device", "keys", keys);
            var created = first.json("POST", "/push-subscriptions", body);
            assertEquals(201, created.status());
            var rebound = second.json("POST", "/push-subscriptions", body);
            assertEquals(200, rebound.status());
            assertEquals(created.text("/id"), rebound.text("/id"));
            assertEquals(404, other.json("POST", "/push-subscriptions", body).status());
            var path = "/push-subscriptions/" + created.text("/id");
            assertEquals(404, first.json("DELETE", path, null).status());
            assertEquals(204, first.json("DELETE", "/session", null).status());
            assertEquals(204, second.json("DELETE", path, null).status());
        }
    }
}
