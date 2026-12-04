package agendo.calendar;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import agendo.support.PhaseClock;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.notification.api.NotificationModuleApi;
import agendo.notification.entity.ReminderSchedule;
import agendo.user.service.UserSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class CalendarEventTest {
    private static final String EVENTS = "/calendar/events";
    private static final String PASSWORD = "phase03-synthetic";

    @Test
    void conflictIsAdvisory() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start(
                "--spring.profiles.active=local", "--agendo.files.root=target/phase03-test-files",
                "--agendo.demo.password=" + PASSWORD)) {
            var owner = new PhaseHttp(application).as("phase01_a");
            assertEquals(200, owner.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", PASSWORD)).status());
            var original = new java.util.HashMap<>(timed("2026-12-01", "10:00", "11:00"));
            original.put("title", "原日程");
            var saved = owner.json("POST", EVENTS, original);
            assertEquals(201, saved.status());
            var overlap = owner.json("POST", "/calendar/conflicts", timed("2026-12-01", "10:30", "12:00"));
            assertEquals(200, overlap.status());
            assertEquals(saved.text("/id"), overlap.text("/conflicts/0/id"));
            assertEquals(0, owner.json("POST", "/calendar/conflicts", timed("2026-12-01", "11:00", "12:00"))
                    .body().path("conflicts").size());
            assertEquals(0, owner.json("POST", "/calendar/conflicts", timed("2026-12-01", "10:30", "10:30"))
                    .body().path("conflicts").size());
            assertEquals(0, owner.json("POST", "/calendar/conflicts", timed("2026-12-02", "10:30", "12:00"))
                    .body().path("conflicts").size());
            var candidate = new java.util.HashMap<>(timed("2026-12-01", "10:30", "12:00"));
            candidate.put("title", "仍然保存");
            assertEquals(201, owner.json("POST", EVENTS, candidate).status());
        }
    }

    private static Map<String, Object> timed(String date, String start, String end) {
        return Map.of("date", date, "allDay", false, "startTime", start, "endTime", end);
    }

    @Test
    void allDayReminderTime() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(ReminderFixture.class,
                "--spring.profiles.active=local", "--agendo.files.root=target/phase03-test-files",
                "--agendo.demo.password=" + PASSWORD)) {
            var owner = new PhaseHttp(application).as("phase01_a");
            assertEquals(200, owner.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", PASSWORD)).status());
            var recorder = application.getBean(ReminderRecorder.class);
            var before = owner.json("POST", EVENTS, allDayWithReminder(1));
            assertEquals(201, before.status());
            assertEquals(List.of(Instant.parse("2026-12-31T01:00:00Z")), recorder.dueTimes(before.text("/id")));

            var sameDay = owner.json("POST", EVENTS, allDayWithReminder(0));
            assertEquals(201, sameDay.status());
            assertEquals(List.of(Instant.parse("2027-01-01T01:00:00Z")), recorder.dueTimes(sameDay.text("/id")));
            var renamed = owner.json("PATCH", EVENTS + "/" + before.text("/id"),
                    Map.of("revision", before.text("/revision"), "title", "新年安排"));
            assertEquals(200, renamed.status());
            assertEquals(1, renamed.body().at("/reminder/daysBefore").asInt());
            assertEquals("09:00", renamed.text("/reminder/reminderTime"));

            application.getBean(PhaseClock.class).set(Instant.parse("2027-01-01T02:00:00Z"));
            assertEquals(200, owner.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", PASSWORD)).status());
            var past = owner.json("POST", EVENTS, allDayWithReminder(0));
            assertEquals(201, past.status());
            assertEquals(List.of(), recorder.dueTimes(past.text("/id")));
        }
    }

    @Test
    void allDayRemindersPersistThroughTheCalendarApi() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start(
                "--spring.profiles.active=local", "--agendo.files.root=target/phase03-test-files",
                "--agendo.demo.password=" + PASSWORD)) {
            var owner = new PhaseHttp(application).as("phase01_a");
            var login = owner.json("POST", "/session", Map.of("username", "phase01_a", "password", PASSWORD));
            assertEquals(200, login.status());
            var user = application.getBean(UserSessionService.class)
                    .fromCookie(login.cookie().substring("JSESSIONID=".length())).orElseThrow().session().actor().userId();
            var notifications = application.getBean(NotificationModuleApi.class);
            var businessZone = ZoneOffset.ofHours(8);
            var day = LocalDate.now(businessZone).plusDays(2);
            var expectedDue = day.atTime(9, 0).toInstant(businessZone);

            for (var type : List.of(ResourceType.CALENDAR_EVENT, ResourceType.CALENDAR_SERIES)) {
                var fields = new HashMap<>(allDayWithReminder(0));
                fields.put("date", day.toString());
                var series = type == ResourceType.CALENDAR_SERIES;
                if (series) fields.put("recurrence", Map.of("type", "DAILY"));

                var created = owner.json("POST", EVENTS, fields);
                assertEquals(201, created.status(), type.toString());
                var id = PosId.parse(created.text(series ? "/seriesId" : "/id"));
                var occurrence = series ? Optional.of(PosId.parse("1")) : Optional.<PosId>empty();
                var schedules = notifications.schedules(user, new ReminderTarget(new Ref(type, id), occurrence));
                assertEquals(List.of(new ScheduleIntent("CALENDAR_DUE", null, expectedDue)),
                        schedules.stream().map(ReminderSchedule::intent).toList(), type.toString());
            }
        }
    }

    private static Map<String, Object> allDayWithReminder(int daysBefore) {
        return Map.of("title", "新年", "date", "2027-01-01", "allDay", true, "reminder",
                Map.of("type", "ALL_DAY_AT_TIME", "daysBefore", daysBefore, "reminderTime", "09:00"));
    }

    @Test
    void recurrenceReminderAdvancesByTimeAndExcludesWindowBoundary() throws Exception {
        try (var application = CalendarRecurrenceTest.application()) {
            var owner = new PhaseHttp(application).as("phase01_a");
            var login = owner.json("POST", "/session", Map.of("username", "phase01_a", "password", PASSWORD));
            assertEquals(200, login.status());
            var user = application.getBean(UserSessionService.class)
                    .fromCookie(login.cookie().substring("JSESSIONID=".length())).orElseThrow().session().actor().userId();
            var fields = new java.util.HashMap<>(allDayWithReminder(0));
            fields.put("recurrence", Map.of("type", "DAILY"));
            var created = owner.json("POST", EVENTS, fields);
            assertEquals(201, created.status());
            var cursor = application.getBean(CalendarReminderCursor.class);
            var series = PosId.parse(created.text("/seriesId"));
            var next = cursor.next(user, series, new ReminderCursor(PosId.parse("1"),
                    Instant.parse("2027-01-01T01:00:00Z"), Instant.parse("2027-01-02T01:00:00Z"))).orElseThrow();
            assertEquals("3", next.target().occurrenceNo().orElseThrow().decimal());
            assertEquals(Instant.parse("2027-01-03T01:00:00Z"), next.intent().dueAt());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ReminderFixture {
        @Bean
        @Primary
        PhaseClock calendarClock() {
            return new PhaseClock();
        }

        @Bean
        @Primary
        ReminderRecorder reminderRecorder() {
            return new ReminderRecorder();
        }
    }

    private static final class ReminderRecorder implements ReminderScheduleWriter {
        private final Map<String, List<ScheduleIntent>> scheduled = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public void replace(SessionActor actor, ReminderTarget target, List<ScheduleIntent> future) {
            scheduled.put(target.target().id().decimal(), List.copyOf(future));
        }

        List<Instant> dueTimes(String id) {
            return scheduled.getOrDefault(id, List.of()).stream().map(ScheduleIntent::dueAt).toList();
        }
    }

    @Test
    void ordinaryEventHasNoCompletion() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start(
                "--spring.profiles.active=local",
                "--agendo.files.root=target/phase03-test-files",
                "--agendo.demo.password=" + PASSWORD)) {
            var http = new PhaseHttp(application);
            var owner = http.as("phase01_a");
            var other = http.as("phase01_b");
            assertEquals(200, owner.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", PASSWORD)).status());
            assertEquals(200, other.json("POST", "/session",
                    Map.of("username", "phase01_b", "password", PASSWORD)).status());

            var created = owner.json("POST", EVENTS,
                    Map.of("title", "讲座", "date", "2026-12-01", "allDay", true));
            assertEquals(201, created.status());
            assertEquals("NONE", created.text("/reminder/type"));
            assertFalse(created.body().has("status"));
            assertFalse(created.body().has("completed"));
            var path = EVENTS + "/" + created.text("/id");
            assertEquals("讲座", owner.json("GET", path, null).text("/title"));
            assertEquals(404, other.json("GET", path, null).status());
            var updated = owner.json("PATCH", path,
                    Map.of("revision", created.text("/revision"), "title", "更新讲座"));
            assertEquals(200, updated.status());
            assertEquals("更新讲座", updated.text("/title"));
            assertEquals("NONE", updated.text("/reminder/type"));
            assertEquals(409, owner.json("PATCH", path,
                    Map.of("revision", created.text("/revision"), "title", "过时修改")).status());
            assertEquals(200, owner.json("DELETE", path + "?revision=" + updated.text("/revision"), null).status());
            assertEquals(404, owner.json("GET", path, null).status());
        }
    }
}
