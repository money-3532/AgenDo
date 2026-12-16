package agendo.calendar.controller;

import agendo.calendar.api.CalendarModuleApi;
import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.calendar.entity.CalendarEvent;
import agendo.calendar.service.CalendarScopeService;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.user.service.UserSessionService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/calendar")
public class CalendarController {
    private final CalendarModuleApi calendar;
    private final UserSessionService sessions;
    private final ObjectProvider<CalendarCompositeCreate> composite;
    private final CalendarScopeService scope;

    public CalendarController(CalendarModuleApi calendar, UserSessionService sessions,
                              ObjectProvider<CalendarCompositeCreate> composite, CalendarScopeService scope) {
        this.calendar = calendar;
        this.sessions = sessions;
        this.composite = composite;
        this.scope = scope;
    }

    @PostMapping("/events")
    ResponseEntity<Event> create(HttpServletRequest request, @RequestBody JsonNode body,
                                 @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        var actor = actor(request, true);
        var command = new CreateEventRequest(body);
        boolean links = hasReferences(body, "links");
        boolean assets = hasReferences(body, "newAssets");
        var idempotencyKey = idempotencyKey(key, assets);
        if (!links && !assets && idempotencyKey.isEmpty()) {
            return ResponseEntity.status(201).body(calendar.create(actor, command));
        }
        var provider = composite.getIfAvailable();
        if (provider == null) throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "关联保存暂不可用");
        return ResponseEntity.status(201).body(provider.create(actor, command, idempotencyKey));
    }

    @GetMapping("/events/{id}")
    Event read(HttpServletRequest request, @PathVariable String id) {
        return calendar.read(actor(request, false), pathId(id));
    }

    @PostMapping("/conflicts")
    Map<String, java.util.List<Event>> conflicts(HttpServletRequest request, @RequestBody JsonNode body) {
        return Map.of("conflicts", calendar.conflicts(actor(request, true), body));
    }

    @GetMapping("/occurrences")
    Page<Event> occurrences(HttpServletRequest request, @RequestParam String from, @RequestParam String to,
                            @RequestParam(required = false) String cursor,
                            @RequestParam(defaultValue = "25") int limit) {
        return calendar.occurrences(actor(request, false), from, to, cursor, limit);
    }

    @GetMapping("/series/{sid}/occurrences/{no}")
    Event occurrence(HttpServletRequest request, @PathVariable("sid") String series, @PathVariable("no") String number) {
        return calendar.occurrence(actor(request, false), pathId(series), pathId(number));
    }

    @PatchMapping("/series/{sid}/occurrences/{no}")
    CalendarScopeService.ScopeResult editOccurrence(HttpServletRequest request, @PathVariable("sid") String series,
                                                     @PathVariable("no") String number, @RequestBody JsonNode body) {
        return scope.edit(actor(request, true), pathId(series), pathId(number), body);
    }

    @DeleteMapping("/series/{sid}/occurrences/{no}")
    CalendarModuleApi.Deleted deleteOccurrence(HttpServletRequest request, @PathVariable("sid") String series,
                                               @PathVariable("no") String number, @RequestParam String revision,
                                               @RequestParam String scope) {
        return this.scope.delete(actor(request, true), pathId(series), pathId(number), pathId(revision), scope);
    }

    @PatchMapping("/events/{id}")
    Event update(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode body) {
        return calendar.update(actor(request, true), pathId(id), body);
    }

    @DeleteMapping("/events/{id}")
    CalendarModuleApi.Deleted delete(HttpServletRequest request, @PathVariable String id,
                                     @RequestParam String revision) {
        return calendar.delete(actor(request, true), pathId(id), pathId(revision));
    }

    private SessionActor actor(HttpServletRequest request, boolean write) {
        var cookies = request.getCookies();
        var sessionCookies = cookies == null ? java.util.List.<Cookie>of()
                : Arrays.stream(cookies).filter(cookie -> "JSESSIONID".equals(cookie.getName())).toList();
        var session = sessions.fromCookie(sessionCookies.size() == 1 ? sessionCookies.get(0).getValue() : null)
                .orElseThrow(() -> new Failure(401, "AUTH_REQUIRED", "请登录后继续"));
        if (write) {
            var tokens = Collections.list(request.getHeaders("X-CSRF-Token"));
            if (tokens.size() != 1 || !MessageDigest.isEqual(session.csrfToken().getBytes(StandardCharsets.UTF_8),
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
            throw CalendarEvent.invalid("日程编号无效");
        }
    }

    private static boolean hasReferences(JsonNode body, String field) {
        var items = body.path(field);
        if (items.isMissingNode()) return false;
        if (!items.isArray() || items.size() > 20) throw CalendarEvent.invalid("关联项格式无效");
        return !items.isEmpty();
    }

    private static Optional<UUID> idempotencyKey(String key, boolean required) {
        if (key == null && !required) return Optional.empty();
        if (key == null || !key.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
            throw CalendarEvent.invalid("重复提交校验值无效");
        }
        return Optional.of(UUID.fromString(key));
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<?> failure(Failure failure) {
        return ResponseEntity.status(failure.status()).body(Map.of(
                "code", failure.code(), "message", failure.getMessage(), "requestId", UUID.randomUUID().toString()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> invalidJson() {
        return failure(CalendarEvent.invalid("日程请求格式无效"));
    }
}
