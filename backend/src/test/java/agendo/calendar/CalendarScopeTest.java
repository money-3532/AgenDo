package agendo.calendar;

import agendo.support.PhaseClock;
import agendo.support.PhaseHttp;
import agendo.user.service.UserSessionService;
import agendo.common.contract.PhasePorts.OwnedRecycle;
import agendo.common.contract.PhasePorts.RecycleKey;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PosId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static agendo.calendar.CalendarRecurrenceTest.application;
import static agendo.calendar.CalendarRecurrenceTest.create;
import static agendo.calendar.CalendarRecurrenceTest.owner;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CalendarScopeTest {
    @Test
    void scopesAndOverlappingRestore() throws Exception {
        try (var application = application()) {
            var user = new PhaseHttp(application).as("phase01_a");
            var login = user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "phase03-synthetic"));
            assertEquals(200, login.status());
            var actor = application.getBean(UserSessionService.class)
                    .fromCookie(login.cookie().substring("JSESSIONID=".length())).orElseThrow().session().actor();
            var created = create(user, "2027-01-01", Map.of("type", "DAILY"));
            assertEquals(201, created.status());
            String series = seriesPath(created);
            assertEquals(200, edit(user, series, 2, "THIS_AND_FOLLOWING", Map.of("title", "后续日程")).status());
            assertEquals("重复日程", user.json("GET", series + "1", null).text("/title"));
            assertEquals("后续日程", user.json("GET", series + "3", null).text("/title"));
            var one = remove(user, series, 2, "THIS");
            assertEquals(200, one.status());
            assertEquals(404, user.json("GET", series + "2", null).status());
            assertEquals(200, edit(user, series, 3, "ENTIRE_SERIES", Map.of("title", "全系列调整")).status());
            assertEquals(404, user.json("GET", series + "2", null).status());
            var all = remove(user, series, 1, "ENTIRE_SERIES");
            assertEquals(200, all.status());
            assertEquals(404, user.json("GET", series + "1", null).status());
            assertEquals(one.text("/recycleItemId"), UUID.fromString(one.text("/recycleItemId")).toString());
            var recycle = application.getBean("calendarRecycleHandler", OwnedRecycle.class);
            recycle.restore(actor, new RecycleKey(ResourceType.CALENDAR_SERIES, one.text("/recycleItemId")),
                    PosId.parse(one.text("/recycleRevision")));
            assertEquals(404, user.json("GET", series + "2", null).status());
            recycle.restore(actor, new RecycleKey(ResourceType.CALENDAR_SERIES, all.text("/recycleItemId")),
                    PosId.parse(all.text("/recycleRevision")));
            var after = user.json("GET", series + "2", null);
            assertEquals(200, after.status());
            assertEquals("2", after.text("/occurrenceNo"));
            assertEquals("后续日程", after.text("/title"));
            assertEquals(200, remove(user, series, 3, "THIS_AND_FOLLOWING").status());
            assertEquals(200, user.json("GET", series + "2", null).status());
            assertEquals(404, user.json("GET", series + "3", null).status());
            assertEquals(404, user.json("GET", series + "4", null).status());
        }
    }

    @Test
    void competingSeriesWrites() throws Exception {
        try (var application = application()) {
            var owner = owner(application);
            var created = create(owner, "2027-01-01", Map.of("type", "DAILY"));
            assertEquals(201, created.status());
            String series = seriesPath(created);
            var start = new CountDownLatch(1);
            var workers = Executors.newFixedThreadPool(2);
            try {
                var requests = List.of("先更新", "后更新").stream().map(title -> workers.submit(() -> {
                    start.await();
                    return owner.json("PATCH", series + "1", Map.of("revision", created.text("/revision"),
                            "scope", "THIS", "changes", Map.of("title", title)));
                })).toList();
                start.countDown();
                var first = requests.get(0).get(15, TimeUnit.SECONDS);
                var second = requests.get(1).get(15, TimeUnit.SECONDS);
                assertEquals(List.of(200, 409), List.of(first.status(), second.status()).stream().sorted().toList());
                assertEquals("REVISION_CONFLICT", (first.status() == 409 ? first : second).text("/code"));
            } finally {
                workers.shutdownNow();
            }
        }
    }

    private static PhaseHttp.Reply remove(PhaseHttp.UserClient owner, String series, int number, String scope)
            throws Exception {
        var current = owner.json("GET", series + number, null);
        assertEquals(200, current.status());
        return owner.json("DELETE", series + number + "?revision=" + current.text("/revision") + "&scope=" + scope, null);
    }
    @Test
    void entireSeriesPreservesCrossedHistory() throws Exception {
        try (var application = application()) {
            application.getBean(PhaseClock.class).set(Instant.parse("2027-01-05T04:00:00Z"));
            var owner = owner(application);
            var created = create(owner, "2027-01-01", Map.of("type", "DAILY"));
            assertEquals(201, created.status());
            String series = seriesPath(created);
            assertEquals(200, edit(owner, series, 2, "THIS",
                    Map.of("date", "2027-01-07", "title", "移到未来")).status());
            assertEquals(200, edit(owner, series, 7, "THIS",
                    Map.of("date", "2027-01-03", "title", "移到过去")).status());
            assertEquals(200, edit(owner, series, 6, "ENTIRE_SERIES", Map.of("title", "更新的系列")).status());
            var movedToFuture = owner.json("GET", series + "2", null);
            var movedToPast = owner.json("GET", series + "7", null);
            assertEquals("2", movedToFuture.text("/occurrenceNo"));
            assertEquals("2027-01-07", movedToFuture.text("/date"));
            assertEquals("移到未来", movedToFuture.text("/title"));
            assertEquals("7", movedToPast.text("/occurrenceNo"));
            assertEquals("2027-01-03", movedToPast.text("/date"));
            assertEquals("移到过去", movedToPast.text("/title"));
            assertEquals("更新的系列", owner.json("GET", series + "6", null).text("/title"));
            assertEquals("重复日程", owner.json("GET", series + "1", null).text("/title"));
        }
    }

    static String seriesPath(PhaseHttp.Reply created) {
        return "/calendar/series/" + created.text("/seriesId") + "/occurrences/";
    }

    static PhaseHttp.Reply edit(PhaseHttp.UserClient owner, String series, int number, String scope,
                                Map<String, ?> changes) throws Exception {
        var current = owner.json("GET", series + number, null);
        assertEquals(200, current.status());
        return owner.json("PATCH", series + number, Map.of(
                "revision", current.text("/revision"), "scope", scope, "changes", changes));
    }
}
