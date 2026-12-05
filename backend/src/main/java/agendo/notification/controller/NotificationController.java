package agendo.notification.controller;

import agendo.common.contract.PosId;
import agendo.notification.service.NotificationInbox;
import agendo.user.service.UserSessionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {
    private final UserSessionService sessions;
    private final NotificationInbox inbox;

    public NotificationController(UserSessionService sessions, NotificationInbox inbox) {
        this.sessions = sessions;
        this.inbox = inbox;
    }

    @GetMapping
    public ResponseEntity<?> list(HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        var session = session(request);
        if (session == null) return error(401, "AUTH_REQUIRED", "请登录后查看通知");
        try {
            if (!Set.of("unreadOnly", "includeDismissed", "limit", "cursor").containsAll(query.keySet())
                    || query.values().stream().anyMatch(values -> values.size() != 1)) {
                throw new IllegalArgumentException("Invalid query");
            }
            var limit = query.getFirst("limit");
            if (limit != null && !limit.matches("[1-9][0-9]{0,2}")) throw new IllegalArgumentException("Invalid limit");
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(inbox.list(
                    session.session().actor().userId(), flag(query.getFirst("unreadOnly")),
                    flag(query.getFirst("includeDismissed")), limit == null ? 25 : Integer.parseInt(limit),
                    query.getFirst("cursor")));
        } catch (IllegalArgumentException invalid) {
            return error(400, "INVALID_REQUEST", "请检查通知筛选条件");
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<?> update(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        var session = session(request);
        if (session == null) return error(401, "AUTH_REQUIRED", "请登录后更新通知");
        var tokens = java.util.Collections.list(request.getHeaders("X-CSRF-Token"));
        if (tokens.size() != 1 || !MessageDigest.isEqual(session.csrfToken().getBytes(StandardCharsets.UTF_8),
                tokens.get(0).getBytes(StandardCharsets.UTF_8))) {
            return error(403, "CSRF_INVALID", "请刷新页面后重试");
        }
        try {
            if (!body.isObject() || body.isEmpty() || body.propertyNames().stream()
                    .anyMatch(key -> !Set.of("read", "dismissed").contains(key) || !body.path(key).isBoolean())) {
                throw new IllegalArgumentException("Invalid notification update");
            }
            var result = inbox.update(session.session().actor().userId(), PosId.parse(id),
                    body.has("read") ? body.path("read").asBoolean() : null,
                    body.has("dismissed") ? body.path("dismissed").asBoolean() : null);
            if (result.isEmpty()) return error(404, "RESOURCE_NOT_FOUND", "找不到这条通知");
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(result.get());
        } catch (IllegalArgumentException invalid) {
            return error(400, "INVALID_REQUEST", "请检查通知更新内容");
        }
    }

    private UserSessionService.BrowserSession session(HttpServletRequest request) {
        if (request.getCookies() == null) return null;
        var cookies = Arrays.stream(request.getCookies()).filter(cookie -> "JSESSIONID".equals(cookie.getName())).toList();
        return cookies.size() == 1 ? sessions.fromCookie(cookies.get(0).getValue()).orElse(null) : null;
    }

    private static boolean flag(String value) {
        if (value == null || value.equals("false")) return false;
        if (value.equals("true")) return true;
        throw new IllegalArgumentException("Invalid boolean");
    }

    private static ResponseEntity<?> error(int status, String code, String message) {
        return ResponseEntity.status(status).header("Cache-Control", "no-store")
                .body(Map.of("code", code, "message", message, "requestId", UUID.randomUUID().toString()));
    }
}
