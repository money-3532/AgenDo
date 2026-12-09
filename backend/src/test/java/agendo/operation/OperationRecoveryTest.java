package agendo.operation;

import agendo.asset.service.AssetService;
import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import agendo.user.service.UserSessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import phasefixtures.OperationActionsFixture;

import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OperationRecoveryTest {
    @Test
    void undoKeepsIndependentSuccessWhenAReverseStepFails() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", headers,
                    Map.of("steps", List.of(step("fails"), step("survives"))));
            assertEquals(201, preview.status(), preview.body().toString());
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var completed = finished(client, path);
            assertEquals("SUCCEEDED", completed.text("/steps/1/status"));
            String failed = "/todos/" + completed.text("/steps/0/output/target/id");
            String successful = "/todos/" + completed.text("/steps/1/output/target/id");
            var undo = client.json("POST", path + "/undo-preview", Map.of("revision", completed.text("/revision")));
            assertEquals("survives", undo.text("/steps/0/stepId"));
            var database = PhaseTestContext.jdbc(application);
            database.execute("""
                    CREATE TRIGGER fail_second_reversal BEFORE INSERT ON execution_receipt FOR EACH ROW
                    BEGIN
                        IF NEW.direction='REVERSE' AND NEW.step_no=1 THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'synthetic fault after an independent reversal';
                        END IF;
                    END
                    """);
            var confirm = client.json("POST", path + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint")));
            assertEquals(202, confirm.status(), confirm.body().toString());
            assertEquals(404, client.json("GET", successful, null).status());
            assertEquals(200, client.json("GET", failed, null).status());

            database.execute("DROP TRIGGER fail_second_reversal");
            var next = client.json("POST", path + "/undo-preview", Map.of("revision", confirm.text("/revision")));
            assertEquals(1, next.body().path("steps").size(), next.body().toString());
            assertEquals("fails", next.text("/steps/0/stepId"));
            assertEquals(202, client.json("POST", path + "/undo-confirm", Map.of("revision", next.text("/revision"),
                    "undoBatchId", next.text("/undoBatchId"), "fingerprint", next.text("/fingerprint"))).status());
            assertEquals(404, client.json("GET", failed, null).status());
            assertEquals("false", client.json("GET", path, null).text("/undoAvailable"));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "TODO_DELETE, /todos",
            "NOTE_DELETE, /notes",
            "CALENDAR_DELETE, /calendar/events"
    })
    void undoRestoresAnObjectSoftDeletedByThePlan(String action, String collection) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var fields = new HashMap<String, Object>();
            fields.put("title", "需要恢复的事项");
            if ("CALENDAR_DELETE".equals(action)) {
                fields.put("date", "2099-12-10");
                fields.put("allDay", true);
            }
            var created = client.json("POST", collection, fields);
            assertEquals(201, created.status(), created.body().toString());
            String itemPath = collection + "/" + created.text("/id");
            var path = executeOneStep(client, action, Map.of("id", created.text("/id"), "revision", created.text("/revision")));
            var completed = finished(client, path);
            assertEquals("SUCCEEDED", completed.text("/steps/0/status"));
            assertEquals(404, client.json("GET", itemPath, null).status());

            var undo = client.json("POST", path + "/undo-preview", Map.of("revision", completed.text("/revision")));
            assertEquals(200, undo.status(), undo.body().toString());
            assertEquals(created.text("/id"), undo.text("/steps/0/target/id"));
            var confirmation = Map.of("revision", undo.text("/revision"), "undoBatchId", undo.text("/undoBatchId"),
                    "fingerprint", undo.text("/fingerprint"));
            assertEquals(202, client.json("POST", path + "/undo-confirm", confirmation).status());
            var restored = client.json("GET", itemPath, null);
            assertEquals(200, restored.status(), restored.body().toString());
            assertEquals("需要恢复的事项", restored.text("/title"));
            assertEquals(202, client.json("POST", path + "/undo-confirm", confirmation).status());
            assertEquals(restored.text("/revision"), client.json("GET", itemPath, null).text("/revision"));
        }
    }

    @Test
    void partialUndoCanRecheckOnlyThePreviouslyBlockedStep() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", headers,
                    Map.of("steps", List.of(step("available"), step("referenced"))));
            assertEquals(201, preview.status(), preview.body().toString());
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var completed = finished(client, path);
            String available = completed.text("/steps/0/output/target/id");
            String referenced = completed.text("/steps/1/output/target/id");
            var note = client.json("POST", "/notes", Map.of("title", "后加的关联"));
            var link = client.json("POST", "/relations", Map.of(
                    "left", Map.of("type", "TODO", "id", referenced),
                    "right", Map.of("type", "NOTE", "id", note.text("/id"))));
            assertEquals(201, link.status(), link.body().toString());

            var first = client.json("POST", path + "/undo-preview", Map.of("revision", completed.text("/revision")));
            assertEquals("available", first.text("/steps/0/stepId"));
            assertEquals("referenced", first.text("/conflicts/0/stepId"));
            var firstConfirmation = client.json("POST", path + "/undo-confirm", Map.of("revision", first.text("/revision"),
                    "undoBatchId", first.text("/undoBatchId"), "fingerprint", first.text("/fingerprint")));
            assertEquals(202, firstConfirmation.status());
            assertEquals(404, client.json("GET", "/todos/" + available, null).status());
            assertEquals(200, client.json("GET", "/todos/" + referenced, null).status());
            assertEquals(204, client.json("DELETE", "/relations/" + link.text("/id"), null).status());

            var next = client.json("POST", path + "/undo-preview", Map.of("revision", firstConfirmation.text("/revision")));
            assertEquals(200, next.status(), next.body().toString());
            assertEquals(1, next.body().path("steps").size());
            assertEquals("referenced", next.text("/steps/0/stepId"));
            assertEquals(202, client.json("POST", path + "/undo-confirm", Map.of("revision", next.text("/revision"),
                    "undoBatchId", next.text("/undoBatchId"), "fingerprint", next.text("/fingerprint"))).status());
            assertEquals(404, client.json("GET", "/todos/" + referenced, null).status());
            assertEquals("false", client.json("GET", path, null).text("/undoAvailable"));
        }
    }

    @Test
    void undoRestoresOnlyTheDeletedOccurrenceOfASeries() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var series = client.json("POST", "/calendar/events", Map.of("title", "重复日程", "date", "2027-03-10",
                    "allDay", true, "recurrence", Map.of("type", "DAILY")));
            assertEquals(201, series.status(), series.body().toString());
            String occurrences = "/calendar/series/" + series.text("/seriesId") + "/occurrences/";
            var path = executeOneStep(client, "CALENDAR_DELETE", Map.of("seriesId", series.text("/seriesId"),
                    "occurrenceNo", "1", "revision", series.text("/revision"), "scope", "THIS"));
            var completed = finished(client, path);
            assertEquals("SUCCEEDED", completed.text("/steps/0/status"));
            assertEquals(404, client.json("GET", occurrences + "1", null).status());
            assertEquals(200, client.json("GET", occurrences + "2", null).status());

            var undo = client.json("POST", path + "/undo-preview", Map.of("revision", completed.text("/revision")));
            assertEquals("CALENDAR_SERIES", undo.text("/steps/0/target/type"), undo.body().toString());
            assertEquals(202, client.json("POST", path + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint"))).status());
            assertEquals("2027-03-10", client.json("GET", occurrences + "1", null).text("/date"));
            assertEquals("2027-03-11", client.json("GET", occurrences + "2", null).text("/date"));
        }
    }

    @Test
    void undoRecyclesTheWholeSeriesCreatedByThePlan() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var path = executeOneStep(client, "CALENDAR_CREATE", Map.of("title", "计划新增系列", "date", "2027-03-10",
                    "allDay", true, "recurrence", Map.of("type", "DAILY")));
            var completed = finished(client, path);
            assertEquals("SUCCEEDED", completed.text("/steps/0/status"));
            var undo = client.json("POST", path + "/undo-preview", Map.of("revision", completed.text("/revision")));
            assertEquals("CALENDAR_SERIES", undo.text("/steps/0/target/type"), undo.body().toString());
            String series = undo.text("/steps/0/target/id");
            String occurrences = "/calendar/series/" + series + "/occurrences/";
            assertEquals(200, client.json("GET", occurrences + "1", null).status());
            assertEquals(200, client.json("GET", occurrences + "2", null).status());
            assertEquals(202, client.json("POST", path + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint"))).status());
            assertEquals(404, client.json("GET", occurrences + "1", null).status());
            assertEquals(404, client.json("GET", occurrences + "2", null).status());
            var recycle = client.json("GET", "/recycle-bin?type=CALENDAR_SERIES", null);
            assertEquals(series, recycle.text("/items/0/target/id"));
            assertEquals("ENTIRE_SERIES", recycle.text("/items/0/scope"));
        }
    }

    @ParameterizedTest
    @CsvSource({"TODO_UPDATE, /todos", "NOTE_UPDATE, /notes"})
    void aRevisionPreservingEditDoesNotReplaceThePreviousUndoShortcut(String action, String collection) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var unchanged = client.json("POST", collection, Map.of("title", "保持原值"));
            assertEquals(201, unchanged.status(), unchanged.body().toString());
            String previous = executeOneStep(client, "NOTE_CREATE", Map.of("title", "最后一次真实变更"));
            assertEquals("true", finished(client, previous).text("/undoAvailable"));
            String repeated = executeOneStep(client, action, Map.of("id", unchanged.text("/id"),
                    "revision", unchanged.text("/revision"), "changes", Map.of("title", "保持原值")));
            var result = finished(client, repeated);
            assertEquals("SUCCEEDED", result.text("/steps/0/status"));
            assertEquals("false", result.text("/steps/0/output/changed"));
            assertEquals("true", client.json("GET", previous, null).text("/undoAvailable"));
        }
    }

    @ParameterizedTest
    @CsvSource({"TODO_UPDATE, /todos", "NOTE_UPDATE, /notes", "CALENDAR_UPDATE, /calendar/events"})
    void undoRestoresOnlyTheFieldsChangedByThePlan(String action, String collection) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var fields = new HashMap<String, Object>();
            fields.put("title", "用户原有标题");
            if ("CALENDAR_UPDATE".equals(action)) {
                fields.put("date", "2027-03-10");
                fields.put("allDay", true);
            }
            var created = client.json("POST", collection, fields);
            assertEquals(201, created.status(), created.body().toString());
            String target = collection + "/" + created.text("/id");
            String operation = executeOneStep(client, action, Map.of("id", created.text("/id"),
                    "revision", created.text("/revision"), "changes", Map.of("title", "计划更新标题")));
            var completed = finished(client, operation);
            assertEquals("SUCCEEDED", completed.text("/steps/0/status"));
            assertEquals("计划更新标题", client.json("GET", target, null).text("/title"));
            var preview = client.json("POST", operation + "/undo-preview", Map.of("revision", completed.text("/revision")));
            assertEquals(created.text("/id"), preview.text("/steps/0/target/id"), preview.body().toString());
            assertEquals(202, client.json("POST", operation + "/undo-confirm", Map.of("revision", preview.text("/revision"),
                    "undoBatchId", preview.text("/undoBatchId"), "fingerprint", preview.text("/fingerprint"))).status());
            assertEquals("用户原有标题", client.json("GET", target, null).text("/title"));

            var current = client.json("GET", target, null);
            String next = executeOneStep(client, action, Map.of("id", created.text("/id"), "revision", current.text("/revision"),
                    "changes", Map.of("title", "计划再次更新")));
            var nextComplete = finished(client, next);
            assertEquals("SUCCEEDED", nextComplete.text("/steps/0/status"));
            current = client.json("GET", target, null);
            var manual = client.json("PATCH", target, Map.of("revision", current.text("/revision"), "title", "用户接着编辑"));
            assertEquals(200, manual.status(), manual.body().toString());
            var protectedPreview = client.json("POST", next + "/undo-preview", Map.of("revision", nextComplete.text("/revision")));
            assertEquals("change", protectedPreview.text("/conflicts/0/stepId"));
            assertEquals("用户接着编辑", client.json("GET", target, null).text("/title"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void undoRemovesThePlansOwnRelationBeforeRecyclingItsObject(boolean recurring) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var note = client.json("POST", "/notes", Map.of("title", "应保留的已有备忘录"));
            assertEquals(201, note.status(), note.body().toString());
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var relation = Map.of("stepId", "link", "action", "RELATION_CREATE", "dependsOn", List.of("created"),
                    "args", Map.of("left", Map.of("fromStep", "created", "output", "target"),
                            "right", Map.of("type", "NOTE", "id", note.text("/id"))));
            var creation = recurring ? Map.of("stepId", "created", "action", "CALENDAR_CREATE", "dependsOn", List.of(),
                    "args", Map.of("title", "计划新增系列", "date", "2027-03-10", "allDay", true,
                            "recurrence", Map.of("type", "DAILY"))) : step("created");
            var preview = client.http().raw("POST", "/operations", headers,
                    Map.of("steps", List.of(creation, relation)));
            assertEquals(201, preview.status(), preview.body().toString());
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var complete = finished(client, path);
            assertEquals("SUCCEEDED", complete.text("/steps/0/status"), complete.body().toString());
            assertEquals("SUCCEEDED", complete.text("/steps/1/status"), complete.body().toString());
            String id = complete.text("/steps/0/output/target/id");
            String created = recurring ? "/calendar/series/" + id + "/occurrences/1" : "/todos/" + id;
            String links = "/relations?type=NOTE&id=" + note.text("/id");
            assertEquals(1, client.json("GET", links, null).body().path("items").size());

            var undo = client.json("POST", path + "/undo-preview", Map.of("revision", complete.text("/revision")));
            assertEquals("link", undo.text("/steps/0/stepId"), undo.body().toString());
            assertEquals("created", undo.text("/steps/1/stepId"), undo.body().toString());
            assertEquals(202, client.json("POST", path + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint"))).status());
            assertEquals(404, client.json("GET", created, null).status());
            assertEquals(0, client.json("GET", links, null).body().path("items").size());
            assertEquals(200, client.json("GET", "/notes/" + note.text("/id"), null).status());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void undoRestoresTheOriginalValueAfterTwoEditsOfTheSameNote(boolean interruptEarlierReversal) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var note = client.json("POST", "/notes", Map.of("title", "计划执行前"));
            assertEquals(201, note.status(), note.body().toString());
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var first = Map.of("stepId", "first", "action", "NOTE_UPDATE", "dependsOn", List.of(),
                    "args", Map.of("id", note.text("/id"), "revision", note.text("/revision"),
                            "changes", Map.of("title", "第一次修改")));
            var second = Map.of("stepId", "second", "action", "NOTE_UPDATE", "dependsOn", List.of("first"),
                    "args", Map.of("id", Map.of("fromStep", "first", "output", "target"),
                            "changes", Map.of("title", "第二次修改")));
            var preview = client.http().raw("POST", "/operations", headers, Map.of("steps", List.of(first, second)));
            assertEquals(201, preview.status(), preview.body().toString());
            String operation = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", operation + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var complete = finished(client, operation);
            assertEquals("SUCCEEDED", complete.text("/steps/0/status"));
            assertEquals("SUCCEEDED", complete.text("/steps/1/status"));
            String item = "/notes/" + note.text("/id");
            assertEquals("第二次修改", client.json("GET", item, null).text("/title"));

            var undo = client.json("POST", operation + "/undo-preview", Map.of("revision", complete.text("/revision")));
            assertEquals("second", undo.text("/steps/0/stepId"), undo.body().toString());
            assertEquals("first", undo.text("/steps/1/stepId"), undo.body().toString());
            var database = PhaseTestContext.jdbc(application);
            if (interruptEarlierReversal) {
                database.execute("""
                        CREATE TRIGGER fail_earlier_edit_reversal BEFORE INSERT ON execution_receipt FOR EACH ROW
                        BEGIN
                            IF NEW.direction='REVERSE' AND NEW.step_no=1 THEN
                                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'synthetic fault while reversing earlier edit';
                            END IF;
                        END
                        """);
            }
            var confirmed = client.json("POST", operation + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint")));
            assertEquals(202, confirmed.status(), confirmed.body().toString());
            if (interruptEarlierReversal) {
                assertEquals("第一次修改", client.json("GET", item, null).text("/title"));
                database.execute("DROP TRIGGER fail_earlier_edit_reversal");
                var remaining = client.json("POST", operation + "/undo-preview",
                        Map.of("revision", confirmed.text("/revision")));
                assertEquals(1, remaining.body().path("steps").size(), remaining.body().toString());
                assertEquals("first", remaining.text("/steps/0/stepId"));
                assertEquals(202, client.json("POST", operation + "/undo-confirm", Map.of("revision", remaining.text("/revision"),
                        "undoBatchId", remaining.text("/undoBatchId"), "fingerprint", remaining.text("/fingerprint"))).status());
            }
            assertEquals("计划执行前", client.json("GET", item, null).text("/title"));
            assertEquals("false", client.json("GET", operation, null).text("/undoAvailable"));
        }
    }

    @Test
    void undoRestoresThePriorTodoState() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var todo = client.json("POST", "/todos", Map.of("title", "恢复原状态的待办"));
            assertEquals(201, todo.status(), todo.body().toString());
            String item = "/todos/" + todo.text("/id");
            String operation = executeOneStep(client, "TODO_SET_STATE", Map.of("id", todo.text("/id"),
                    "revision", todo.text("/revision"), "action", "COMPLETE"));
            var complete = finished(client, operation);
            assertEquals("SUCCEEDED", complete.text("/steps/0/status"));
            assertEquals("COMPLETED", client.json("GET", item, null).text("/status"));
            var undo = client.json("POST", operation + "/undo-preview", Map.of("revision", complete.text("/revision")));
            assertEquals(todo.text("/id"), undo.text("/steps/0/target/id"), undo.body().toString());
            assertEquals(202, client.json("POST", operation + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint"))).status());
            assertEquals("OPEN", client.json("GET", item, null).text("/status"));
        }
    }

    @Test
    void assetMetadataUndoProtectsAnAttachmentAddedAfterPreview(@TempDir Path files) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start("--agendo.files.root=" + files)) {
            var client = OperationConfirmationTest.client(application);
            String cookie = client.headers().get("Cookie").substring("JSESSIONID=".length());
            var actor = application.getBean(UserSessionService.class).fromCookie(cookie).orElseThrow().session().actor();
            var assets = application.getBean(AssetService.class);
            var pixel = Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jvVsAAAAASUVORK5CYII=");
            var staged = assets.stage(actor, "sample.png", UUID.randomUUID(), pixel);
            var saved = assets.save(actor, staged.id(), UUID.randomUUID(), null, null, List.of(), true).asset();
            String asset = "/assets/" + saved.id().decimal();
            String operation = executeOneStep(client, "ASSET_UPDATE", Map.of("id", saved.id().decimal(),
                    "revision", saved.revision().decimal(), "changes", Map.of("displayName", "计划改名", "purpose", "计划填写用途")));
            var complete = finished(client, operation);
            assertEquals("SUCCEEDED", complete.text("/steps/0/status"));
            var preview = client.json("POST", operation + "/undo-preview", Map.of("revision", complete.text("/revision")));
            assertEquals("ASSET", preview.text("/steps/0/target/type"));
            var note = client.json("POST", "/notes", Map.of("title", "后来加入附件",
                    "body", List.of(Map.of("type", "ATTACHMENT", "assetId", saved.id().decimal()))));
            assertEquals(201, note.status(), note.body().toString());
            var blocked = client.json("POST", operation + "/undo-confirm", Map.of("revision", preview.text("/revision"),
                    "undoBatchId", preview.text("/undoBatchId"), "fingerprint", preview.text("/fingerprint")));
            assertEquals("UNDO_CONFLICT", blocked.text("/code"), blocked.body().toString());
            assertEquals("计划改名", client.json("GET", asset, null).text("/displayName"));
            var detached = client.json("PATCH", "/notes/" + note.text("/id"),
                    Map.of("revision", note.text("/revision"), "body", List.of()));
            assertEquals(200, detached.status(), detached.body().toString());

            var ready = client.json("POST", operation + "/undo-preview", Map.of("revision", preview.text("/revision")));
            assertEquals(202, client.json("POST", operation + "/undo-confirm", Map.of("revision", ready.text("/revision"),
                    "undoBatchId", ready.text("/undoBatchId"), "fingerprint", ready.text("/fingerprint"))).status());
            var restored = client.json("GET", asset, null);
            assertEquals("sample.png", restored.text("/displayName"));
            assertTrue(restored.body().path("purpose").isNull());
        }
    }

    @Test
    void anExistingRelationDoesNotReplaceThePreviousUndoShortcut() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var todo = client.json("POST", "/todos", Map.of("title", "已有关系的待办"));
            var note = client.json("POST", "/notes", Map.of("title", "已有关系的备忘录"));
            assertEquals(201, todo.status(), todo.body().toString());
            assertEquals(201, note.status(), note.body().toString());
            var relation = Map.of("left", Map.of("type", "TODO", "id", todo.text("/id")),
                    "right", Map.of("type", "NOTE", "id", note.text("/id")));
            assertEquals(201, client.json("POST", "/relations", relation).status());

            String previous = executeOneStep(client, "NOTE_CREATE", Map.of("title", "最近一次真实变更"));
            assertEquals("true", finished(client, previous).text("/undoAvailable"));
            String repeated = executeOneStep(client, "RELATION_CREATE", relation);
            var result = finished(client, repeated);
            assertEquals("SUCCEEDED", result.text("/steps/0/status"));
            assertEquals("false", result.text("/steps/0/output/changed"));
            assertEquals("true", client.json("GET", previous, null).text("/undoAvailable"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void undoReversesTheExactRelationshipChangedByThePlan(boolean planCreatesRelation) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var todo = client.json("POST", "/todos", Map.of("title", "关联待办"));
            var note = client.json("POST", "/notes", Map.of("title", "关联备忘录"));
            assertEquals(201, todo.status(), todo.body().toString());
            assertEquals(201, note.status(), note.body().toString());
            String relations = "/relations?type=TODO&id=" + todo.text("/id");
            var pair = Map.of("left", Map.of("type", "TODO", "id", todo.text("/id")),
                    "right", Map.of("type", "NOTE", "id", note.text("/id")));
            String operation;
            String expectedId;
            if (planCreatesRelation) {
                operation = executeOneStep(client, "RELATION_CREATE", pair);
                assertEquals("SUCCEEDED", finished(client, operation).text("/steps/0/status"));
                expectedId = client.json("GET", relations, null).text("/items/0/relation/id");
                assertTrue(!expectedId.isBlank());
            } else {
                var manual = client.json("POST", "/relations", pair);
                assertEquals(201, manual.status(), manual.body().toString());
                expectedId = manual.text("/id");
                operation = executeOneStep(client, "RELATION_DELETE", Map.of("id", expectedId));
                assertEquals("SUCCEEDED", finished(client, operation).text("/steps/0/status"));
                assertEquals(0, client.json("GET", relations, null).body().path("items").size());
            }

            var complete = client.json("GET", operation, null);
            var undo = client.json("POST", operation + "/undo-preview", Map.of("revision", complete.text("/revision")));
            assertEquals(200, undo.status(), undo.body().toString());
            assertEquals("change", undo.text("/steps/0/stepId"), undo.body().toString());
            var confirmation = Map.of("revision", undo.text("/revision"), "undoBatchId", undo.text("/undoBatchId"),
                    "fingerprint", undo.text("/fingerprint"));
            assertEquals(202, client.json("POST", operation + "/undo-confirm", confirmation).status());
            assertEquals(202, client.json("POST", operation + "/undo-confirm", confirmation).status());
            var current = client.json("GET", relations, null);
            assertEquals(planCreatesRelation ? 0 : 1, current.body().path("items").size());
            if (!planCreatesRelation) assertEquals(expectedId, current.text("/items/0/relation/id"));
            assertEquals(200, client.json("GET", "/notes/" + note.text("/id"), null).status());
        }
    }

    @Test
    void undoUsesTheRealLibraryOwnerToRecycleTheCreatedNote() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var step = Map.of("stepId", "note", "action", "NOTE_CREATE", "dependsOn", List.of(),
                    "args", Map.of("title", "治理联调备忘录"));
            var preview = client.http().raw("POST", "/operations", headers, Map.of("steps", List.of(step)));
            assertEquals(201, preview.status());
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var current = finished(client, path);
            assertEquals("SUCCEEDED", current.text("/steps/0/status"));
            String note = "/notes/" + current.text("/steps/0/output/target/id");
            assertEquals(200, client.json("GET", note, null).status());
            var undo = client.json("POST", path + "/undo-preview", Map.of("revision", current.text("/revision")));
            assertEquals("NOTE", undo.text("/steps/0/target/type"));
            assertEquals(200, client.json("GET", note, null).status());
            assertEquals(202, client.json("POST", path + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint"))).status());
            assertEquals(404, client.json("GET", note, null).status());
        }
    }

    private static String executeOneStep(OperationConfirmationTest.Client client, String action,
                                         Map<String, ?> args) throws Exception {
        var headers = new HashMap<>(client.headers());
        headers.put("Idempotency-Key", UUID.randomUUID().toString());
        var step = Map.of("stepId", "change", "action", action, "dependsOn", List.of(), "args", args);
        var preview = client.http().raw("POST", "/operations", headers, Map.of("steps", List.of(step)));
        assertEquals(201, preview.status(), preview.body().toString());
        String path = "/operations/" + preview.text("/id");
        var accepted = client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                "planVersion", 1, "fingerprint", preview.text("/fingerprint")));
        assertEquals(202, accepted.status(), accepted.body().toString());
        return path;
    }

    @Test
    void dependentActionUsesCommittedTargetAndRevision() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", headers, Map.of("steps", List.of(step("created"),
                    Map.of("stepId", "deleted", "action", "TODO_DELETE", "dependsOn", List.of("created"),
                            "args", Map.of("id", Map.of("fromStep", "created", "output", "target"))))));
            assertEquals(201, preview.status());
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var result = finished(client, path);
            assertEquals("SUCCEEDED", result.text("/steps/1/status"));
            assertEquals(result.text("/steps/0/output/target/id"), result.text("/steps/1/output/target/id"));
        }
    }

    @Test
    void f10RestartsOnlyEligibleSteps() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", headers, Map.of("steps", List.of(
                    step("A"), step("B"), step("C", "A"), step("D", "B"))));
            assertEquals(201, preview.status());
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var first = finished(client, path);
            assertEquals(List.of("SUCCEEDED", "FAILED", "SUCCEEDED", "SKIPPED"), states(first));

            assertEquals("PLAN_CHANGED", client.json("POST", path + "/retry",
                    Map.of("revision", first.text("/revision"), "planVersion", 2)).text("/code"));
            assertEquals(202, client.json("POST", path + "/retry",
                    Map.of("revision", first.text("/revision"), "planVersion", 1)).status());
            var second = finished(client, path);
            assertEquals(List.of("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED"), states(second));
            assertEquals(first.text("/steps/0/output/target/id"), second.text("/steps/0/output/target/id"));
            assertEquals(first.text("/steps/2/output/target/id"), second.text("/steps/2/output/target/id"));
            assertEquals(List.of("A", "B", "C", "D"), PhaseTestContext.jdbc(application)
                    .queryForList("SELECT title FROM todo ORDER BY title", String.class));
        }
    }

    @Test
    void f10WithActualModulesRetriesOnlyTheFailedCalendarBranch(@TempDir Path files) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start("--spring.profiles.active=integration",
                "--agendo.files.root=" + files)) {
            var client = OperationConfirmationTest.client(application);
            var session = client.headers().get("Cookie").substring("JSESSIONID=".length());
            var actor = application.getBean(UserSessionService.class).fromCookie(session).orElseThrow().session().actor();
            var image = Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aS5kAAAAASUVORK5CYII=");
            var staged = application.getBean(AssetService.class).stage(actor, "release-f10.png", UUID.randomUUID(), image);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());

            var preview = client.http().raw("POST", "/operations", headers, Map.of("steps", List.of(
                    Map.of("stepId", "save", "action", "ASSET_SAVE", "dependsOn", List.of(),
                            "args", Map.of("uploadId", staged.id().toString(), "inLibrary", true)),
                    Map.of("stepId", "todo", "action", "TODO_CREATE", "dependsOn", List.of(),
                            "args", Map.of("title", "F10 release registration")),
                    Map.of("stepId", "event", "action", "CALENDAR_CREATE", "dependsOn", List.of(),
                            "args", Map.of("title", "F10 release event", "date", "2099-12-03", "allDay", true)),
                    relationStep("linkTodo", "todo"),
                    relationStep("linkEvent", "event"))));
            assertEquals(201, preview.status(), preview.body().toString());
            var database = PhaseTestContext.jdbc(application);
            database.execute("""
                    CREATE TRIGGER fail_calendar_write BEFORE INSERT ON calendar_event FOR EACH ROW
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'synthetic release fault'
                    """);
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var partial = finished(client, path);
            assertEquals(List.of("SUCCEEDED", "SUCCEEDED", "FAILED", "SUCCEEDED", "SKIPPED"), states(partial));
            String asset = partial.text("/steps/0/output/target/id");
            String todo = partial.text("/steps/1/output/target/id");
            String todoLinks = "/relations?type=TODO&id=" + todo;
            var kept = client.json("GET", todoLinks, null);
            assertEquals(1, kept.body().path("items").size());
            assertEquals(200, client.json("GET", "/assets/" + asset, null).status());

            database.execute("DROP TRIGGER fail_calendar_write");
            assertEquals(202, client.json("POST", path + "/retry",
                    Map.of("revision", partial.text("/revision"), "planVersion", 1)).status());
            var completed = finished(client, path);
            assertEquals(List.of("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED"), states(completed));
            assertEquals(asset, completed.text("/steps/0/output/target/id"));
            assertEquals(todo, completed.text("/steps/1/output/target/id"));
            assertEquals(kept.body(), client.json("GET", todoLinks, null).body());
            String event = completed.text("/steps/2/output/target/id");
            var eventLinks = client.json("GET", "/relations?type=CALENDAR_EVENT&id=" + event, null);
            assertEquals(1, eventLinks.body().path("items").size());
            var relation = eventLinks.body().path("items").get(0).path("relation");
            assertTrue(List.of(relation.path("left"), relation.path("right")).stream().anyMatch(
                    ref -> "ASSET".equals(ref.path("type").asString()) && asset.equals(ref.path("id").asString())));
            assertEquals(1, client.json("GET", "/search?type=TODO&q=F10%20release%20registration", null)
                    .body().path("items").size());
            assertEquals(1, client.json("GET", "/library?q=release-f10", null).body().path("items").size());
        }
    }

    private static Map<String, Object> relationStep(String id, String businessStep) {
        return Map.of("stepId", id, "action", "RELATION_CREATE", "dependsOn", List.of(businessStep, "save"),
                "args", Map.of("left", Map.of("fromStep", businessStep, "output", "target"),
                        "right", Map.of("fromStep", "save", "output", "target")));
    }


    @Test
    void stopPreservesTheInFlightResultAndBlocksTheStaleRetry() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", headers, Map.of("steps", List.of(
                    step("hold"), step("later", "hold"))));
            assertEquals(201, preview.status());
            String path = "/operations/" + preview.text("/id");
            var gate = application.getBean(OperationActionsFixture.ExecutionGate.class);
            try {
                assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                        "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
                assertTrue(gate.started().await(4, TimeUnit.SECONDS));
                var current = client.json("GET", path, null);
                var request = Map.of("revision", current.text("/revision"));
                var stop = client.json("POST", path + "/stop", request);
                assertEquals(202, stop.status());
                assertEquals("RECONCILING", stop.text("/phase"));
                assertEquals("REVISION_CONFLICT", client.json("POST", path + "/retry",
                        Map.of("revision", current.text("/revision"), "planVersion", 1)).text("/code"));
            } finally {
                gate.release().countDown();
            }
            var result = finished(client, path);
            assertEquals("SUCCEEDED", result.text("/steps/0/status"));
            assertEquals("SKIPPED", result.text("/steps/1/status"));
            assertEquals(List.of("hold"), PhaseTestContext.jdbc(application)
                    .queryForList("SELECT title FROM todo ORDER BY title", String.class));
        }
    }

    @Test
    void loggingOutStopsUnclaimedActionsAndNewSessionCannotRetry() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", headers,
                    Map.of("steps", List.of(step("hold"), step("later", "hold"))));
            assertEquals(201, preview.status());
            String path = "/operations/" + preview.text("/id");
            var gate = application.getBean(OperationActionsFixture.ExecutionGate.class);
            try {
                assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                        "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
                assertTrue(gate.started().await(4, TimeUnit.SECONDS));
                var logout = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return client.json("DELETE", "/session", null);
                    } catch (Exception failure) {
                        throw new java.util.concurrent.CompletionException(failure);
                    }
                });
                for (int attempt = 0; attempt < 15 && !logout.isDone(); attempt++) {
                    Thread.sleep(100);
                    var waits = PhaseTestContext.jdbc(application).queryForList(
                            "SELECT 1 FROM sys.innodb_lock_waits WHERE waiting_query LIKE 'UPDATE user_session%'");
                    if (!waits.isEmpty()) break;
                }
                gate.release().countDown();
                assertEquals(204, logout.get(8, TimeUnit.SECONDS).status());
                assertEquals(401, client.json("GET", path, null).status());
            } finally {
                gate.release().countDown();
            }

            var relogin = client.http().as("phase05_test").json("POST", "/session",
                    Map.of("username", "phase05_test", "password", "synthetic-phase05-test"));
            assertEquals(200, relogin.status());
            var nextSession = new OperationConfirmationTest.Client(client.http(), Map.of("Origin", PhaseHttp.ORIGIN,
                    "Cookie", relogin.cookie(), "X-CSRF-Token", relogin.text("/csrfToken")));
            var result = finished(nextSession, path);
            assertEquals("SUCCEEDED", result.text("/steps/0/status"));
            assertEquals("SKIPPED", result.text("/steps/1/status"));
            assertEquals("AUTH_REVOKED", result.text("/steps/1/reason"));
            assertEquals(409, nextSession.json("POST", path + "/retry",
                    Map.of("revision", result.text("/revision"), "planVersion", 1)).status());
        }
    }

    @Test
    void undoRequiresConfirmationAndPreservesLaterEdits() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", headers,
                    Map.of("steps", List.of(step("unchanged"), step("edited", "unchanged"))));
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var current = finished(client, path);
            var jdbc = PhaseTestContext.jdbc(application);
            jdbc.update("UPDATE todo SET revision=revision+1 WHERE title='edited'");
            var undo = client.json("POST", path + "/undo-preview", Map.of("revision", current.text("/revision")));
            assertEquals(200, undo.status());
            assertEquals("unchanged", undo.text("/steps/0/stepId"));
            assertEquals("edited", undo.text("/conflicts/0/stepId"));
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM todo WHERE deleted_at IS NULL", Integer.class));
            assertEquals(202, client.json("POST", path + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint"))).status());
            assertEquals(List.of("edited"), jdbc.queryForList("SELECT title FROM todo WHERE deleted_at IS NULL", String.class));
        }
    }

    @Test
    void undoOfAnOrdinaryCalendarCreationUsesTheCalendarOwner() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var event = Map.of("stepId", "calendar", "action", "CALENDAR_CREATE", "dependsOn", List.of(),
                    "args", Map.of("title", "开会", "date", "2026-12-10", "allDay", true));
            var preview = client.http().raw("POST", "/operations", headers, Map.of("steps", List.of(event)));
            assertEquals(201, preview.status());
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var current = finished(client, path);
            var undo = client.json("POST", path + "/undo-preview", Map.of("revision", current.text("/revision")));
            assertEquals(200, undo.status());
            assertEquals("CALENDAR_EVENT", undo.text("/steps/0/target/type"));
            assertEquals(current.text("/steps/0/output/target/id"), undo.text("/steps/0/target/id"));
            assertEquals(202, client.json("POST", path + "/undo-confirm", Map.of("revision", undo.text("/revision"),
                    "undoBatchId", undo.text("/undoBatchId"), "fingerprint", undo.text("/fingerprint"))).status());
            assertEquals("false", client.json("GET", path, null).text("/undoAvailable"));
        }
    }

    @Test
    void restartOnlySettlesThePreviouslyClaimedStep() throws Exception {
        var database = PhaseTestContext.emptyMySql();
        Map<String, String> headers;
        String path;
        try (var application = database.startWith(OperationActionsFixture.class)) {
            var client = OperationConfirmationTest.client(application);
            headers = client.headers();
            var requestHeaders = new HashMap<>(headers);
            requestHeaders.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", requestHeaders,
                    Map.of("steps", List.of(step("claimed"), step("unclaimed", "claimed"))));
            path = "/operations/" + preview.text("/id");
            var jdbc = PhaseTestContext.jdbc(application);
            jdbc.execute("""
                    CREATE TRIGGER drop_ledger_update BEFORE UPDATE ON operation_step FOR EACH ROW
                    BEGIN
                        IF NEW.state = 'SUCCEEDED' AND (SELECT phase FROM operation WHERE id=NEW.operation_id)='RUNNING' THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'simulated failure after business commit';
                        END IF;
                    END
                    """);
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var view = client.json("GET", path, null);
            for (int attempt = 0; attempt < 60 && !view.text("/steps/0/evidence").equals("COMMITTED"); attempt++) {
                Thread.sleep(50);
                view = client.json("GET", path, null);
            }
            assertEquals("COMMITTED", view.text("/steps/0/evidence"));
        }
        try (var application = database.startWith(OperationActionsFixture.class)) {
            var view = new PhaseHttp(application).raw("GET", path, headers, null);
            assertEquals("FINISHED", view.text("/phase"));
            assertEquals("SUCCEEDED", view.text("/steps/0/status"));
            assertEquals("SKIPPED", view.text("/steps/1/status"));
            assertEquals(List.of("claimed"), PhaseTestContext.jdbc(application)
                    .queryForList("SELECT title FROM todo ORDER BY title", String.class));
        }
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void stoppingSettlesACommittedStepWhenTheWorkerCouldNotRecordIt(
            org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        try (var application = PhaseTestContext.emptyMySql().startWith(OperationActionsFixture.class)) {
            var client = OperationConfirmationTest.client(application);
            var headers = new HashMap<>(client.headers());
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            var preview = client.http().raw("POST", "/operations", headers,
                    Map.of("steps", List.of(step("claimed"), step("unclaimed", "claimed"))));
            String path = "/operations/" + preview.text("/id");
            PhaseTestContext.jdbc(application).execute("""
                    CREATE TRIGGER lose_worker_result BEFORE UPDATE ON operation_step FOR EACH ROW
                    BEGIN
                        IF NEW.state = 'SUCCEEDED' AND (SELECT phase FROM operation WHERE id=NEW.operation_id)='RUNNING' THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'simulated failure after business commit';
                        END IF;
                    END
                    """);
            assertEquals(202, client.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var view = client.json("GET", path, null);
            for (int attempt = 0; attempt < 60 && !view.text("/steps/0/evidence").equals("COMMITTED"); attempt++) {
                Thread.sleep(50);
                view = client.json("GET", path, null);
            }
            assertEquals("COMMITTED", view.text("/steps/0/evidence"));
            for (int attempt = 0; attempt < 60 && !output.getAll().contains("requires reconciliation"); attempt++) {
                Thread.sleep(50);
            }
            assertTrue(output.getAll().contains("requires reconciliation"));
            var stop = client.json("POST", path + "/stop", Map.of("revision", view.text("/revision")));
            assertEquals(202, stop.status());
            var result = finished(client, path);
            assertEquals("SUCCEEDED", result.text("/steps/0/status"));
            assertEquals("SKIPPED", result.text("/steps/1/status"));
        }
    }

    private static Map<String, Object> step(String name, String... dependencies) {
        return Map.of("stepId", name, "action", "TODO_CREATE", "args", Map.of("title", name),
                "dependsOn", List.of(dependencies));
    }

    private static List<String> states(PhaseHttp.Reply reply) {
        return java.util.stream.IntStream.range(0, reply.body().path("steps").size())
                .mapToObj(index -> reply.text("/steps/" + index + "/status")).toList();
    }

    private static PhaseHttp.Reply finished(OperationConfirmationTest.Client client, String path) throws Exception {
        var reply = client.json("GET", path, null);
        for (int attempt = 0; attempt < 60 && !reply.text("/phase").equals("FINISHED"); attempt++) {
            Thread.sleep(50);
            reply = client.json("GET", path, null);
        }
        assertEquals("FINISHED", reply.text("/phase"));
        return reply;
    }
}
