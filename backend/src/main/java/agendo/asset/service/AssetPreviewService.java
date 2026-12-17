package agendo.asset.service;

import agendo.asset.storage.AssetStore;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import fr.opensagres.poi.xwpf.converter.xhtml.Base64EmbedImgManager;
import fr.opensagres.poi.xwpf.converter.xhtml.XHTMLConverter;
import fr.opensagres.poi.xwpf.converter.xhtml.XHTMLOptions;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 文件预览：图片/PDF 直接返回原内容，DOCX 转成自包含 HTML（图片 base64 内联）。
 * 转换产物缓存到 AssetStore，避免重复转换消耗 CPU；原文件内容不可变（updateAsset 仅改元数据），
 * 因此缓存以 asset id 派生稳定 key，无需失效机制。
 */
@Service
public class AssetPreviewService {
    public static final String HTML_MEDIA_TYPE = "text/html;charset=UTF-8";
    private final AssetService assets;
    private final AssetStore store;

    public AssetPreviewService(AssetService assets, AssetStore store) {
        this.assets = assets;
        this.store = store;
    }

    public Preview preview(SessionActor actor, PosId id) {
        var content = assets.content(actor, id);
        if (!AssetService.DOCX.equals(content.mediaType())) {
            return new Preview(content.mediaType(), content.name(), content.bytes());
        }
        var cacheKey = previewKey(id);
        byte[] cached = readCache(cacheKey);
        if (cached != null) {
            return new Preview(HTML_MEDIA_TYPE, content.name(), cached);
        }
        byte[] html = convertDocxToHtml(content.bytes());
        writeCache(cacheKey, html);
        return new Preview(HTML_MEDIA_TYPE, content.name(), html);
    }

    private byte[] readCache(UUID key) {
        try (var stream = store.open(key)) {
            return stream.readAllBytes();
        } catch (java.nio.file.NoSuchFileException noCache) {
            return null;
        } catch (IOException damaged) {
            return null;
        }
    }

    private void writeCache(UUID key, byte[] bytes) {
        try {
            store.store(key, bytes);
        } catch (IOException ignored) {
            // 缓存写入失败不影响本次预览结果
        }
    }

    private byte[] convertDocxToHtml(byte[] docx) {
        try (var document = new XWPFDocument(new ByteArrayInputStream(docx));
             var out = new ByteArrayOutputStream()) {
            ensureConvertible(document);
            var options = XHTMLOptions.create();
            options.setImageManager(new Base64EmbedImgManager());
            // 必须用 Writer 重载显式指定 UTF-8：OutputStream 重载内部会以 JVM 默认字符集
            // （Windows 中文环境为 GBK）构造 Writer，写出的 HTML 是 GBK 字节，但响应头标
            // charset=UTF-8，浏览器按 UTF-8 解析即乱码。这里强制 UTF-8 写出。
            try (var writer = new OutputStreamWriter(out, StandardCharsets.UTF_8)) {
                writer.write("<meta http-equiv=\"Content-Security-Policy\" "
                        + "content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'\">");
                // Writer 重载定义在具体类 XHTMLConverter 上（接口 IXWPFConverter 只暴露 OutputStream 重载），需强转
                ((XHTMLConverter) XHTMLConverter.getInstance()).convert(document, writer, options);
            }
            return out.toByteArray();
        } catch (IOException | RuntimeException failed) {
            throw new AssetService.Failure(HttpStatus.UNPROCESSABLE_ENTITY, "PARSE_FAILED");
        }
    }

    /** 部分工具生成的 docx 缺失 styles 或 sectPr 部件，XHTMLConverter 会因此失败，这里补齐以提升兼容性 */
    private static void ensureConvertible(XWPFDocument document) {
        var body = document.getDocument().getBody();
        if (!body.isSetSectPr()) body.addNewSectPr();
        if (document.getStyles() == null) document.createStyles();
    }

    static UUID previewKey(PosId id) {
        // v2：旧版用 JVM 默认字符集（GBK）写出，缓存里是错误编码的字节；升版号让旧缓存失效，强制重新转换
        return UUID.nameUUIDFromBytes(("asset-preview-v3:" + id.decimal()).getBytes(StandardCharsets.UTF_8));
    }

    public record Preview(String mediaType, String name, byte[] bytes) {}
}
