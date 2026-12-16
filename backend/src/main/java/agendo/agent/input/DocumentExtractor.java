package agendo.agent.input;

import agendo.common.contract.PhasePorts.ExtractedSource;
import agendo.common.contract.PhasePorts.SourceFragment;
import agendo.common.contract.PhasePorts.StagedInput;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static agendo.agent.input.DocumentExtractionException.Reason.*;

public final class DocumentExtractor {
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final int MAX_PDF_PAGES = 30;
    private static final int MAX_OCR_PAGES = 10;
    private static final int MAX_IMAGE_EDGE = 7999;
    private static final int MAX_IMAGE_PIXELS = 12_000_000;
    private static final Duration PARSE_BUDGET = Duration.ofSeconds(30);
    private static final byte[] PDF_HEADER = "%PDF-".getBytes(StandardCharsets.US_ASCII);

    private final OcrEngine ocr;

    public DocumentExtractor(OcrEngine ocr) {
        this.ocr = Objects.requireNonNull(ocr);
    }

    @FunctionalInterface
    public interface OcrEngine {
        String recognize(BufferedImage image, Duration remaining) throws IOException;
    }

    public ExtractedSource extract(StagedInput input) {
        if (input.bytes() > MAX_BYTES) {
            throw new DocumentExtractionException(SIZE_LIMIT, "文件大小不能超过 10 MiB。");
        }
        long deadline = System.nanoTime() + PARSE_BUDGET.toNanos();
        try {
            byte[] bytes = input.content().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw new DocumentExtractionException(SIZE_LIMIT, "文件大小不能超过 10 MiB。");
            }
            if (bytes.length != input.bytes() || bytes.length == 0) {
                throw new DocumentExtractionException(MALFORMED, "文件内容不完整，请重新上传。");
            }
            List<SourceFragment> fragments = switch (input.mediaType()) {
                case "application/pdf" -> extractPdf(bytes, deadline);
                case "image/png", "image/jpeg" -> extractImage(bytes, input.mediaType(), deadline);
                case DocxExtractor.MEDIA_TYPE -> DocxExtractor.extract(bytes, () -> remaining(deadline));
                default -> throw new DocumentExtractionException(UNSUPPORTED_TYPE, "暂不支持这种文件格式。");
            };
            remaining(deadline);
            return new ExtractedSource(fragments);
        } catch (InvalidPasswordException ex) {
            throw new DocumentExtractionException(ENCRYPTED, "请移除文件密码后重新上传。", ex);
        } catch (IOException | IllegalArgumentException ex) {
            throw new DocumentExtractionException(MALFORMED, "文件无法解析，请检查文件后重新上传。", ex);
        }
    }

    private List<SourceFragment> extractImage(byte[] bytes, String mediaType, long deadline) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                throw new DocumentExtractionException(UNSUPPORTED_TYPE, "文件内容与图片格式不符。");
            }
            var reader = readers.next();
            try {
                var expected = mediaType.equals("image/png") ? "png" : "jpeg";
                if (!expected.equalsIgnoreCase(reader.getFormatName())) {
                    throw new DocumentExtractionException(UNSUPPORTED_TYPE, "文件内容与图片格式不符。");
                }
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width > MAX_IMAGE_EDGE || height > MAX_IMAGE_EDGE || (long) width * height > MAX_IMAGE_PIXELS) {
                    throw new DocumentExtractionException(SIZE_LIMIT, "图片尺寸超出解析上限。");
                }
                String text = ocr.recognize(reader.read(0), remaining(deadline)).strip();
                return text.isEmpty() ? List.of() : List.of(new SourceFragment("第1页", text));
            } finally {
                reader.dispose();
            }
        }
    }

    private List<SourceFragment> extractPdf(byte[] bytes, long deadline) throws IOException {
        if (!startsWith(bytes, PDF_HEADER)) {
            throw new DocumentExtractionException(UNSUPPORTED_TYPE, "文件内容与 PDF 格式不符。");
        }
        try (RandomAccessReadBuffer source = new RandomAccessReadBuffer(bytes);
             PDDocument document = new PDFParser(source).parse(false)) {
            if (document.isEncrypted()) {
                throw new DocumentExtractionException(ENCRYPTED, "请移除文件密码后重新上传。");
            }
            int pageCount = document.getNumberOfPages();
            if (pageCount > MAX_PDF_PAGES) {
                throw new DocumentExtractionException(SIZE_LIMIT, "PDF 不能超过 30 页。");
            }
            if (pageCount < 1) {
                throw new DocumentExtractionException(MALFORMED, "PDF 没有可读取的页面。");
            }

            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            List<String> pageTexts = new ArrayList<>(pageCount);
            int scannedPages = 0;
            for (int pageNumber = 1; pageNumber <= pageCount; pageNumber++) {
                remaining(deadline);
                stripper.setStartPage(pageNumber);
                stripper.setEndPage(pageNumber);
                String text = stripper.getText(document).strip();
                if (text.isEmpty() && ++scannedPages > MAX_OCR_PAGES) {
                    throw new DocumentExtractionException(SIZE_LIMIT, "PDF 中需要文字识别的页面不能超过 10 页。");
                }
                pageTexts.add(text);
            }

            PDFRenderer renderer = new PDFRenderer(document);
            renderer.setSubsamplingAllowed(true);
            List<SourceFragment> fragments = new ArrayList<>(pageCount);
            for (int index = 0; index < pageCount; index++) {
                String text = pageTexts.get(index);
                if (text.isEmpty()) {
                    remaining(deadline);
                    BufferedImage page = renderer.renderImage(index, renderScale(document.getPage(index).getCropBox()));
                    try {
                        text = ocr.recognize(page, remaining(deadline)).strip();
                    } finally {
                        page.flush();
                    }
                }
                if (!text.isEmpty()) {
                    fragments.add(new SourceFragment("第" + (index + 1) + "页", text));
                }
            }
            return fragments;
        }
    }

    private static float renderScale(PDRectangle box) {
        double width = box.getWidth();
        double height = box.getHeight();
        if (!Double.isFinite(width) || !Double.isFinite(height) || width <= 0 || height <= 0) {
            throw new DocumentExtractionException(MALFORMED, "PDF 页面尺寸无法读取。");
        }
        double scale = Math.min(2.5, MAX_IMAGE_EDGE / Math.max(width, height));
        return (float) Math.min(scale, Math.sqrt(MAX_IMAGE_PIXELS / (width * height)));
    }

    private static boolean startsWith(byte[] bytes, byte[] header) {
        return bytes.length >= header.length
                && Arrays.equals(bytes, 0, header.length, header, 0, header.length);
    }

    private static Duration remaining(long deadline) {
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            throw new DocumentExtractionException(TIMEOUT, "文件解析超时，请缩小文件或减少扫描页后重试。");
        }
        return Duration.ofNanos(remainingNanos);
    }
}
