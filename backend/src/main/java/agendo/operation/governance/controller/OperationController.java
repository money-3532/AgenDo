package agendo.operation.governance.controller;

import agendo.operation.governance.service.OperationPlanService;
import agendo.operation.governance.service.OperationRecoveryService;
import agendo.operation.governance.service.OperationUndoService;
import agendo.operation.governance.service.OperationPlanService.Problem;
import agendo.user.service.UserSessionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;

import static agendo.user.controller.SessionController.readCookie;
import static agendo.user.controller.SessionController.singleHeader;

@RestController
@RequestMapping(path = "/api/v1/operations", produces = MediaType.APPLICATION_JSON_VALUE)
public class OperationController {
    private final OperationPlanService plans;
    private final UserSessionService sessions;
    private final OperationRecoveryService recovery;
    private final OperationUndoService undo;

    public OperationController(OperationPlanService plans, UserSessionService sessions, OperationRecoveryService recovery,
                               OperationUndoService undo) {
        this.plans = plans;
        this.sessions = sessions;
        this.recovery = recovery;
        this.undo = undo;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> preview(HttpServletRequest request, @RequestBody JsonNode body) {
        var session = requireSession(request, true);
        String key = singleHeader(request, "Idempotency-Key");
        if (key == null || !key.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
            throw new Problem(400, "INVALID_REQUEST", "请求缺少有效的操作标识");
        }
        var result = plans.preview(session.session().actor(), UUID.fromString(key), body);
        return ResponseEntity.status(result.created() ? 201 : 200)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").body(result.operation());
    }

    @PutMapping(path = "/{id}/plan", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> revise(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        var actor = requireSession(request, true).session().actor();
        return success(200, plans.revise(actor, operationId(id), body));
    }

    @PostMapping(path = "/{id}/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> confirm(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        var actor = requireSession(request, true).session().actor();
        return success(202, plans.confirm(actor, operationId(id), body));
    }

    @GetMapping("/{id}")
    ResponseEntity<?> get(HttpServletRequest request, @PathVariable String id) {
        var actor = requireSession(request, false).session().actor();
        return success(200, plans.get(actor, operationId(id)));
    }

    @PostMapping(path = "/{id}/retry", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> retry(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        var actor = requireSession(request, true).session().actor();
        return success(202, recovery.retry(actor, operationId(id), body));
    }

    @PostMapping(path = "/{id}/stop", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> stop(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        var actor = requireSession(request, true).session().actor();
        return success(202, recovery.stop(actor, operationId(id), body));
    }

    @PostMapping(path = "/{id}/close-shortcut", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> closeShortcut(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        var actor = requireSession(request, true).session().actor();
        recovery.closeShortcut(actor, operationId(id), body);
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    @PostMapping(path = "/{id}/undo-preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> undoPreview(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        return success(200, undo.preview(requireSession(request, true).session().actor(), operationId(id), body));
    }

    @PostMapping(path = "/{id}/undo-confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> undoConfirm(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        return success(202, undo.confirm(requireSession(request, true).session().actor(), operationId(id), body));
    }

    private UserSessionService.BrowserSession requireSession(HttpServletRequest request, boolean write) {
        var session = sessions.fromCookie(readCookie(request))
                .orElseThrow(() -> new Problem(401, "AUTH_REQUIRED", "请登录后继续"));
        if (write) {
            String csrf = singleHeader(request, "X-CSRF-Token");
            if (csrf == null || !MessageDigest.isEqual(session.csrfToken().getBytes(StandardCharsets.US_ASCII),
                    csrf.getBytes(StandardCharsets.UTF_8))) {
                throw new Problem(403, "CSRF_INVALID", "请刷新页面后重试");
            }
        }
        return session;
    }

    private static UUID operationId(String value) {
        if (!value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new Problem(400, "INVALID_REQUEST", "操作标识无效");
        }
        return UUID.fromString(value);
    }

    private static ResponseEntity<?> success(int status, Object body) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<?> problem(Problem problem) {
        return ResponseEntity.status(problem.status()).header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of("code", problem.code(), "message", problem.getMessage(),
                        "requestId", UUID.randomUUID().toString()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> invalidJson() {
        return problem(new Problem(400, "INVALID_REQUEST", "请检查计划内容"));
    }
}
