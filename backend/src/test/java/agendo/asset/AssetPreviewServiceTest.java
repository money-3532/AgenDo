package agendo.asset;

import agendo.asset.service.AssetPreviewService;
import agendo.asset.service.AssetService;
import agendo.asset.storage.AssetStore;
import agendo.common.contract.PosId;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AssetPreviewServiceTest {
    @TempDir
    Path files;

    @Test
    void docxIsConvertedToSelfContainedHtml() throws Exception {
        var assets = mock(AssetService.class);
        var store = new LocalStore(files);
        var service = new AssetPreviewService(assets, store);
        var id = PosId.parse("1");
        when(assets.content(any(), eq(id))).thenReturn(
                new AssetService.Content("notes.docx", AssetService.DOCX, oneParagraphDocx()));

        var preview = service.preview(null, id);

        assertEquals(AssetPreviewService.HTML_MEDIA_TYPE, preview.mediaType());
        assertEquals("notes.docx", preview.name());
        var html = new String(preview.bytes(), StandardCharsets.UTF_8);
        assertTrue(html.contains("Meeting notes"), "转换后的 HTML 应包含文档正文");
        assertTrue(html.contains("<img") || !html.contains("word/media"), "无图文档不应残留图片引用");
    }

    @Test
    void convertedHtmlChineseIsUtf8Encoded() throws Exception {
        var assets = mock(AssetService.class);
        var store = new LocalStore(files);
        var service = new AssetPreviewService(assets, store);
        var id = PosId.parse("6");
        when(assets.content(any(), eq(id))).thenReturn(
                new AssetService.Content("notes.docx", AssetService.DOCX, chineseDocx()));

        var preview = service.preview(null, id);

        // 按 UTF-8 解码必须能还原中文正文
        var asUtf8 = new String(preview.bytes(), StandardCharsets.UTF_8);
        assertTrue(asUtf8.contains("会议纪要"), "转换后的 HTML 应按 UTF-8 编码，中文正文可还原");
        // 若字节被错误地写成 GBK（旧 bug），用 GBK 解码反而能还原中文——此项必须为 false
        var asGbk = new String(preview.bytes(), java.nio.charset.Charset.forName("GBK"));
        assertFalse(asGbk.contains("会议纪要"), "字节若为 GBK 则说明未强制 UTF-8 输出");
    }

    @Test
    void convertedHtmlIsCachedForSubsequentPreviews() throws Exception {
        var assets = mock(AssetService.class);
        var store = spy(new LocalStore(files));
        var service = new AssetPreviewService(assets, store);
        var id = PosId.parse("2");
        when(assets.content(any(), eq(id))).thenReturn(
                new AssetService.Content("notes.docx", AssetService.DOCX, oneParagraphDocx()));

        var first = service.preview(null, id);
        var second = service.preview(null, id);

        assertArrayEquals(first.bytes(), second.bytes());
        // 第二次应命中缓存：store.open 被调用两次（两次预览各读一次），但 store.store 只写一次
        verify(store, times(1)).store(any(), any());
        verify(store, atLeast(2)).open(any());
    }

    @Test
    void imageAndPdfAreReturnedWithoutConversion() {
        var assets = mock(AssetService.class);
        var store = new LocalStore(files);
        var service = new AssetPreviewService(assets, store);
        var png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47};
        var pdf = "%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII);
        var imageId = PosId.parse("3");
        var pdfId = PosId.parse("4");
        when(assets.content(any(), eq(imageId))).thenReturn(
                new AssetService.Content("a.png", "image/png", png));
        when(assets.content(any(), eq(pdfId))).thenReturn(
                new AssetService.Content("a.pdf", "application/pdf", pdf));

        assertArrayEquals(png, service.preview(null, imageId).bytes());
        assertEquals("image/png", service.preview(null, imageId).mediaType());
        assertArrayEquals(pdf, service.preview(null, pdfId).bytes());
        assertEquals("application/pdf", service.preview(null, pdfId).mediaType());
    }

    @Test
    void corruptedDocxThrowsParseFailure() {
        var assets = mock(AssetService.class);
        var service = new AssetPreviewService(assets, new LocalStore(files));
        var id = PosId.parse("5");
        when(assets.content(any(), eq(id))).thenReturn(
                new AssetService.Content("broken.docx", AssetService.DOCX, "not a zip".getBytes(StandardCharsets.UTF_8)));

        var failure = assertThrows(AssetService.Failure.class, () -> service.preview(null, id));
        assertEquals("PARSE_FAILED", failure.code());
    }

    private static byte[] oneParagraphDocx() throws IOException {
        try (var doc = new XWPFDocument(); var out = new java.io.ByteArrayOutputStream()) {
            doc.createStyles();
            var body = doc.getDocument().getBody();
            if (!body.isSetSectPr()) body.addNewSectPr();
            var run = doc.createParagraph().createRun();
            run.setText("Meeting notes");
            doc.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] chineseDocx() throws IOException {
        try (var doc = new XWPFDocument(); var out = new java.io.ByteArrayOutputStream()) {
            doc.createStyles();
            var body = doc.getDocument().getBody();
            if (!body.isSetSectPr()) body.addNewSectPr();
            var run = doc.createParagraph().createRun();
            run.setText("会议纪要");
            doc.write(out);
            return out.toByteArray();
        }
    }

    static class LocalStore implements AssetStore {
        private final Path dir;

        LocalStore(Path dir) {
            this.dir = dir;
        }

        @Override
        public void store(UUID key, byte[] bytes) throws IOException {
            Files.write(dir.resolve(key.toString()), bytes);
        }

        @Override
        public InputStream open(UUID key) throws IOException {
            return Files.newInputStream(dir.resolve(key.toString()));
        }

        @Override
        public void remove(UUID key) throws IOException {
            Files.deleteIfExists(dir.resolve(key.toString()));
        }
    }
}
