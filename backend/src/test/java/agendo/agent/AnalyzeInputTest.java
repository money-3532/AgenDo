package agendo.agent;

import agendo.common.contract.PhasePorts.*;
import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import phasefixtures.AnalyzeInputFixture;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AnalyzeInputTest {
    @TempDir
    Path files;

    @Test
    @EnabledIfEnvironmentVariable(named = "AGENDO_TEST_TESSDATA", matches = ".+")
    void usesNativeChineseAndEnglishOcrForAnAuthorizedImageAndScannedPdf() throws Exception {
        String password = "phase06-analysis-test";
        try (var app = PhaseTestContext.emptyMySql().startWith(OcrFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=" + password,
                "--agendo.files.root=" + files, "--agendo.ocr.tessdata=" + System.getenv("AGENDO_TEST_TESSDATA"))) {
            var user = new PhaseHttp(app).as("a");
            assertEquals(200, user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", password)).status());
            String interaction = "550e8400-e29b-41d4-a716-446655440003";
            var result = user.json("POST", "/agent/analyze", Map.of("interactionId", interaction,
                    "prompt", "提取日期", "input", Map.of("type", "UPLOAD", "uploadId", interaction)));
            assertEquals(200, result.status());
            assertEquals("第1页 会议通知 Agenda 2026-12-20", result.text("/questions/0/text"));
            var scanned = user.json("POST", "/agent/analyze", Map.of("interactionId", interaction,
                    "prompt", "提取日期", "input", Map.of("type", "UPLOAD", "uploadId", "550e8400-e29b-41d4-a716-446655440004")));
            assertEquals(200, scanned.status());
            assertEquals("第1页 会议通知 Agenda 2026-12-20", scanned.text("/questions/0/text"));
        }
    }

    static class OcrFixture {
        @Bean @Primary
        AgentAnalysisApi analysisFixture(JsonMapper json) {
            return (actor, prompt, source) -> {
                var fragment = source.orElseThrow().fragments().get(0);
                return new Analysis("CLARIFICATION", json.createArrayNode(), fragment.location() + " "
                        + fragment.text().replaceAll("(?<=\\p{IsHan}) +(?=\\p{IsHan})", "").replaceAll("\\s+", " "));
            };
        }

        @Bean @Primary
        StagedAssetReader imageFixture() throws IOException {
            var image = new BufferedImage(1220, 200, BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics();
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
            graphics.setColor(Color.BLACK);
            graphics.setFont(new Font("SansSerif", Font.BOLD, 68));
            graphics.drawString("会议通知 Agenda 2026-12-20", 50, 120);
            graphics.dispose();
            var out = new ByteArrayOutputStream();
            ImageIO.write(image, "png", out);
            var png = out.toByteArray();
            out.reset();
            try (var document = new PDDocument()) {
                var page = new PDPage(new PDRectangle(610, 100));
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    content.drawImage(LosslessFactory.createFromImage(document, image), 0, 0, 610, 100);
                }
                document.save(out);
            }
            var pdf = out.toByteArray();
            return (actor, interactionId, uploadId) -> uploadId.equals(interactionId)
                    ? new StagedInput("image/png", png.length, new ByteArrayInputStream(png))
                    : new StagedInput("application/pdf", pdf.length, new ByteArrayInputStream(pdf));
        }
    }

    @Test
    void rejectsAValidlyEncodedPromptOverTheCodePointLimit() throws Exception {
        String password = "phase06-analysis-test";
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + password, "--agendo.files.root=" + files)) {
            var user = new PhaseHttp(app).as("a");
            assertEquals(200, user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", password)).status());
            var reply = user.json("POST", "/agent/analyze", Map.of(
                    "interactionId", "550e8400-e29b-41d4-a716-446655440003",
                    "prompt", "会".repeat(20_001)));
            assertEquals(422, reply.status());
            assertEquals("VALIDATION_FAILED", reply.text("/code"));
        }
    }

    @Test
    void expiredUploadHasUniformConflictAndUnicodeLimitAcceptsValidText() throws Exception {
        String password = "phase06-analysis-test";
        try (var app = PhaseTestContext.emptyMySql().startWith(AnalyzeInputFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=" + password,
                "--agendo.files.root=" + files)) {
            var user = new PhaseHttp(app).as("a");
            assertEquals(200, user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", password)).status());
            String interaction = "550e8400-e29b-41d4-a716-446655440003";
            var accepted = user.json("POST", "/agent/analyze", Map.of("interactionId", interaction,
                    "prompt", "  " + "😀".repeat(20_000) + " ", "input", Map.of("type", "TEXT", "text", "会")));
            assertEquals(200, accepted.status());
            assertEquals("请补充日期", accepted.text("/questions/0/text"));
            var expired = user.json("POST", "/agent/analyze", Map.of("interactionId", interaction,
                    "prompt", "会", "input", Map.of("type", "UPLOAD", "uploadId", interaction)));
            assertEquals(409, expired.status());
            assertEquals("UPLOAD_EXPIRED", expired.text("/code"));
            var unavailable = user.json("POST", "/agent/analyze", Map.of("interactionId", interaction,
                    "prompt", "会", "input", Map.of("type", "ASSET", "assetId", "42")));
            assertEquals(404, unavailable.status());
            assertEquals("RESOURCE_NOT_FOUND", unavailable.text("/code"));
        }
    }
}
