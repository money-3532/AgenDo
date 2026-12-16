package agendo.agent.input;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static agendo.agent.input.DocumentExtractionException.Reason.MALFORMED;
import static agendo.agent.input.DocumentExtractionException.Reason.TIMEOUT;
import static net.sourceforge.tess4j.TessAPI1.*;

@Component
@ConditionalOnProperty("agendo.ocr.tessdata")
class Tess4jOcr implements DocumentExtractor.OcrEngine {
    private final Path models;

    Tess4jOcr(@Value("${agendo.ocr.tessdata}") Path models) {
        this.models = models.toAbsolutePath();
        for (String language : List.of("chi_sim", "eng")) {
            if (!Files.isReadable(this.models.resolve(language + ".traineddata"))) {
                throw new IllegalArgumentException("OCR requires readable chi_sim and eng language models");
            }
        }
    }

    @Override
    public String recognize(BufferedImage image, Duration remaining) {
        long deadline = System.nanoTime() + remaining.toNanos();
        try {
            return recognizeBefore(image, deadline);
        } catch (LinkageError missingNativeLibrary) {
            throw new IllegalStateException("Native OCR is unavailable", missingNativeLibrary);
        }
    }

    private String recognizeBefore(BufferedImage image, long deadline) {
        int width = image.getWidth();
        int height = image.getHeight();
        var grayscale = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        var graphics = grayscale.createGraphics();
        try {
            graphics.setColor(java.awt.Color.WHITE);
            graphics.fillRect(0, 0, width, height);
            graphics.drawImage(image, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        byte[] bytes = ((DataBufferByte) grayscale.getRaster().getDataBuffer()).getData();
        var pixels = ByteBuffer.allocateDirect(bytes.length);
        pixels.put(bytes).flip();

        var engine = TessBaseAPICreate();
        try {
            if (TessBaseAPIInit2(engine, models.toString(), "chi_sim+eng", 1) != 0) {
                throw new IllegalStateException("Unable to initialize native OCR language models");
            }
            TessBaseAPISetPageSegMode(engine, 6);
            TessBaseAPISetImage(engine, pixels, width, height, 1, width);
            TessBaseAPISetSourceResolution(engine, 300);
            var monitor = TessMonitorCreate();
            try {
                TessMonitorSetDeadlineMSecs(monitor, remainingMillis(deadline));
                int result = TessBaseAPIRecognize(engine, monitor);
                remainingMillis(deadline);
                if (result != 0) throw new DocumentExtractionException(MALFORMED, "图片文字无法识别。");
                var text = TessBaseAPIGetUTF8Text(engine);
                if (text == null) return "";
                try {
                    return text.getString(0, StandardCharsets.UTF_8.name());
                } finally {
                    TessDeleteText(text);
                }
            } finally {
                TessMonitorDelete(monitor);
            }
        } finally {
            TessBaseAPIDelete(engine);
            Reference.reachabilityFence(pixels);
        }
    }

    private static int remainingMillis(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new DocumentExtractionException(TIMEOUT, "文件解析超时，请缩小文件或减少扫描页后重试。");
        return Math.toIntExact(Math.max(1, Duration.ofNanos(remaining).toMillis()));
    }
}
