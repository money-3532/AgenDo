package agendo.agent;

import agendo.agent.execution.StructuredModelClient;
import agendo.asset.service.AssetService;
import agendo.common.contract.PhasePorts.Analysis;
import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import agendo.user.service.UserSessionService;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AnalyzeOwnedAssetTest {
    @TempDir Path files;

    @Test
    void readsSavedDocumentsAndKeepsUploadInteractionAndAccountBoundaries() throws Exception {
        String password = "phase05-owned-analysis";
        try (var app = PhaseTestContext.emptyMySql().startWith(ModelFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=" + password,
                "--agendo.files.root=" + files, "--agendo.asset.root=" + files)) {
            var http = new PhaseHttp(app);
            var owner = http.as("a");
            var other = http.as("b");
            var login = owner.json("POST", "/session", Map.of("username", "phase01_a", "password", password));
            assertEquals(200, login.status());
            assertEquals(200, other.json("POST", "/session",
                    Map.of("username", "phase01_b", "password", password)).status());
            var actor = app.getBean(UserSessionService.class).fromCookie(login.cookie().substring("JSESSIONID=".length()))
                    .orElseThrow().session().actor();
            var interaction = UUID.randomUUID();
            byte[] docx;
            try (var doc = new XWPFDocument(); var out = new ByteArrayOutputStream()) {
                doc.createParagraph().createRun().setText("本人资料中的待核对日期");
                doc.write(out);
                docx = out.toByteArray();
            }
            var assets = app.getBean(AssetService.class);
            var staged = assets.stage(actor, "agenda.docx", interaction, docx);
            var saved = assets.save(actor, staged.id(), UUID.randomUUID(), null, null, List.of(), true);
            var request = Map.of("interactionId", interaction.toString(), "prompt", "提取日期", "input",
                    Map.of("type", "ASSET", "assetId", saved.asset().id().decimal()));
            var analyzed = owner.json("POST", "/agent/analyze", request);
            assertEquals(200, analyzed.status());
            assertEquals("本人资料中的待核对日期", analyzed.text("/questions/0/text"));
            assertEquals(404, other.json("POST", "/agent/analyze", request).status());

            var temporary = assets.stage(actor, "temporary.docx", interaction, docx);
            var wrongInteraction = Map.of("interactionId", UUID.randomUUID().toString(), "prompt", "提取日期",
                    "input", Map.of("type", "UPLOAD", "uploadId", temporary.id().toString()));
            assertEquals("UPLOAD_EXPIRED", owner.json("POST", "/agent/analyze", wrongInteraction).text("/code"));
        }
    }

    @Test
    void confirmedUndoRecyclesAFileSavedByThatPlan() throws Exception {
        String password = "phase05-owned-analysis";
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + password, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var owner = http.as("a");
            var login = owner.json("POST", "/session", Map.of("username", "phase01_a", "password", password));
            assertEquals(200, login.status());
            var actor = app.getBean(UserSessionService.class).fromCookie(login.cookie().substring("JSESSIONID=".length()))
                    .orElseThrow().session().actor();
            byte[] bytes;
            try (var doc = new XWPFDocument(); var output = new ByteArrayOutputStream()) {
                doc.createParagraph().createRun().setText("本机合成文档");
                doc.write(output);
                bytes = output.toByteArray();
            }
            var upload = app.getBean(AssetService.class).stage(actor, "agenda.docx", UUID.randomUUID(), bytes);
            var step = Map.of("stepId", "save", "action", "ASSET_SAVE", "dependsOn", List.of(),
                    "args", Map.of("uploadId", upload.id().toString(), "inLibrary", true));
            var preview = http.raw("POST", "/operations", Map.of("Cookie", login.cookie(), "Origin", PhaseHttp.ORIGIN,
                    "X-CSRF-Token", login.text("/csrfToken"), "Idempotency-Key", UUID.randomUUID().toString()),
                    Map.of("steps", List.of(step)));
            assertEquals(201, preview.status());
            String path = "/operations/" + preview.text("/id");
            assertEquals(202, owner.json("POST", path + "/confirm", Map.of("revision", preview.text("/revision"),
                    "planVersion", 1, "fingerprint", preview.text("/fingerprint"))).status());
            var view = owner.json("GET", path, null);
            for (int attempt = 0; attempt < 80 && !view.text("/phase").equals("FINISHED"); attempt++) {
                Thread.sleep(50);
                view = owner.json("GET", path, null);
            }
            assertEquals("SUCCEEDED", view.text("/steps/0/status"));
            String assetId = view.text("/steps/0/output/target/id");
            String asset = "/assets/" + assetId;
            var undo = owner.json("POST", path + "/undo-preview", Map.of("revision", view.text("/revision")));
            assertEquals("ASSET", undo.text("/steps/0/target/type"));
            assertEquals(200, owner.json("GET", asset, null).status());

            var todo = owner.json("POST", "/todos", Map.of("title", "后续手动添加的文件引用"));
            assertEquals(201, todo.status());
            var link = owner.json("POST", "/relations", Map.of(
                    "left", Map.of("type", "TODO", "id", todo.text("/id")),
                    "right", Map.of("type", "ASSET", "id", assetId)));
            assertEquals(201, link.status());
            var rejected = owner.json("POST", path + "/undo-confirm", undoConfirmation(undo));
            assertEquals(409, rejected.status());
            assertEquals("UNDO_CONFLICT", rejected.text("/code"));
            assertEquals(200, owner.json("GET", asset, null).status());
            var blocked = owner.json("POST", path + "/undo-preview", Map.of("revision", undo.text("/revision")));
            assertEquals("save", blocked.text("/conflicts/0/stepId"));
            assertEquals(204, owner.json("DELETE", "/relations/" + link.text("/id"), null).status());

            var refreshed = owner.json("POST", path + "/undo-preview", Map.of("revision", blocked.text("/revision")));
            assertEquals("ASSET", refreshed.text("/steps/0/target/type"));
            var confirm = undoConfirmation(refreshed);
            assertEquals(202, owner.json("POST", path + "/undo-confirm", confirm).status());
            assertEquals(202, owner.json("POST", path + "/undo-confirm", confirm).status());
            assertEquals(404, owner.json("GET", asset, null).status());
            assertEquals(assetId, owner.json("GET", "/recycle-bin?type=ASSET", null).text("/items/0/target/id"));
        }
    }

    private static Map<String, String> undoConfirmation(PhaseHttp.Reply undo) {
        return Map.of("revision", undo.text("/revision"), "undoBatchId", undo.text("/undoBatchId"),
                "fingerprint", undo.text("/fingerprint"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ModelFixture {
        @Bean
        StructuredModelClient extractObservation(JsonMapper json) {
            return (input, tools) -> new Analysis("CLARIFICATION", json.createArrayNode(),
                    input.untrustedSource().orElseThrow().fragments().get(0).text());
        }
    }
}
