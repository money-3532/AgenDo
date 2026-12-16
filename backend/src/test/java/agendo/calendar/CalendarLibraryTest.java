package agendo.calendar;

import agendo.application.usecase.notification.ProcessDueReminders;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.notification.api.NotificationModuleApi;
import agendo.notification.trigger.RocketReminderTrigger;
import agendo.support.PhaseClock;
import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import agendo.user.service.UserSessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class CalendarLibraryTest {
    @TempDir Path files;

    @Test
    void ordinarySearchFiltersByOwnerKeywordAndDisplayDateAcrossPages() throws Exception {
        try (var app = start()) {
            var http = new PhaseHttp(app);
            var owner = login(http, "phase01_a");
            var other = login(http, "phase01_b");
            var first = create(owner, "Budget review", "2027-01-05");
            var second = create(owner, "Weekly sync", "2027-01-06");
            var updated = owner.json("PATCH", "/calendar/events/" + second.text("/id"),
                    Map.of("revision", second.text("/revision"), "description", "budget notes"));
            assertEquals(200, updated.status());
            create(owner, "Budget outside range", "2027-01-08");
            create(other, "Budget private", "2027-01-05");
            var removed = create(owner, "Budget in recycle bin", "2027-01-05");
            assertEquals(200, owner.json("DELETE", "/calendar/events/" + removed.text("/id")
                    + "?revision=" + removed.text("/revision"), null).status());

            String query = "/search?type=CALENDAR_EVENT&q=budget&from=2027-01-05&to=2027-01-08&limit=1";
            var page = owner.json("GET", query, null);
            assertEquals(200, page.status());
            assertEquals(first.text("/id"), page.text("/items/0/ref/id"));
            assertFalse(page.text("/nextCursor").isBlank());
            var next = owner.json("GET", query + "&cursor=" + page.text("/nextCursor"), null);
            assertEquals(second.text("/id"), next.text("/items/0/ref/id"));
            assertTrue(next.body().path("nextCursor").isNull());
            assertEquals(400, other.json("GET", query + "&cursor=" + page.text("/nextCursor"), null).status());
        }
    }

    @Test
    void seriesSearchUsesMovedDatesAndSkipsRemovedInstances() throws Exception {
        try (var app = start()) {
            var owner = login(new PhaseHttp(app), "phase01_a");
            var created = owner.json("POST", "/calendar/events", Map.of("title", "Budget series",
                    "date", "2027-01-02", "allDay", true, "recurrence", Map.of("type", "DAILY")));
            assertEquals(201, created.status());
            String series = created.text("/seriesId");
            String occurrences = "/calendar/series/" + series + "/occurrences/";
            assertEquals(200, CalendarScopeTest.edit(owner, occurrences, 1, "THIS",
                    Map.of("date", "2027-01-05", "title", "Moved budget")).status());
            var second = owner.json("GET", occurrences + "2", null);
            assertEquals(200, owner.json("DELETE", occurrences + "2?scope=THIS&revision="
                    + second.text("/revision"), null).status());

            String query = "/search?type=CALENDAR_SERIES&q=budget&from=2027-01-03&to=2027-01-06&limit=1";
            var page = owner.json("GET", query, null);
            assertEquals(200, page.status());
            assertEquals(series, page.text("/items/0/ref/id"));
            assertEquals("3", page.text("/items/0/occurrenceNo"));
            var next = owner.json("GET", query + "&cursor=" + page.text("/nextCursor"), null);
            assertEquals("1", next.text("/items/0/occurrenceNo"));
            assertEquals("Moved budget", next.text("/items/0/title"));
            var openEnded = owner.json("GET", "/search?type=CALENDAR_SERIES&q=does-not-exist", null);
            assertEquals(200, openEnded.status());
            assertEquals(0, openEnded.body().path("items").size());
        }
    }

    @Test
    void fileReferencesExposeCurrentCalendarRevisionAndRecycleState() throws Exception {
        try (var app = start()) {
            var http = new PhaseHttp(app);
            var owner = http.as("phase01_a");
            var session = owner.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "calendar-library-test"));
            assertEquals(200, session.status());
            String asset = phasefixtures.AssetHttpFixtures.saveFile(app, http, session);
            for (boolean series : new boolean[]{false, true}) {
                var event = create(owner, series);
                String type = series ? "CALENDAR_SERIES" : "CALENDAR_EVENT";
                String id = event.text(series ? "/seriesId" : "/id");
                link(owner, type, id, "ASSET", asset);
                String relations = "/relations?type=" + type + "&id=" + id;
                var listed = owner.json("GET", relations, null);
                assertEquals(200, listed.status(), listed.body().toString());
                assertEquals(1, listed.body().path("items").size());
                assertFileState(owner, asset, event.text("/revision"), false);
                var deleted = recycle(owner, event, series, "ENTIRE_SERIES");
                assertFileState(owner, asset, deleted.text("/revision"), true);
                var restored = owner.json("POST", recyclePath(type, deleted) + "/restore",
                        Map.of("revision", deleted.text("/recycleRevision")));
                assertEquals(200, restored.status(), restored.body().toString());
                assertFileState(owner, asset, restored.text("/revision"), false);
                assertEquals(204, owner.json("DELETE", "/relations/"
                        + owner.json("GET", relations, null).text("/items/0/relation/id"), null).status());
            }
        }
    }

    @Test
    void permanentRemovalKeepsSurvivingObjectsWithAnUnavailableCalendarReference() throws Exception {
        try (var app = start()) {
            var owner = login(new PhaseHttp(app), "phase01_a");
            for (boolean series : new boolean[]{false, true}) {
                var event = create(owner, series);
                String type = series ? "CALENDAR_SERIES" : "CALENDAR_EVENT";
                String id = event.text(series ? "/seriesId" : "/id");
                var note = owner.json("POST", "/notes", Map.of("title", "Surviving note"));
                assertEquals(201, note.status());
                String noteId = note.text("/id");
                link(owner, type, id, "NOTE", noteId);
                var todo = owner.json("POST", "/todos", Map.of("title", "Surviving task"));
                assertEquals(201, todo.status(), todo.body().toString());
                String todoId = todo.text("/id");
                link(owner, type, id, "TODO", todoId);
                String relations = "/relations?type=NOTE&id=" + noteId;
                if (series) {
                    String path = "/calendar/series/" + id + "/occurrences/";
                    var partial = owner.json("DELETE", path + "2?scope=THIS&revision=" + event.text("/revision"), null);
                    assertEquals(200, partial.status());
                    assertEquals(204, owner.json("POST", recyclePath(type, partial) + "/purge",
                            Map.of("revision", partial.text("/recycleRevision"), "confirmed", true)).status());
                    assertEquals("ACTIVE", owner.json("GET", relations, null).text("/items/0/otherEndpointState"));
                    event = owner.json("GET", path + "1", null);
                }
                var deleted = recycle(owner, event, series, "ENTIRE_SERIES");
                assertEquals("IN_RECYCLE_BIN", owner.json("GET", relations, null).text("/items/0/otherEndpointState"));
                var purgePath = recyclePath(type, deleted) + "/purge";
                var purged = owner.json("POST", purgePath,
                        Map.of("revision", deleted.text("/recycleRevision"), "confirmed", true));
                assertEquals(204, purged.status(), purged.body().toString());
                var surviving = owner.json("GET", relations, null);
                assertEquals(200, surviving.status(), surviving.body().toString());
                assertEquals(1, surviving.body().path("items").size());
                assertEquals(type, surviving.text("/items/0/unavailable/type"));
                assertEquals("PERMANENTLY_DELETED", surviving.text("/items/0/unavailable/reason"));
                assertEquals(200, owner.json("GET", "/notes/" + noteId, null).status());
                var todoRelations = owner.json("GET", "/relations?type=TODO&id=" + todoId, null);
                assertEquals(200, todoRelations.status(), todoRelations.body().toString());
                assertEquals(1, todoRelations.body().path("items").size());
                assertEquals(type, todoRelations.text("/items/0/unavailable/type"));
                assertEquals("PERMANENTLY_DELETED", todoRelations.text("/items/0/unavailable/reason"));
                assertEquals(200, owner.json("GET", "/todos/" + todoId, null).status());
            }
        }
    }

    @Test
    void aRealSeriesReminderAppearsInTheInboxAndSchedulesTheNextOccurrence() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(phasefixtures.TodoTimeFixture.class,
                "--spring.profiles.active=local", "--agendo.files.root=" + files,
                "--agendo.demo.password=calendar-library-test")) {
            var http = new PhaseHttp(app);
            var owner = http.as("phase01_a");
            var session = owner.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "calendar-library-test"));
            assertEquals(200, session.status());
            var actor = app.getBean(UserSessionService.class)
                    .fromCookie(session.cookie().substring("JSESSIONID=".length())).orElseThrow().session().actor();
            var created = owner.json("POST", "/calendar/events", Map.of("title", "Repeating reminder",
                    "date", "2026-11-30", "allDay", true, "recurrence", Map.of("type", "DAILY"),
                    "reminder", Map.of("type", "ALL_DAY_AT_TIME", "daysBefore", 0, "reminderTime", "09:00")));
            assertEquals(201, created.status(), created.body().toString());
            var target = new ReminderTarget(new Ref(ResourceType.CALENDAR_SERIES,
                    PosId.parse(created.text("/seriesId"))), Optional.of(PosId.parse("1")));
            var schedules = app.getBean(NotificationModuleApi.class);
            var first = schedules.schedules(actor.userId(), target).get(0);
            var due = Instant.parse("2026-11-30T01:00:00Z");
            assertEquals(due, first.intent().dueAt());
            app.getBean(PhaseClock.class).set(due);
            var dispatcher = app.getBean(ProcessDueReminders.class);
            var trigger = new RocketReminderTrigger(first.id(), first.version(), due);
            assertEquals(ProcessDueReminders.Outcome.SETTLED, dispatcher.process(trigger));
            assertEquals(ProcessDueReminders.Outcome.IGNORED, dispatcher.process(trigger));
            login(http, "phase01_a");
            var inbox = owner.json("GET", "/notifications", null);
            assertEquals(200, inbox.status(), inbox.body().toString());
            assertEquals(1, inbox.body().path("items").size());
            var next = schedules.schedules(actor.userId(), target).get(0);
            assertEquals(Optional.of(PosId.parse("2")), next.target().occurrenceNo());
            assertEquals(Instant.parse("2026-12-01T01:00:00Z"), next.intent().dueAt());
        }
    }

    private static void assertFileState(PhaseHttp.UserClient owner, String asset, String revision, boolean recycled)
            throws Exception {
        var references = owner.json("GET", "/assets/" + asset + "/references", null);
        assertEquals(200, references.status(), references.body().toString());
        assertEquals(1, references.body().path("items").size());
        assertEquals(revision, references.text("/items/0/revision"));
        assertEquals(recycled, references.body().at("/items/0/inRecycleBin").asBoolean());
    }

    private static void link(PhaseHttp.UserClient owner, String firstType, String firstId, String secondType,
                             String secondId) throws Exception {
        var result = owner.json("POST", "/relations", Map.of("left", Map.of("type", firstType, "id", firstId),
                "right", Map.of("type", secondType, "id", secondId)));
        assertEquals(201, result.status(), result.body().toString());
    }

    private static PhaseHttp.Reply recycle(PhaseHttp.UserClient owner, PhaseHttp.Reply event, boolean series,
                                           String scope) throws Exception {
        String path = series ? "/calendar/series/" + event.text("/seriesId") + "/occurrences/1"
                : "/calendar/events/" + event.text("/id");
        var deleted = owner.json("DELETE", path + "?revision=" + event.text("/revision")
                + (series ? "&scope=" + scope : ""), null);
        assertEquals(200, deleted.status(), deleted.body().toString());
        return deleted;
    }

    private static String recyclePath(String type, PhaseHttp.Reply deleted) {
        return "/recycle-bin/" + type + "/" + deleted.text("/recycleItemId");
    }

    private static PhaseHttp.Reply create(PhaseHttp.UserClient owner, boolean series) throws Exception {
        if (!series) return create(owner, "Ordinary event", "2027-01-05");
        var event = owner.json("POST", "/calendar/events", Map.of("title", "Repeat event", "date", "2027-01-05",
                "allDay", true, "recurrence", Map.of("type", "DAILY")));
        assertEquals(201, event.status(), event.body().toString());
        return event;
    }

    private ConfigurableApplicationContext start() throws Exception {
        return PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.files.root=" + files, "--agendo.demo.password=calendar-library-test");
    }

    private static PhaseHttp.UserClient login(PhaseHttp http, String username) throws Exception {
        var user = http.as(username);
        assertEquals(200, user.json("POST", "/session",
                Map.of("username", username, "password", "calendar-library-test")).status());
        return user;
    }

    private static PhaseHttp.Reply create(PhaseHttp.UserClient owner, String title, String date) throws Exception {
        var result = owner.json("POST", "/calendar/events", Map.of("title", title, "date", date, "allDay", true));
        assertEquals(201, result.status());
        return result;
    }
}
