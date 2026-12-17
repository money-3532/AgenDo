package agendo.agent.execution;

import agendo.asset.entity.Asset;
import agendo.asset.service.AssetService;
import agendo.common.contract.PhasePorts.SessionAccess;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.StagedInput;
import agendo.common.contract.PosId;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;


class RagAssetSearchTest {
    @Test
    void javaWorkerSearchesOwnedContentAndRejectsStaleHits() throws Exception {
        var python = System.getenv("AGENDO_RAG_PYTHON");
        assumeTrue(python != null && !python.isBlank());
        var worker = Path.of("../backend/rag/java_search.py").toAbsolutePath();
        var actor = new SessionActor(new PosId("1"), UUID.randomUUID());
        var other = new SessionActor(new PosId("2"), UUID.randomUUID());
        var id = new PosId("18446744073709551615");
        var revision = new PosId("1");
        var bytes = new ByteArrayOutputStream();
        try (var file = new XWPFDocument()) {
            file.createParagraph().createRun().setText("录音笔申请需要在行政办公室登记审批后领取设备与配件。");
            file.write(bytes);
        }
        var asset = new Asset(id, revision, "file.docx", AssetService.DOCX, bytes.size(),
                "内部材料", null, List.of(), true, OffsetDateTime.now());
        var sessions = new SessionAccess() {
            @Override public SessionActor requireSession(UUID sessionId) { return actor; }
            @Override public boolean isAuthorized(SessionActor session) { return session.equals(actor); }
        };
        var beans = new StaticListableBeanFactory();
        var assets = new AssetService(null, null, null, sessions, beans.getBeanProvider(java.time.Clock.class)) {
            private boolean inLibrary = true;

            @Override
            public List<Asset> list(SessionActor owner, boolean library, int size, String cursor, String q, String keyword) {
                assertTrue(library);
                return owner.equals(actor) ? List.of(asset) : List.of();
            }

            @Override
            public StagedInput openSaved(SessionActor owner, PosId assetId) {
                assertEquals(actor, owner);
                assertEquals(id, assetId);
                return new StagedInput(asset.mediaType(), bytes.size(), new ByteArrayInputStream(bytes.toByteArray()));
            }

            @Override
            public Asset details(SessionActor owner, PosId assetId) {
                assertEquals(actor, owner);
                assertEquals(id, assetId);
                return inLibrary ? asset : new Asset(id, new PosId("2"), asset.fileName(), asset.mediaType(),
                        asset.sizeBytes(), asset.displayName(), asset.purpose(), asset.keywords(), false, asset.uploadedAt());
            }
        };
        var ocr = beans.getBeanProvider(agendo.agent.input.DocumentExtractor.OcrEngine.class);
        var search = new RagAssetSearch(assets, sessions, JsonMapper.builder().build(), ocr, python, worker.toString());

        var found = search.search(actor, "录音笔申请");
        assertEquals(1, found.size());
        assertEquals(id, found.get(0).ref().id());
        assertTrue(found.get(0).summary().contains("录音笔申请"));
        assertTrue(found.get(0).summary().contains("file.docx"));
        var byFileName = search.search(actor, "file.docx");
        assertEquals(1, byFileName.size());
        assertEquals(id, byFileName.get(0).ref().id());
        assertTrue(search.search(other, "录音笔申请").isEmpty());
        assets.inLibrary = false;
        assertTrue(search.search(actor, "录音笔申请").isEmpty());
    }
}
