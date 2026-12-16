package agendo.todo;

import agendo.support.PhaseClock;
import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import phasefixtures.TodoScheduleFixture;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TodoCrudTest {
    private static final String PASSWORD = "phase02-isolated-test";

    @Test
    void createAndReadDefaults() throws Exception {
        try (var application = start()) {
            var user = login(new PhaseHttp(application), "phase01_a");
            var created = user.json("POST", "/todos", Map.of("title", "报名"));
            assertEquals(201, created.status());
            assertEquals("NORMAL", created.text("/priority"));
            assertEquals("OPEN", created.text("/status"));
            assertEquals("OPEN", created.text("/displayStatus"));
            assertTrue(created.body().get("deadline").isNull());
            assertEquals("ENABLED", created.text("/reminder/mode"));

            var reread = user.json("GET", "/todos/" + created.text("/id"), null);
            assertEquals(200, reread.status());
            assertEquals(created.text("/id"), reread.text("/id"));
            assertEquals("报名", reread.text("/title"));
        }
    }

    @Test
    void patchValidatesRevision() throws Exception {
        try (var application = start()) {
            var user = login(new PhaseHttp(application), "phase01_a");
            var created = user.json("POST", "/todos", Map.of("title", "修改待办"));
            var path = "/todos/" + created.text("/id");
            var clean = user.json("PATCH", path, Map.of("revision", created.text("/revision"),
                    "description", "备好资料"));
            assertEquals(200, clean.status());
            for (var priority : List.of("URGENT", "IMPORTANT", "DEFERABLE", "NORMAL")) {
                var updated = user.json("PATCH", path, Map.of("revision", clean.text("/revision"), "priority", priority));
                assertEquals(200, updated.status());
                assertEquals(priority, updated.text("/priority"));
                assertEquals("备好资料", updated.text("/description"));
                assertNotEquals(clean.text("/revision"), updated.text("/revision"));
                clean = updated;
            }
            var unchanged = user.json("PATCH", path, Map.of("revision", clean.text("/revision"), "priority", "NORMAL"));
            assertEquals(clean.text("/revision"), unchanged.text("/revision"));
            var clear = new HashMap<String, Object>();
            clear.put("revision", unchanged.text("/revision"));
            clear.put("description", null);
            var cleared = user.json("PATCH", path, clear);
            assertEquals(200, cleared.status());
            assertTrue(cleared.body().get("description").isNull());
            var stale = user.json("PATCH", path, Map.of("revision", created.text("/revision"), "title", "过时"));
            assertEquals(409, stale.status());
            assertEquals("REVISION_CONFLICT", stale.text("/code"));
        }
    }

    @Test
    void ownerAndCursorIsolation() throws Exception {
        try (var application = start()) {
            var http = new PhaseHttp(application);
            var owner = login(http, "phase01_a");
            var other = login(http, "phase01_b");
            var last = owner.json("POST", "/todos", Map.of("title", "无截止安排"));
            var first = owner.json("POST", "/todos", Map.of("title", "指定日期安排", "deadline",
                    Map.of("type", "DATE", "date", "2026-12-08")));
            assertEquals(404, other.json("GET", "/todos/" + first.text("/id"), null).status());
            var query = "/todos?limit=1&priority=NORMAL";
            var page = owner.json("GET", query, null);
            assertEquals(200, page.status());
            assertEquals(first.text("/id"), page.text("/items/0/id"));
            var cursor = page.text("/nextCursor");
            assertFalse(cursor.isBlank());
            var following = owner.json("GET", query + "&cursor=" + cursor, null);
            assertEquals(last.text("/id"), following.text("/items/0/id"));
            assertTrue(following.body().get("nextCursor").isNull());
            assertEquals(400, other.json("GET", query + "&cursor=" + cursor, null).status());
            assertEquals(400, owner.json("GET", "/todos?limit=1&priority=URGENT&cursor=" + cursor, null).status());
        }
    }

    @Test
    void deadlineBoundary() throws Exception {
        try (var application = start(TodoScheduleFixture.class)) {
            var clock = application.getBean(PhaseClock.class);
            var cutoff = Instant.parse("2026-11-29T09:00:00Z");
            clock.set(cutoff);
            var user = login(new PhaseHttp(application), "phase01_a");
            var exact = user.json("POST", "/todos", Map.of("title", "精确截止", "deadline",
                    Map.of("type", "DATETIME", "date", "2026-11-29", "time", "17:00:00")));
            var date = user.json("POST", "/todos", Map.of("title", "日期截止", "deadline",
                    Map.of("type", "DATE", "date", "2026-11-29")));
            var noDeadline = user.json("POST", "/todos", Map.of("title", "无截止"));
            assertEquals(201, exact.status());
            assertEquals("DATETIME", exact.text("/deadline/type"));
            assertEquals("OPEN", exact.text("/displayStatus"));
            clock.set(cutoff.plusMillis(1));
            var late = user.json("GET", "/todos/" + exact.text("/id"), null);
            assertEquals("OVERDUE", late.text("/displayStatus"));
            assertEquals("OPEN", late.text("/status"));

            assertEquals("DATE", date.text("/deadline/type"));
            var midnight = Instant.parse("2026-11-29T16:00:00Z");
            clock.set(midnight.minusMillis(1));
            assertEquals("OPEN", user.json("GET", "/todos/" + date.text("/id"), null).text("/displayStatus"));
            clock.set(midnight);
            assertEquals("OVERDUE", user.json("GET", "/todos/" + date.text("/id"), null).text("/displayStatus"));
            assertEquals("OPEN", user.json("GET", "/todos/" + noDeadline.text("/id"), null).text("/displayStatus"));
        }
    }

    static ConfigurableApplicationContext start() throws Exception {
        return start(TodoScheduleFixture.class);
    }

    static ConfigurableApplicationContext start(Class<?> fixture) throws Exception {
        return PhaseTestContext.emptyMySql().startWith(fixture,
                "--spring.profiles.active=local", "--agendo.demo.password=" + PASSWORD,
                "--agendo.session.ttl=PT48H", "--agendo.files.root=target/phase02-test-files");
    }

    static PhaseHttp.UserClient login(PhaseHttp http, String username) throws Exception {
        var user = http.as(username);
        assertEquals(200, user.json("POST", "/session", Map.of("username", username, "password", PASSWORD)).status());
        return user;
    }
}
