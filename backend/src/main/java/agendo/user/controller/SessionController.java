package agendo.user.controller;

import agendo.user.service.UserSessionService;
import agendo.user.api.AccountFields;
import agendo.user.service.UserSessionService.LoginField;
import agendo.user.service.UserSessionService.BrowserSession;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping(path = "/api/v1/session", produces = MediaType.APPLICATION_JSON_VALUE)
public class SessionController {
    private final UserSessionService sessions;
    private final boolean secureCookie;
    private final String publicOrigin;

    public SessionController(UserSessionService sessions,
                             @Value("${agendo.session.secure-cookie:false}") boolean secureCookie,
                             @Value("${agendo.public-origin:}") String publicOrigin) {
        this.sessions = sessions;
        this.secureCookie = secureCookie || publicOrigin.startsWith("https://");
        this.publicOrigin = publicOrigin;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> login(HttpServletRequest request, @RequestBody JsonNode body) {
        if (publicOrigin.isBlank() || !publicOrigin.equals(singleHeader(request, HttpHeaders.ORIGIN))) {
            return error(403, "FORBIDDEN", "请从 AgenDo 网页登录");
        }
        boolean email = body.has("email");
        boolean phone = body.has("phone");
        String field = email ? "email" : phone ? "phone" : "username";
        String identifier = switch (field) {
            case "email" -> AccountFields.email(stringField(body, field));
            case "phone" -> AccountFields.phone(stringField(body, field));
            default -> AccountFields.username(stringField(body, field));
        };
        String password = stringField(body, "password");
        List<Map<String, String>> fields = new ArrayList<>();
        if (identifier == null || email && phone || body.has("username") && (email || phone)) {
            fields.add(fieldError(field, "请选择一种有效的登录方式"));
        }
        if (!validLength(password, 128)) {
            fields.add(fieldError("password", "请输入有效密码"));
        }
        if (!fields.isEmpty()) {
            return invalid(fields);
        }
        var session = sessions.login(email ? LoginField.EMAIL : phone ? LoginField.PHONE : LoginField.USERNAME,
                identifier, password);
        if (session.isEmpty()) {
            return error(401, "AUTH_INVALID", "账号或密码错误");
        }
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE,
                cookie(session.get().cookieValue(), sessions.ttl()).toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store").body(payload(session.get()));
    }

    @GetMapping
    ResponseEntity<?> current(HttpServletRequest request) {
        var session = sessions.fromCookie(readCookie(request));
        if (session.isEmpty()) {
            return authRequired();
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(payload(session.get()));
    }

    @DeleteMapping
    ResponseEntity<?> logout(HttpServletRequest request) {
        var session = sessions.fromCookie(readCookie(request));
        if (session.isEmpty()) {
            return authRequired();
        }
        String csrf = singleHeader(request, "X-CSRF-Token");
        if (csrf == null || !MessageDigest.isEqual(session.get().csrfToken().getBytes(StandardCharsets.UTF_8),
                csrf.getBytes(StandardCharsets.UTF_8))) {
            return error(403, "CSRF_INVALID", "请刷新页面后重试");
        }
        if (!sessions.logout(session.get().session().actor())) {
            return authRequired();
        }
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE,
                cookie("", Duration.ZERO).toString()).header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> invalidJson() {
        return invalid(List.of());
    }

    private static Map<String, ?> payload(BrowserSession browser) {
        var session = browser.session();
        return Map.of("user", Map.of("id", session.actor().userId().decimal(), "username", session.username()),
                "expiresAt", session.expiresAt().toString(), "csrfToken", browser.csrfToken());
    }

    private ResponseCookie cookie(String token, Duration lifetime) {
        return ResponseCookie.from("JSESSIONID", token).path("/").httpOnly(true).secure(secureCookie)
                .sameSite("Lax").maxAge(lifetime).build();
    }

    public static String singleHeader(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (values == null || !values.hasMoreElements()) {
            return null;
        }
        String value = values.nextElement();
        return values.hasMoreElements() ? null : value;
    }

    public static String readCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        var matches = Arrays.stream(cookies).filter(cookie -> "JSESSIONID".equals(cookie.getName())).toList();
        return matches.size() == 1 ? matches.get(0).getValue() : null;
    }

    private static String stringField(JsonNode body, String name) {
        JsonNode value = body.path(name);
        return value.isString() ? value.asString() : null;
    }

    private static boolean validLength(String value, int max) {
        return value != null && !value.isEmpty() && value.codePointCount(0, value.length()) <= max;
    }

    static Map<String, String> fieldError(String field, String message) {
        return Map.of("field", field, "code", "INVALID_REQUEST", "message", message);
    }

    static ResponseEntity<?> invalid(List<Map<String, String>> fields) {
        return ResponseEntity.badRequest().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of(
                "code", "INVALID_REQUEST", "message", "请检查登录信息",
                "requestId", UUID.randomUUID().toString(), "fieldErrors", fields));
    }

    static ResponseEntity<?> authRequired() {
        return error(401, "AUTH_REQUIRED", "请登录后继续");
    }

    static ResponseEntity<?> error(int status, String code, String message) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of("code", code, "message", message, "requestId", UUID.randomUUID().toString()));
    }
}
