package agendo.todo.controller;

import agendo.common.contract.PhasePorts.CreateTodoRequest;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.TodoCompositeCreate;
import agendo.common.contract.PosId;
import agendo.todo.api.TodoModuleApi.Failure;
import agendo.todo.service.TodoService;
import agendo.user.service.UserSessionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/todos")
public class TodoController {
    private final TodoService todos;
    private final UserSessionService sessions;
    private final ObjectProvider<TodoCompositeCreate> composite;

    public TodoController(TodoService todos, UserSessionService sessions, ObjectProvider<TodoCompositeCreate> composite) {
        this.todos = todos;
        this.sessions = sessions;
        this.composite = composite;
    }

    @PostMapping
    ResponseEntity<?> create(@CookieValue(name = "JSESSIONID", required = false) String cookie,
                             HttpServletRequest request, @RequestBody JsonNode body,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        var actor = actor(cookie, request);
        var command = new CreateTodoRequest(body);
        boolean links = hasReferences(body, "links");
        boolean assets = hasReferences(body, "newAssets");
        if (!links && !assets) return ResponseEntity.status(201).body(todos.create(actor, command));
        var idempotencyKey = idempotencyKey(key, assets);
        var provider = composite.getIfAvailable();
        if (provider == null) throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "暂时无法保存关联资料");
        return ResponseEntity.status(201).body(provider.create(actor, command, idempotencyKey));
    }

    @GetMapping
    Object list(@CookieValue(name = "JSESSIONID", required = false) String cookie,
                @RequestParam Map<String, String> query) {
        return todos.list(actor(cookie, null), query);
    }

    @GetMapping("/{id}")
    Object read(@CookieValue(name = "JSESSIONID", required = false) String cookie, @PathVariable String id) {
        return todos.read(actor(cookie, null), pathId(id));
    }

    @PatchMapping("/{id}")
    Object update(@CookieValue(name = "JSESSIONID", required = false) String cookie, @PathVariable String id,
                  HttpServletRequest request, @RequestBody JsonNode body) {
        return todos.update(actor(cookie, request), pathId(id), body);
    }

    @PostMapping("/{id}/state")
    Object state(@CookieValue(name = "JSESSIONID", required = false) String cookie, @PathVariable String id,
                 HttpServletRequest request, @RequestBody JsonNode body) {
        return todos.state(actor(cookie, request), pathId(id), body);
    }

    @DeleteMapping("/{id}")
    Object delete(@CookieValue(name = "JSESSIONID", required = false) String cookie, @PathVariable String id,
                  HttpServletRequest request, @RequestParam String revision) {
        return todos.delete(actor(cookie, request), pathId(id), pathId(revision));
    }

    private SessionActor actor(String cookie, HttpServletRequest write) {
        var session = sessions.fromCookie(cookie)
                .orElseThrow(() -> new Failure(401, "AUTH_REQUIRED", "请登录后继续"));
        if (write != null) {
            var tokens = Collections.list(write.getHeaders("X-CSRF-Token"));
            if (tokens.size() != 1 || !MessageDigest.isEqual(
                    session.csrfToken().getBytes(StandardCharsets.UTF_8),
                    tokens.get(0).getBytes(StandardCharsets.UTF_8))) {
                throw new Failure(403, "CSRF_INVALID", "请刷新页面后重试");
            }
        }
        return session.session().actor();
    }

    private static PosId pathId(String id) {
        try {
            return PosId.parse(id);
        } catch (IllegalArgumentException invalid) {
            throw new Failure(400, "INVALID_REQUEST", "待办编号无效");
        }
    }

    private static boolean hasReferences(JsonNode body, String field) {
        var items = body.path(field);
        if (items.isMissingNode()) return false;
        if (!items.isArray() || items.size() > 20) {
            throw new Failure(400, "INVALID_REQUEST", "关联项格式无效");
        }
        return !items.isEmpty();
    }

    private static Optional<UUID> idempotencyKey(String key, boolean required) {
        if (key == null && !required) return Optional.empty();
        if (key == null || !key.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
            throw new Failure(400, "INVALID_REQUEST", "重复提交校验值无效");
        }
        return Optional.of(UUID.fromString(key));
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<?> failure(Failure failure) {
        return ResponseEntity.status(failure.status()).body(Map.of(
                "code", failure.code(), "message", failure.getMessage(), "requestId", UUID.randomUUID().toString()));
    }
}
