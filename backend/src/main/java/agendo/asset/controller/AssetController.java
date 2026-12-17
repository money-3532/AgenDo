package agendo.asset.controller;

import agendo.asset.service.AssetService;
import agendo.asset.service.AssetPreviewService;
import agendo.asset.service.AssetService.Failure;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import agendo.user.service.UserSessionService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class AssetController {
    private final AssetService assets;
    private final AssetPreviewService previews;
    private final UserSessionService sessions;
    private final agendo.application.usecase.asset.GuardAssetDeletion deletion;

    public AssetController(AssetService assets, AssetPreviewService previews, UserSessionService sessions,
                           agendo.application.usecase.asset.GuardAssetDeletion deletion) {
        this.assets = assets;
        this.previews = previews;
        this.sessions = sessions;
        this.deletion = deletion;
    }

    @PostMapping(path = "/uploads", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<?> upload(HttpServletRequest request, @RequestPart("file") MultipartFile file,
                             @RequestParam(required = false) UUID interactionId) throws IOException {
        var actor = actor(request, true);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(assets.stage(actor, file.getOriginalFilename(), interactionId, file.getBytes()));
    }

    @DeleteMapping("/uploads/{id}")
    ResponseEntity<Void> release(HttpServletRequest request, @PathVariable UUID id) {
        assets.release(actor(request, true), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(path = "/assets", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> save(HttpServletRequest request, @RequestBody SaveRequest body,
                           @RequestHeader("Idempotency-Key") String idempotencyKey) {
        var actor = actor(request, true);
        if (!idempotencyKey.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                || body.uploadId() == null) {
            throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        var saved = assets.save(actor, body.uploadId(), UUID.fromString(idempotencyKey),
                body.displayName(), body.purpose(), body.keywords() == null ? List.of() : body.keywords(),
                Boolean.TRUE.equals(body.inLibrary()));
        return ResponseEntity.status(saved.created() ? HttpStatus.CREATED : HttpStatus.OK).body(saved.asset());
    }

    @GetMapping("/library")
    Page library(HttpServletRequest request, @RequestParam(defaultValue = "25") String limit,
                 @RequestParam(required = false) String cursor, @RequestParam(required = false) String q,
                 @RequestParam(required = false) String keyword) {
        return page(request, true, limit, cursor, q, keyword);
    }

    @GetMapping("/assets")
    Page assets(HttpServletRequest request, @RequestParam(defaultValue = "25") String limit,
                @RequestParam(required = false) String cursor, @RequestParam(required = false) String q) {
        return page(request, false, limit, cursor, q, null);
    }

    private Page page(HttpServletRequest request, boolean library, String limit, String cursor, String q,
                      String keyword) {
        var actor = actor(request, false);
        if (!limit.matches("[1-9][0-9]?|100")) {
            throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        int size = Integer.parseInt(limit);
        var result = assets.list(actor, library, size + 1, cursor, query(q, 200), query(keyword, 32));
        var items = result.subList(0, Math.min(size, result.size()));
        String next = result.size() > size ? items.get(size - 1).id().decimal() : null;
        return new Page(items, next);
    }

    @GetMapping("/assets/{id}")
    Object details(HttpServletRequest request, @PathVariable String id) {
        return assets.details(actor(request, false), pathId(id));
    }

    @DeleteMapping("/assets/{id}")
    Object delete(HttpServletRequest request, @PathVariable String id, @RequestParam String revision) {
        return deletion.recycle(actor(request, true), pathId(id), pathId(revision));
    }

    @GetMapping("/assets/{id}/references")
    Object references(HttpServletRequest request, @PathVariable String id,
                      @RequestParam(defaultValue = "25") String limit, @RequestParam(required = false) String cursor) {
        return deletion.references(actor(request, false), pathId(id),
                agendo.common.http.BusinessRequest.limit(limit), cursor);
    }

    @PatchMapping("/assets/{id}")
    Object update(HttpServletRequest request, @PathVariable String id,
                  @RequestBody tools.jackson.databind.JsonNode patch) {
        return assets.update(actor(request, true), pathId(id), patch);
    }

    private static String query(String value, int maximum) {
        if (value == null) return null;
        String trimmed = value.replaceAll("^ +| +$", "");
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > maximum
                || trimmed.codePoints().anyMatch(Character::isISOControl)) {
            throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        return trimmed;
    }

    @GetMapping("/assets/{id}/content")
    ResponseEntity<byte[]> content(HttpServletRequest request, @PathVariable String id,
                                   @RequestParam(defaultValue = "false") boolean download) {
        var actor = actor(request, false);
        var content = assets.content(actor, pathId(id));
        var disposition = (download || AssetService.DOCX.equals(content.mediaType())
                ? ContentDisposition.attachment() : ContentDisposition.inline())
                .filename(content.name(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(content.mediaType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff").body(content.bytes());
    }

    @GetMapping("/assets/{id}/preview")
    ResponseEntity<byte[]> preview(HttpServletRequest request, @PathVariable String id) {
        var preview = previews.preview(actor(request, false), pathId(id));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(preview.mediaType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(preview.name(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff").body(preview.bytes());
    }

    private static PosId pathId(String value) {
        try {
            return PosId.parse(value);
        } catch (IllegalArgumentException invalid) {
            throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
    }

    static ResponseEntity<?> failure(Failure failure) {
        String message = switch (failure.code()) {
            case "AUTH_REQUIRED" -> "请登录后继续";
            case "CSRF_INVALID" -> "请刷新页面后重试";
            case "RESOURCE_NOT_FOUND" -> "找不到该文件";
            case "UPLOAD_EXPIRED" -> "暂存文件已失效，请重新上传";
            case "IDEMPOTENCY_CONFLICT" -> "保存信息已变化，请重新发起保存";
            case "STORAGE_UNAVAILABLE" -> "文件暂时无法保存或读取，请稍后重试";
            case "INPUT_TOO_LARGE" -> "单个文件大小不能超过 10 MiB";
            case "UPLOAD_LIMIT_REACHED" -> "当前登录会话的暂存文件总大小将超过 50 MiB，请释放暂存空间后再上传";
            case "UNSUPPORTED_FILE_TYPE" -> "请选择受支持的文件";
            case "PARSE_FAILED" -> "无法读取该文档，请检查文件是否损坏或加密";
            default -> "请检查提交的信息";
        };
        return ResponseEntity.status(failure.status())
                .body(new AssetService.FailureResponse(failure.code(), message, UUID.randomUUID()));
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    ResponseEntity<?> multipartLimit() {
        return failure(new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_TOO_LARGE"));
    }

    private SessionActor actor(HttpServletRequest request, boolean write) {
        var cookies = request.getCookies() == null ? List.<Cookie>of() : Arrays.stream(request.getCookies())
                .filter(cookie -> "JSESSIONID".equals(cookie.getName())).toList();
        var browser = sessions.fromCookie(cookies.size() == 1 ? cookies.get(0).getValue() : null)
                .orElseThrow(() -> new Failure(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED"));
        if (write) {
            var tokens = java.util.Collections.list(request.getHeaders("X-CSRF-Token"));
            if (tokens.size() != 1 || !MessageDigest.isEqual(tokens.get(0).getBytes(StandardCharsets.UTF_8),
                    browser.csrfToken().getBytes(StandardCharsets.UTF_8))) {
                throw new Failure(HttpStatus.FORBIDDEN, "CSRF_INVALID");
            }
        }
        return browser.session().actor();
    }

    record SaveRequest(UUID uploadId, String displayName, String purpose, List<String> keywords, Boolean inLibrary) {}
    record Page(List<agendo.asset.entity.Asset> items, String nextCursor) {}
}
