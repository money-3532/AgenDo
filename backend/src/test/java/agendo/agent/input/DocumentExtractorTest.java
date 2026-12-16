package agendo.agent.input;

import agendo.common.contract.PhasePorts.SourceFragment;
import agendo.common.contract.PhasePorts.StagedInput;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentExtractorTest {
    private static final String PDF = "application/pdf";
    private static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private final DocumentExtractor extractor = new DocumentExtractor((image, deadline) -> {
        throw new AssertionError("A page containing text must not go through OCR");
    });

    @Test
    void extractsASyntheticPngThroughTheOcrBoundary() throws IOException {
        var image = new java.awt.image.BufferedImage(32, 12, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bytes = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", bytes);
        var reader = new DocumentExtractor((decoded, remaining) -> {
            assertThat(decoded.getWidth()).isEqualTo(32);
            return "会议日期";
        });
        assertThat(reader.extract(input("image/png", bytes.toByteArray())).fragments())
                .containsExactly(new SourceFragment("第1页", "会议日期"));
    }

    @Test
    void extractsPdfTextFromItsActualPage() throws IOException {
        assertThat(extractor.extract(input(PDF, pdf("date candidate", "meeting agenda"))).fragments())
                .containsExactly(
                        new SourceFragment("第1页", "date candidate"),
                        new SourceFragment("第2页", "meeting agenda"));
    }

    @Test
    void appliesOcrOnlyToPagesWithoutTextAndPreservesPageOrder() throws IOException {
        var reader = new DocumentExtractor((image, remaining) -> "扫描页");
        assertThat(reader.extract(input(PDF, pdf("first page", null, "third page"))).fragments())
                .containsExactly(new SourceFragment("第1页", "first page"),
                        new SourceFragment("第2页", "扫描页"), new SourceFragment("第3页", "third page"));
    }

    @Test
    void rejectsTheWholePdfWhenMoreThanTenPagesNeedOcr() throws IOException {
        String[] pages = new String[12];
        pages[0] = "cover page";
        byte[] bytes = pdf(pages);
        assertThatThrownBy(() -> extractor.extract(input(PDF, bytes)))
                .isInstanceOfSatisfying(DocumentExtractionException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(DocumentExtractionException.Reason.SIZE_LIMIT));
    }

    @Test
    void extractsWordParagraphsAndTableCellsInDocumentOrderWithoutFetchingLinks() throws IOException {
        byte[] bytes = docx(document -> {
            var intro = document.createParagraph();
            intro.createRun().setText("课程安排 ");
            intro.createHyperlinkRun("https://example.invalid/document").setText("查看说明");
            var table = document.createTable(2, 2);
            table.getRow(0).getCell(0).setText("事项");
            table.getRow(0).getCell(1).setText("日期");
            table.getRow(1).getCell(0).setText("提交报告");
            table.getRow(1).getCell(1).setText("2026-12-10");
            document.createParagraph().createRun().setText("交给班长");
        });
        assertThat(extractor.extract(input(DOCX, bytes)).fragments()).containsExactly(
                new SourceFragment("第1段", "课程安排 查看说明"),
                new SourceFragment("第1个表格第1行第1列", "事项"),
                new SourceFragment("第1个表格第1行第2列", "日期"),
                new SourceFragment("第1个表格第2行第1列", "提交报告"),
                new SourceFragment("第1个表格第2行第2列", "2026-12-10"),
                new SourceFragment("第2段", "交给班长"));
    }

    @ParameterizedTest
    @MethodSource("overLimitWordContents")
    void rejectsWordDocumentsThatExceedTheExtractionLimits(Consumer<XWPFDocument> body) throws IOException {
        byte[] bytes = docx(body);
        assertThatThrownBy(() -> extractor.extract(input(DOCX, bytes)))
                .isInstanceOfSatisfying(DocumentExtractionException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(DocumentExtractionException.Reason.SIZE_LIMIT));
    }

    static Stream<Consumer<XWPFDocument>> overLimitWordContents() {
        return Stream.of(
                document -> {
                    for (int paragraph = 0; paragraph < 2_001; paragraph++) {
                        document.createParagraph().createRun().setText("段");
                    }
                },
                document -> document.createParagraph().createRun().setText("A".repeat(50_001)),
                document -> document.createTable(201, 1),
                document -> document.createTable(1, 21));
    }

    @Test
    void rejectsAMacroEnabledWordDocumentLabeledAsDocx() throws Exception {
        byte[] bytes;
        try (var document = new XWPFDocument(); var output = new ByteArrayOutputStream()) {
            document.getPackagePart().setContentType("application/vnd.ms-word.document.macroEnabled.main+xml");
            document.write(output);
            bytes = output.toByteArray();
        }
        assertThatThrownBy(() -> extractor.extract(input(DOCX, bytes)))
                .isInstanceOfSatisfying(DocumentExtractionException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(DocumentExtractionException.Reason.UNSAFE_CONTENT));
    }

    private static byte[] docx(Consumer<XWPFDocument> body) throws IOException {
        try (var document = new XWPFDocument(); var bytes = new ByteArrayOutputStream()) {
            body.accept(document);
            document.write(bytes);
            return bytes.toByteArray();
        }
    }

    private static StagedInput input(String mediaType, byte[] bytes) {
        return new StagedInput(mediaType, bytes.length, new ByteArrayInputStream(bytes));
    }

    private static byte[] pdf(String... pages) throws IOException {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            for (String text : pages) {
                PDPage page = new PDPage();
                document.addPage(page);
                if (text == null) {
                    continue;
                }
                try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    stream.newLineAtOffset(50, 700);
                    stream.showText(text);
                    stream.endText();
                }
            }
            document.save(bytes);
            return bytes.toByteArray();
        }
    }
}
