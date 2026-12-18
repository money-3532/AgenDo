package agendo.agent.input;

import agendo.common.contract.PhasePorts.AgentAnalysisApi;
import agendo.common.contract.PhasePorts.ExtractedSource;
import agendo.common.contract.PhasePorts.SourceFragment;
import agendo.common.contract.PhasePorts.SavedAssetReader;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.StagedAssetReader;
import agendo.common.contract.PhasePorts.StagedInput;
import agendo.common.contract.PosId;
import agendo.user.api.BrowserRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/agent/analyze")
public class AnalyzeInputController {
    private final BrowserRequest browser;
    private final ObjectProvider<AgentAnalysisApi> analysis;
    private final ObjectProvider<StagedAssetReader> staged;
    private final ObjectProvider<SavedAssetReader> saved;
    private final DocumentExtractor extractor;
    private final agendo.operation.governance.service.OperationPlanService operations;

    public AnalyzeInputController(BrowserRequest browser, ObjectProvider<AgentAnalysisApi> analysis,
                                  ObjectProvider<StagedAssetReader> staged, ObjectProvider<SavedAssetReader> saved,
                                  ObjectProvider<DocumentExtractor.OcrEngine> ocr,
                                  agendo.operation.governance.service.OperationPlanService operations) {
        this.browser = browser;
        this.analysis = analysis;
        this.staged = staged;
        this.saved = saved;
        this.operations = operations;
        this.extractor = new DocumentExtractor(ocr.getIfAvailable(() -> (image, time) -> {
            throw new IllegalStateException("OCR is unavailable");
        }));
    }

    @PostMapping
    public ResponseEntity<?> analyze(HttpServletRequest request, @RequestBody JsonNode body) {
        var session = browser.authenticate(request).orElse(null);
        if (session == null) return error(401, "AUTH_REQUIRED", "请登录后继续");
        if (!browser.validCsrf(request, session)) {
            return error(403, "CSRF_INVALID", "请刷新页面后重试");
        }

        try (var scope = org.slf4j.MDC.putCloseable("requestId", UUID.randomUUID().toString())) {
            if (!body.isObject() || !Set.of("interactionId", "prompt", "input", "previousOperationId", "history").containsAll(body.propertyNames())
                    || !request.getParameterMap().isEmpty()) return invalid();
            var interaction = uuid(body.path("interactionId"));
            var prompt = text(body.path("prompt"));
            var actor = session.session().actor();
            var source = body.has("input") ? Optional.of(source(actor, interaction, body.path("input"))) : Optional.<ExtractedSource>empty();
            var provider = analysis.getIfAvailable();
            if (provider == null) return unavailable();
            agendo.common.contract.PhasePorts.Analysis result;
            try {
                var recentResults = body.has("previousOperationId")
                        ? operations.confirmedResults(actor, uuid(body.path("previousOperationId"))) : List.<agendo.common.contract.PhasePorts.ConfirmedResult>of();
                var history = body.get("history");
                if (history != null) {
                    if (!history.isArray()) return invalid();
                    for (var turn : history) {
                        if (!Set.of("user", "assistant").contains(turn.path("role").asString(""))
                                || !turn.path("text").isString()
                                || !Set.of("role", "text", "detail").containsAll(turn.propertyNames())) return invalid();
                    }
                }
                result = provider.analyze(actor, prompt, source, recentResults, history);
            } catch (agendo.operation.governance.service.OperationPlanService.Problem failure) {
                return error(failure.status(), failure.code(), failure.getMessage());
            } catch (agendo.agent.execution.StructuredModelClient.Unavailable failure) {
                return error(503, "DEPENDENCY_UNAVAILABLE", failure.getMessage());
            } catch (IllegalStateException failure) {
                return unavailable();
            }
            if (result == null || result.candidates() == null || !result.candidates().isArray()
                    || !Set.of("ANSWER", "NO_ACTION", "CANDIDATES", "CLARIFICATION").contains(result.kind())) {
                return unavailable();
            }
            var questions = "CLARIFICATION".equals(result.kind()) && result.message() != null
                    && !result.message().isBlank() ? List.of(Map.of("id", "q1", "text", result.message())) : List.of();
            var bodyResult = new java.util.LinkedHashMap<String, Object>();
            bodyResult.put("kind", result.kind());
            bodyResult.put("candidates", canonicalCandidateIds(result.candidates()));
            bodyResult.put("questions", questions);
            if ("NO_ACTION".equals(result.kind()) && result.message() != null) {
                bodyResult.put("message", result.message());
            }
            if (("ANSWER".equals(result.kind()) || "CANDIDATES".equals(result.kind()))
                    && result.message() != null && !result.message().isBlank()) {
                bodyResult.put("analysisText", result.message());
            }
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(bodyResult);
        } catch (MissingUpload missing) {
            return error(409, "UPLOAD_EXPIRED", "临时文件已失效，请重新上传");
        } catch (NoSuchElementException missing) {
            return error(404, "RESOURCE_NOT_FOUND", "找不到该文件");
        } catch (DocumentExtractionException invalid) {
            return error(422, "PARSE_FAILED", invalid.getMessage());
        } catch (InvalidText invalid) {
            return error(422, "VALIDATION_FAILED", "请输入 1 至 20,000 个字符");
        } catch (IllegalArgumentException invalid) {
            return invalid();
        } catch (IllegalStateException | IOException unavailable) {
            return unavailable();
        }
    }

    // The preview protocol uses sequential step IDs. Translate the complete reference graph
    // together, without changing the action, target, or business parameters.
    static JsonNode canonicalCandidateIds(JsonNode candidates) {
        var ids = new java.util.LinkedHashMap<String, String>();
        for (var candidate : candidates) {
            var id = candidate.path("clientId");
            if (!id.isString() || id.asString().isBlank()
                    || ids.putIfAbsent(id.asString(), "s" + (ids.size() + 1)) != null)
                throw new IllegalStateException("Invalid candidate identifiers");
        }
        JsonNode result = candidates.deepCopy();
        for (var candidate : result) {
            var node = (tools.jackson.databind.node.ObjectNode) candidate;
            node.put("clientId", ids.get(node.path("clientId").asString()));
            if (node.path("dependsOn") instanceof tools.jackson.databind.node.ArrayNode dependencies) {
                for (int i = 0; i < dependencies.size(); i++) {
                    String step = ids.get(dependencies.path(i).asString(""));
                    if (step == null) throw new IllegalStateException("Unknown candidate dependency");
                    dependencies.set(i, tools.jackson.databind.node.StringNode.valueOf(step));
                }
            }
            for (String field : List.of("left", "right", "id", "seriesId")) {
                var reference = node.path("draft").path(field);
                if (reference instanceof tools.jackson.databind.node.ObjectNode endpoint && endpoint.has("fromStep")) {
                    String step = ids.get(endpoint.path("fromStep").asString(""));
                    if (step == null) throw new IllegalStateException("Unknown candidate reference");
                    endpoint.put("fromStep", step);
                }
            }
        }
        return result;
    }

    private ExtractedSource source(SessionActor actor, UUID interaction, JsonNode input) throws IOException {
        if (!input.isObject() || !input.path("type").isString()) throw new IllegalArgumentException();
        return switch (input.path("type").asString()) {
            case "TEXT" -> {
                fields(input, "text");
                yield new ExtractedSource(List.of(new SourceFragment("粘贴文本", text(input.path("text")))));
            }
            case "UPLOAD" -> {
                fields(input, "uploadId");
                var id = uuid(input.path("uploadId"));
                var owner = staged.getIfAvailable();
                if (owner == null) throw new IllegalStateException();
                StagedInput file;
                try {
                    file = owner.open(actor, interaction, id);
                } catch (NoSuchElementException missing) {
                    throw new MissingUpload();
                }
                yield new ExtractedSource(extract(file).fragments(), id);
            }
            case "ASSET" -> {
                fields(input, "assetId");
                var id = PosId.fromJson(input.path("assetId"));
                var owner = saved.getIfAvailable();
                if (owner == null) throw new IllegalStateException();
                yield extract(owner.openSaved(actor, id));
            }
            default -> throw new IllegalArgumentException();
        };
    }

    private ExtractedSource extract(StagedInput file) throws IOException {
        try (var content = file.content()) {
            return extractor.extract(file);
        }
    }

    private static void fields(JsonNode input, String value) {
        if (!input.propertyNames().equals(Set.of("type", value))) throw new IllegalArgumentException();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> unreadable() {
        return invalid();
    }

    private static UUID uuid(JsonNode field) {
        if (!field.isString()) throw new IllegalArgumentException();
        var raw = field.asString();
        var id = UUID.fromString(raw);
        if (!id.toString().equalsIgnoreCase(raw)) throw new IllegalArgumentException();
        return id;
    }

    private static String text(JsonNode field) {
        if (!field.isString()) throw new IllegalArgumentException();
        var value = field.asString().strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > 20_000) throw new InvalidText();
        if (value.codePoints().anyMatch(cp -> (cp < 32 && cp != 9 && cp != 10 && cp != 13)
                || cp == 127 || (cp >= 0xD800 && cp <= 0xDFFF))) throw new IllegalArgumentException();
        return value;
    }

    private static ResponseEntity<?> unavailable() {
        return error(503, "DEPENDENCY_UNAVAILABLE", "分析服务暂不可用，请稍后再试");
    }

    private static ResponseEntity<?> invalid() {
        return error(400, "INVALID_REQUEST", "请检查分析输入");
    }

    private static ResponseEntity<?> error(int status, String code, String message) {
        return ResponseEntity.status(status).header("Cache-Control", "no-store")
                .body(Map.of("code", code, "message", message, "requestId",
                        Optional.ofNullable(org.slf4j.MDC.get("requestId")).orElseGet(() -> UUID.randomUUID().toString())));
    }

    private static final class InvalidText extends RuntimeException {}
    private static final class MissingUpload extends RuntimeException {}
}
