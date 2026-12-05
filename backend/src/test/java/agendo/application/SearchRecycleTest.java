package agendo.application;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SearchRecycleTest {
    @TempDir
    Path files;

    @Test
    void capturesPlansForSmallAndLargeLibraryData() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-search-test", "--agendo.files.root=" + files)) {
            var jdbc = PhaseTestContext.jdbc(app);
            var account = jdbc.queryForObject("SELECT id FROM user_account WHERE login_name='phase01_a'",
                    java.math.BigDecimal.class);
            var planQuery = """
                    EXPLAIN FORMAT=JSON SELECT a.* FROM asset a
                    LEFT JOIN asset p ON p.id=NULL AND p.user_id=a.user_id
                    WHERE a.user_id=? AND a.status='ACTIVE' AND a.is_library_member=TRUE
                      AND (LOCATE(?,a.name)>0 OR LOCATE(?,a.purpose)>0 OR EXISTS (
                        SELECT 1 FROM JSON_TABLE(a.keywords,'$[*]' COLUMNS (term VARCHAR(128) PATH '$')) k
                        WHERE LOCATE(?,k.term)>0))
                    ORDER BY a.uploaded_at DESC,a.id DESC LIMIT 26
                    """;
            jdbc.update("""
                    INSERT INTO asset(user_id,object_key,original_filename,name,purpose,keywords,is_library_member,
                        mime_type,file_size,status,uploaded_at)
                    VALUES (?,UUID(),'small.png','Meeting',NULL,JSON_ARRAY(),TRUE,'image/png',1,'ACTIVE',UTC_TIMESTAMP(3))
                    """, account);
            String small = jdbc.queryForObject(planQuery, String.class, account, "Meeting", "Meeting", "Meeting");
            jdbc.update("""
                    INSERT INTO asset(user_id,object_key,original_filename,name,purpose,keywords,is_library_member,
                        mime_type,file_size,status,uploaded_at)
                    WITH digits AS (SELECT 0 AS n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3
                        UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7
                        UNION ALL SELECT 8 UNION ALL SELECT 9)
                    SELECT ?,UUID(),'generated.png',IF(a.n=0,'Meeting','Sample'),NULL,JSON_ARRAY(),
                        b.n<5,'image/png',1,'ACTIVE',UTC_TIMESTAMP(3)
                    FROM digits a CROSS JOIN digits b CROSS JOIN digits c CROSS JOIN digits d
                    """, account);
            String large = jdbc.queryForObject(planQuery, String.class, account, "Meeting", "Meeting", "Meeting");
            assertNotNull(small);
            assertNotNull(large);
            System.out.println("Phase 4 library EXPLAIN (1 row): " + small);
            System.out.println("Phase 4 library EXPLAIN (10001 rows): " + large);
        }
    }

    @Test
    void upgradesTheLibrarySchemaWithoutLosingNotesOrCalendarRelations() throws Exception {
        var database = PhaseTestContext.emptyMySql();
        String noteId;
        String ordinaryId;
        String seriesId;
        try (var legacy = database.start("--spring.flyway.target=0400", "--spring.profiles.active=local",
                "--agendo.demo.password=phase04-search-test", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(legacy);
            login(http, "a");
            var owner = http.as("a");
            var created = owner.json("POST", "/notes", Map.of("title", "Keep after migration"));
            assertEquals(201, created.status());
            noteId = created.text("/id");
            var ordinary = owner.json("POST", "/calendar/events",
                    Map.of("title", "Legacy event", "date", "2027-01-05", "allDay", true));
            assertEquals(201, ordinary.status(), ordinary.body().toString());
            ordinaryId = ordinary.text("/id");
            var series = owner.json("POST", "/calendar/events", Map.of("title", "Legacy series",
                    "date", "2027-01-05", "allDay", true, "recurrence", Map.of("type", "DAILY")));
            assertEquals(201, series.status(), series.body().toString());
            seriesId = series.text("/seriesId");
            var jdbc = PhaseTestContext.jdbc(legacy);
            for (String calendarId : java.util.List.of(ordinaryId, seriesId)) {
                assertEquals(1, jdbc.update("""
                        INSERT INTO relation(user_id,left_kind,left_id,right_kind,right_id,created_at)
                        SELECT id,'CALENDAR',?,'NOTE',?,UTC_TIMESTAMP(3)
                        FROM user_account WHERE login_name='phase01_a'
                        """, PosId.parse(calendarId).toJdbc(), PosId.parse(noteId).toJdbc()));
            }
        }
        try (var upgraded = database.start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-search-test", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(upgraded);
            var session = login(http, "a");
            assertEquals("Keep after migration", http.as("a").json("GET", "/notes/" + noteId, null).text("/title"));
            for (var endpoint : Map.of("CALENDAR_EVENT", ordinaryId, "CALENDAR_SERIES", seriesId).entrySet()) {
                var relations = http.as("a").json("GET",
                        "/relations?type=" + endpoint.getKey() + "&id=" + endpoint.getValue(), null);
                assertEquals(200, relations.status(), relations.body().toString());
                assertEquals(1, relations.body().path("items").size());
                assertEquals(endpoint.getKey(), relations.text("/items/0/relation/left/type"));
                assertEquals(noteId, relations.text("/items/0/relation/right/id"));
                assertEquals("ACTIVE", relations.text("/items/0/otherEndpointState"));
            }
            var asset = phasefixtures.AssetHttpFixtures.saveFile(upgraded, http, session);
            assertEquals(200, http.as("a").json("GET", "/assets/" + asset, null).status());
        }
    }

    @Test
    void forwardsTheOriginalCalendarSeriesRecycleId() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-search-test", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            login(http, "a");
            var user = http.as("a");
            var series = user.json("POST", "/calendar/events", Map.of("title", "Meeting series",
                    "date", "2027-01-05", "allDay", true, "recurrence", Map.of("type", "DAILY")));
            assertEquals(201, series.status(), series.body().toString());
            var removed = user.json("DELETE", "/calendar/series/" + series.text("/seriesId") + "/occurrences/1"
                    + "?scope=ENTIRE_SERIES&revision=" + series.text("/revision"), null);
            assertEquals(200, removed.status(), removed.body().toString());
            var list = user.json("GET", "/recycle-bin?type=CALENDAR_SERIES", null);
            assertEquals(200, list.status(), list.body().toString());
            assertEquals(removed.text("/recycleItemId"), list.text("/items/0/id"));
            var restored = user.json("POST", "/recycle-bin/CALENDAR_SERIES/" + list.text("/items/0/id")
                    + "/restore", Map.of("revision", list.text("/items/0/revision")));
            assertEquals(200, restored.status(), restored.body().toString());
            assertEquals("CALENDAR_SERIES", restored.text("/target/type"));
            assertEquals(series.text("/seriesId"), restored.text("/target/id"));
        }
    }

    @Test
    void delegatesDateAndStatusFiltersToTheCorrectOwner() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-search-test", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            login(http, "a");
            var a = http.as("a");
            var created = a.json("POST", "/todos", Map.of("title", "Meeting today",
                    "deadline", Map.of("type", "DATE", "date", "2099-11-24")));
            assertEquals(201, created.status(), created.body().toString());
            assertEquals(201, a.json("POST", "/todos", Map.of("title", "Meeting later",
                    "deadline", Map.of("type", "DATE", "date", "2099-11-25"))).status());
            var invalid = a.json("GET", "/search?type=TODO&q=%20", null);
            assertEquals(400, invalid.status(), invalid.body().toString());
            assertEquals("INVALID_REQUEST", invalid.text("/code"));
            var filtered = a.json("GET", "/search?type=TODO&q=%20Meeting%20&from=2099-11-24"
                    + "&to=2099-11-25&status=OPEN", null);
            assertEquals(200, filtered.status(), filtered.body().toString());
            assertEquals("TODO", filtered.text("/items/0/ref/type"));
            assertEquals(created.text("/id"), filtered.text("/items/0/ref/id"));
            assertEquals(1, filtered.body().path("items").size());
        }
    }

    @Test
    void cleanupIsRestartSafe() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(phasefixtures.AssetStorageFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase04-search-test",
                "--agendo.asset.purge-cron=* * * * * *", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var session = login(http, "a");
            var a = http.as("a");
            var asset = phasefixtures.AssetHttpFixtures.saveFile(app, http, session);
            var deleted = a.json("DELETE", "/assets/" + asset + "?revision=1", null);
            assertEquals(200, deleted.status());
            var base = "/recycle-bin/ASSET/" + deleted.text("/recycleItemId");
            var revision = deleted.text("/recycleRevision");
            var fixture = app.getBean(phasefixtures.AssetStorageFixture.ControllableStore.class);
            fixture.loseRemovalResponse = true;
            assertEquals(202, a.json("POST", base + "/purge", Map.of(
                    "revision", revision, "confirmed", true)).status());
            assertTrue(fixture.firstRemoval.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(409, a.json("POST", base + "/restore", Map.of("revision", revision)).status());
            fixture.loseRemovalResponse = false;
            int state = 409;
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
            while (state == 409 && System.nanoTime() < deadline) {
                Thread.sleep(100);
                state = a.json("POST", base + "/restore", Map.of("revision", revision)).status();
            }
            assertEquals(404, state);
        }
    }

    @Test
    void purgeRequiresExplicitConfirmationAndBlocksRestoreAfterAcceptance() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-search-test", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var session = login(http, "a");
            var a = http.as("a");
            var asset = phasefixtures.AssetHttpFixtures.saveFile(app, http, session);
            var deleted = a.json("DELETE", "/assets/" + asset + "?revision=1", null);
            assertEquals(200, deleted.status());
            var list = a.json("GET", "/recycle-bin?type=ASSET", null);
            assertEquals(200, list.status(), list.body().toString());
            assertEquals(asset, list.text("/items/0/target/id"));
            String revision = list.text("/items/0/revision");
            var base = "/recycle-bin/ASSET/" + list.text("/items/0/id");
            assertEquals(400, a.json("POST", base + "/purge", Map.of("revision", revision)).status());
            var purged = a.json("POST", base + "/purge", Map.of("revision", revision, "confirmed", true));
            assertEquals(202, purged.status(), purged.body().toString());
            assertEquals("DELETING", purged.text("/status"));
            assertEquals(409, a.json("POST", base + "/restore", Map.of("revision", revision)).status());
            assertEquals(404, a.json("GET", "/assets/" + asset + "/content", null).status());
        }
    }

    @Test
    void restoresTheSameNoteWithItsContent() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-search-test", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            login(http, "a");
            var a = http.as("a");
            var note = a.json("POST", "/notes", Map.of("title", "Restore me"));
            assertEquals(201, note.status());
            var notePath = "/notes/" + note.text("/id");
            var deleted = a.json("DELETE", notePath + "?revision=" + note.text("/revision"), null);
            assertEquals(200, deleted.status());
            var list = a.json("GET", "/recycle-bin?type=NOTE", null);
            assertEquals(200, list.status(), list.body().toString());
            assertEquals(deleted.text("/recycleItemId"), list.text("/items/0/id"));
            var restored = a.json("POST", "/recycle-bin/NOTE/" + list.text("/items/0/id") + "/restore",
                    Map.of("revision", list.text("/items/0/revision")));
            assertEquals(200, restored.status());
            assertEquals(note.text("/id"), restored.text("/target/id"));
            assertEquals("Restore me", a.json("GET", notePath, null).text("/title"));
        }
    }

    @Test
    void searchHidesRecycledAndForeignNotesAndKeepsStablePages() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-search-test", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            login(http, "a");
            login(http, "b");
            var a = http.as("a");
            var first = a.json("POST", "/notes", Map.of("title", "Meeting older"));
            var second = a.json("POST", "/notes", Map.of("title", "Meeting newer"));
            var removed = a.json("POST", "/notes", Map.of("title", "Meeting recycled"));
            assertEquals(200, a.json("DELETE", "/notes/" + removed.text("/id")
                    + "?revision=" + removed.text("/revision"), null).status());
            assertEquals(201, http.as("b").json("POST", "/notes", Map.of("title", "Meeting foreign")).status());
            var query = "/search?type=NOTE&q=Meeting&limit=1";
            var page = a.json("GET", query, null);
            assertEquals(200, page.status(), page.body().toString());
            assertEquals("NOTE", page.text("/items/0/ref/type"));
            assertEquals(second.text("/id"), page.text("/items/0/ref/id"));
            var next = a.json("GET", query + "&cursor=" + page.text("/nextCursor"), null);
            assertEquals(200, next.status(), next.body().toString());
            assertEquals(first.text("/id"), next.text("/items/0/ref/id"));
            assertTrue(next.body().path("nextCursor").isNull());
            assertEquals(400, a.json("GET", query + "&from=2026-11-24", null).status());
        }
    }

    private static PhaseHttp.Reply login(PhaseHttp http, String account) throws Exception {
        var result = http.as(account).json("POST", "/session",
                Map.of("username", "phase01_" + account, "password", "phase04-search-test"));
        assertEquals(200, result.status());
        return result;
    }
}
