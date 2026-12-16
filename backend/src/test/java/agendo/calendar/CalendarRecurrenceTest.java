package agendo.calendar;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CalendarRecurrenceTest {
    static final String EVENTS = "/calendar/events";

    static org.springframework.context.ConfigurableApplicationContext application() throws Exception {
        return PhaseTestContext.emptyMySql().startWith(CalendarEventTest.ReminderFixture.class,
                "--spring.profiles.active=local",
                "--agendo.files.root=target/phase03-test-files", "--agendo.demo.password=phase03-synthetic");
    }

    static PhaseHttp.UserClient owner(org.springframework.context.ConfigurableApplicationContext application)
            throws Exception {
        var user = new PhaseHttp(application).as("phase01_a");
        assertEquals(200, user.json("POST", "/session",
                Map.of("username", "phase01_a", "password", "phase03-synthetic")).status());
        return user;
    }

    @Test
    void queryUsesActualDateAndStableId() throws Exception {
        try (var application = application()) {
            var owner = owner(application);
            var created = create(owner, "2027-01-31", Map.of("type", "DAILY"));
            assertEquals(201, created.status());
            var series = new BigDecimal(created.text("/seriesId"));
            PhaseTestContext.jdbc(application).update("""
                    INSERT INTO calendar_occurrence_override
                    (series_id, occurrence_no, event_id, original_start_at, effective_start_at, fields)
                    VALUES (?, 1, ?, ?, ?, '{"date":"2027-02-03","title":"移来的日程"}')
                    """, series, series, LocalDateTime.parse("2027-01-30T16:00:00"),
                    LocalDateTime.parse("2027-02-02T16:00:00"));
            var original = owner.json("GET", "/calendar/occurrences?from=2027-01-31&to=2027-02-01", null);
            assertEquals(0, original.body().path("items").size());
            var moved = owner.json("GET", "/calendar/occurrences?from=2027-02-03&to=2027-02-04", null);
            assertEquals(2, moved.body().path("items").size());
            assertEquals("1", moved.text("/items/0/occurrenceNo"));
            assertEquals("移来的日程", moved.text("/items/0/title"));
            var detail = owner.json("GET", "/calendar/series/" + created.text("/seriesId") + "/occurrences/1", null);
            assertEquals("2027-02-03", detail.text("/date"));
        }
    }

    @Test
    void dailyWeeklyMatch() throws Exception {
        try (var application = application()) {
            var owner = owner(application);
            var daily = create(owner, "2027-01-01", Map.of("type", "DAILY"));
            var weekly = create(owner, "2027-01-01", Map.of("type", "WEEKLY", "weekdays", java.util.List.of(1, 3)));
            var defaultWeekly = create(owner, "2027-01-01", Map.of("type", "WEEKLY"));
            assertEquals(201, daily.status());
            assertEquals("2027-01-04", weekly.text("/date"));
            assertEquals(7, defaultWeekly.body().at("/recurrence/weekdays/0").asInt());
            assertEquals("2027-01-03", defaultWeekly.text("/date"));
            assertEquals(400, create(owner, "2027-01-01", Map.of("type", "WEEKLY", "weekdays", java.util.List.of())).status());
            var dayTwo = owner.json("GET", "/calendar/series/" + daily.text("/seriesId") + "/occurrences/2", null);
            assertEquals("2027-01-02", dayTwo.text("/date"));
            var wednesday = owner.json("GET", "/calendar/series/" + weekly.text("/seriesId") + "/occurrences/2", null);
            assertEquals("2027-01-06", wednesday.text("/date"));
        }
    }

    @Test
    void rangeLimit() throws Exception {
        try (var application = application()) {
            var owner = owner(application);
            assertEquals(201, create(owner, "2027-01-01", Map.of("type", "DAILY")).status());
            var range = owner.json("GET", "/calendar/occurrences?from=2027-01-01&to=2027-04-04&limit=100", null);
            assertEquals(200, range.status());
            assertEquals(93, range.body().path("items").size());
            assertEquals("2027-04-03", range.text("/items/92/date"));
            assertEquals(400, owner.json("GET", "/calendar/occurrences?from=2027-01-01&to=2027-04-05", null).status());
            assertEquals(400, owner.json("GET", "/calendar/occurrences?from=2027-01-01&to=2027-01-01", null).status());
        }
    }

    static PhaseHttp.Reply create(PhaseHttp.UserClient owner, String date, Map<String, ?> recurrence) throws Exception {
        return owner.json("POST", EVENTS, Map.of("title", "重复日程", "date", date, "allDay", true,
                "recurrence", recurrence));
    }

    @Test
    void monthlySkipsAbsentDate() throws Exception {
        try (var application = application()) {
            var owner = owner(application);
            var created = owner.json("POST", EVENTS, Map.of("title", "每月会议", "date", "2027-01-31",
                    "allDay", true, "recurrence", Map.of("type", "MONTHLY", "dayOfMonth", 31)));
            assertEquals(201, created.status());
            var result = owner.json("GET", "/calendar/occurrences?from=2027-01-31&to=2027-04-01", null);
            assertEquals(200, result.status());
            assertEquals(2, result.body().path("items").size());
            assertEquals("2027-01-31", result.text("/items/0/date"));
            assertEquals("2027-03-31", result.text("/items/1/date"));
            assertEquals(created.text("/seriesId"), result.text("/items/1/seriesId"));
            assertEquals(BigInteger.ONE, new BigInteger(result.text("/items/1/occurrenceNo"))
                    .subtract(new BigInteger(result.text("/items/0/occurrenceNo"))));
            String path = "/calendar/series/" + created.text("/seriesId") + "/occurrences/"
                    + result.text("/items/1/occurrenceNo");
            assertEquals("2027-03-31", owner.json("GET", path, null).text("/date"));
        }
    }
}
