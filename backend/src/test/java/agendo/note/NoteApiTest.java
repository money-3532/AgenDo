package agendo.note;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static phasefixtures.AssetHttpFixtures.saveFile;

class NoteApiTest {
    private static final String PASSWORD = "phase04-note-test-only";

    @TempDir
    Path files;

    @Test
    void recycledNoteStillProtectsItsFile() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var asset = saveFile(app, http, login(http, "a"));
            var user = http.as("a");
            var note = user.json("POST", "/notes", Map.of("title", "Reference",
                    "body", List.of(Map.of("type", "ATTACHMENT", "assetId", asset))));
            var notePath = "/notes/" + note.text("/id");
            var deleted = user.json("DELETE", notePath + "?revision=" + note.text("/revision"), null);
            assertEquals(200, deleted.status());
            var assetPath = "/assets/" + asset;
            String revision = user.json("GET", assetPath, null).text("/revision");
            var result = user.json("DELETE", assetPath + "?revision=" + revision, null);
            assertEquals(409, result.status(), result.body().toString());
            assertEquals("ASSET_IN_USE", result.text("/code"));
            var references = user.json("GET", assetPath + "/references", null);
            assertEquals("NOTE_ATTACHMENT", references.text("/items/0/kind"));
            assertTrue(references.body().at("/items/0/inRecycleBin").asBoolean());
            var detached = user.json("DELETE", notePath + "/attachments/" + asset
                    + "?revision=" + deleted.text("/revision"), null);
            assertEquals(200, detached.status());
            assertEquals(200, user.json("DELETE", assetPath + "?revision=" + revision, null).status());
            assertEquals(404, user.json("GET", assetPath, null).status());
        }
    }

    @Test
    void removesAnAttachmentFromARecycledNoteWithoutRestoringIt() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var session = login(http, "a");
            var asset = saveFile(app, http, session);
            var user = http.as("a");
            var created = user.json("POST", "/notes", Map.of("title", "Reference", "body", List.of(
                    Map.of("type", "PARAGRAPH", "runs", List.of(Map.of("text", "Keep this"))),
                    Map.of("type", "ATTACHMENT", "assetId", asset))));
            assertEquals(201, created.status(), created.body().toString());
            var path = "/notes/" + created.text("/id");
            var deleted = user.json("DELETE", path + "?revision=" + created.text("/revision"), null);
            assertEquals(200, deleted.status(), deleted.body().toString());
            var detachPath = path + "/attachments/" + asset;
            var detached = user.json("DELETE", detachPath + "?revision=" + deleted.text("/revision"), null);
            assertEquals(200, detached.status(), detached.body().toString());
            assertTrue(detached.body().path("changed").asBoolean());
            assertEquals(404, user.json("GET", path, null).status());
            assertEquals(200, user.json("GET", "/assets/" + asset, null).status());
            var repeated = user.json("DELETE", detachPath + "?revision=" + detached.text("/revision"), null);
            assertEquals(200, repeated.status(), repeated.body().toString());
            assertFalse(repeated.body().path("changed").asBoolean());
            assertEquals(detached.text("/revision"), repeated.text("/revision"));
        }
    }

    @Test
    void rejectsInvalidNodesAndMoreThanFiveHundredNodes() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            login(http, "a");
            var user = http.as("a");
            var node = Map.of("type", "PARAGRAPH", "runs", List.of());
            var accepted = user.json("POST", "/notes", Map.of("title", "Limit",
                    "body", java.util.Collections.nCopies(500, node)));
            assertEquals(201, accepted.status(), accepted.body().toString());
            var path = "/notes/" + accepted.text("/id");
            for (var rejected : List.of(java.util.Collections.nCopies(501, node),
                    List.of(Map.of("type", "IFRAME")))) {
                var response = user.json("PATCH", path, Map.of("revision", accepted.text("/revision"),
                        "body", rejected));
                assertEquals(422, response.status(), response.body().toString());
            }
            assertEquals(accepted.body(), user.json("GET", path, null).body());
        }
    }

    @Test
    void onlyOwnedAttachmentsCanChangeTheBody() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var a = login(http, "a");
            var b = login(http, "b");
            var owned = saveFile(app, http, a);
            var foreign = saveFile(app, http, b);
            var user = http.as("a");
            var note = user.json("POST", "/notes", Map.of("title", "Attachments"));
            var path = "/notes/" + note.text("/id");
            var saved = user.json("PATCH", path, Map.of("revision", note.text("/revision"),
                    "body", List.of(Map.of("type", "ATTACHMENT", "assetId", owned))));
            assertEquals(200, saved.status(), saved.body().toString());
            assertEquals(owned, saved.text("/body/0/assetId"));
            assertEquals(404, user.json("PATCH", path, Map.of("revision", saved.text("/revision"),
                    "body", List.of(Map.of("type", "ATTACHMENT", "assetId", foreign)))).status());
            assertEquals(saved.body(), user.json("GET", path, null).body());
        }
    }

    private static PhaseHttp.Reply login(PhaseHttp http, String account) throws Exception {
        var reply = http.as(account).json("POST", "/session",
                Map.of("username", "phase01_" + account, "password", PASSWORD));
        assertEquals(200, reply.status(), reply.body().toString());
        return reply;
    }

    @Test
    void emptyAndRichBodyRoundTrip() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var user = http.as("a");
            assertEquals(200, user.json("POST", "/session", Map.of(
                    "username", "phase01_a", "password", PASSWORD)).status());
            var created = user.json("POST", "/notes", Map.of("title", "Meeting"));
            assertEquals(201, created.status(), created.body().toString());
            assertTrue(created.body().path("body").isArray());
            assertEquals(0, created.body().path("body").size());
            String id = created.text("/id");
            var body = List.of(
                    Map.of("type", "PARAGRAPH", "runs", List.of(Map.of("text", "Quarterly review",
                            "marks", List.of("BOLD"), "href", "https://example.test/meeting"))),
                    Map.of("type", "CHECKLIST", "items",
                            List.of(Map.of("checked", true, "runs", List.of(Map.of("text", "Prepare notes"))))));
            var update = user.json("PATCH", "/notes/" + id, Map.of(
                    "revision", created.text("/revision"), "body", body));
            assertEquals(200, update.status(), update.body().toString());
            assertEquals("Quarterly review", update.text("/body/0/runs/0/text"));
            assertEquals(update.body(), user.json("GET", "/notes/" + id, null).body());
            assertEquals(id, user.json("GET", "/notes?q=Quarterly", null).text("/items/0/id"));
        }
    }
}
