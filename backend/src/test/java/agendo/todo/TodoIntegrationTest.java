package agendo.todo;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TodoIntegrationTest {
    @Test
    void restoresTheSameTodoAndKeepsOnlyTheRightRelationsAfterPurge() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase02-integration-test")) {
            var http = new PhaseHttp(app);
            login(http, "a");
            login(http, "b");
            var owner = http.as("a");
            var note = owner.json("POST", "/notes", Map.of("title", "关联笔记"));
            assertEquals(201, note.status());
            var second = owner.json("POST", "/notes", Map.of("title", "解除关联的笔记"));
            assertEquals(201, second.status());
            var todo = owner.json("POST", "/todos", Map.of("title", "联调待办", "links", List.of(
                    Map.of("type", "NOTE", "id", note.text("/id")),
                    Map.of("type", "NOTE", "id", second.text("/id")))));
            assertEquals(201, todo.status(), todo.body().toString());
            var id = todo.text("/id");
            var noteRelations = "/relations?type=NOTE&id=" + note.text("/id");
            var secondRelations = "/relations?type=NOTE&id=" + second.text("/id");
            var related = owner.json("GET", noteRelations, null);
            assertEquals(200, related.status(), related.body().toString());
            assertEquals("ACTIVE", related.text("/items/0/otherEndpointState"));
            var removedRelation = owner.json("GET", secondRelations, null).text("/items/0/relation/id");
            var recycle = "/recycle-bin/TODO/" + id;
            var removed = owner.json("DELETE", "/todos/" + id + "?revision=" + todo.text("/revision"), null);
            assertEquals(200, removed.status());
            assertEquals(id, owner.json("GET", "/recycle-bin?type=TODO", null).text("/items/0/target/id"));
            assertEquals("IN_RECYCLE_BIN", owner.json("GET", noteRelations, null)
                    .text("/items/0/otherEndpointState"));
            assertEquals(204, owner.json("DELETE", "/relations/" + removedRelation, null).status());
            var removedNote = owner.json("DELETE", "/notes/" + note.text("/id")
                    + "?revision=" + note.text("/revision"), null);
            assertEquals(200, removedNote.status());
            var restored = owner.json("POST", recycle + "/restore", Map.of("revision", removed.text("/recycleRevision")));
            assertEquals(200, restored.status(), restored.body().toString());
            assertEquals(id, restored.text("/target/id"));
            assertEquals("NOTE", restored.text("/unavailableReferences/0/type"));
            assertEquals(note.text("/id"), restored.text("/unavailableReferences/0/id"));
            assertEquals(200, owner.json("POST", "/recycle-bin/NOTE/" + removedNote.text("/recycleItemId") + "/restore",
                    Map.of("revision", removedNote.text("/recycleRevision"))).status());
            assertEquals(0, owner.json("GET", secondRelations, null).body().path("items").size());
            assertEquals("ACTIVE", owner.json("GET", noteRelations, null).text("/items/0/otherEndpointState"));

            var recycled = owner.json("DELETE", "/todos/" + id + "?revision=" + restored.text("/revision"), null);
            assertEquals(200, recycled.status());
            var revision = recycled.text("/recycleRevision");
            assertEquals(400, owner.json("POST", recycle + "/purge", Map.of("revision", revision)).status());
            assertEquals(409, owner.json("POST", recycle + "/purge",
                    Map.of("revision", restored.text("/revision"), "confirmed", true)).status());
            assertEquals(404, http.as("b").json("POST", recycle + "/purge",
                    Map.of("revision", revision, "confirmed", true)).status());
            var purged = owner.json("POST", recycle + "/purge", Map.of("revision", revision, "confirmed", true));
            assertEquals(204, purged.status(), purged.body().toString());
            assertEquals(404, owner.json("POST", recycle + "/restore", Map.of("revision", revision)).status());
            var missing = owner.json("GET", noteRelations, null);
            assertEquals("TODO", missing.text("/items/0/unavailable/type"));
            assertEquals("PERMANENTLY_DELETED", missing.text("/items/0/unavailable/reason"));
            assertTrue(missing.body().at("/items/0/relation").isMissingNode());
            assertEquals(200, owner.json("GET", "/notes/" + note.text("/id"), null).status());
        }
    }

    @Test
    void searchesRealTodosByDescriptionDeadlineAndStateWithIsolatedPages() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase02-integration-test")) {
            var http = new PhaseHttp(app);
            login(http, "a");
            login(http, "b");
            var owner = http.as("a");
            var other = http.as("b");
            var first = create(http, "a", "提纲", "会议资料", "2090-11-26");
            var second = create(http, "a", "草稿", "会议材料", "2090-11-27");
            create(http, "a", "旧文档", "会议记录", "2090-11-25");
            create(http, "b", "私人文档", "会议记录", "2090-11-26");
            var done = create(http, "a", "已提交", "会议记录", "2090-11-26");
            assertEquals(200, owner.json("POST", "/todos/" + done.text("/id") + "/state",
                    Map.of("revision", done.text("/revision"), "action", "COMPLETE")).status());
            var recycled = create(http, "a", "废稿", "会议记录", "2090-11-26");
            assertEquals(200, owner.json("DELETE", "/todos/" + recycled.text("/id")
                    + "?revision=" + recycled.text("/revision"), null).status());

            var query = "/search?type=TODO&q=%E4%BC%9A%E8%AE%AE&from=2090-11-26&to=2090-11-28&limit=1";
            var page = owner.json("GET", query + "&status=OPEN", null);
            assertEquals(200, page.status(), page.body().toString());
            assertEquals(first.text("/id"), page.text("/items/0/ref/id"));
            var next = "&cursor=" + page.text("/nextCursor");
            var secondPage = owner.json("GET", query + "&status=OPEN" + next, null);
            assertEquals(second.text("/id"), secondPage.text("/items/0/ref/id"));
            assertTrue(secondPage.body().path("nextCursor").isNull());
            assertEquals(400, other.json("GET", query + "&status=OPEN" + next, null).status());
            assertEquals(400, owner.json("GET", query + next, null).status());
            assertEquals(done.text("/id"), owner.json("GET", query + "&status=COMPLETED", null)
                    .text("/items/0/ref/id"));
            assertEquals(3, owner.json("GET", query.replace("limit=1", "limit=10"), null)
                    .body().path("items").size());
        }
    }

    private static void login(PhaseHttp http, String user) throws Exception {
        assertEquals(200, http.as(user).json("POST", "/session",
                Map.of("username", "phase01_" + user, "password", "phase02-integration-test")).status());
    }

    private static PhaseHttp.Reply create(PhaseHttp http, String user, String title, String description, String date)
            throws Exception {
        var created = http.as(user).json("POST", "/todos", Map.of("title", title, "description", description,
                "deadline", Map.of("type", "DATE", "date", date)));
        assertEquals(201, created.status(), created.body().toString());
        return created;
    }
}
