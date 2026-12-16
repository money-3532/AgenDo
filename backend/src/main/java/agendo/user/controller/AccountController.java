package agendo.user.controller;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.user.api.AccountFields;
import agendo.user.service.AccountService;
import agendo.user.service.AccountService.Contact;
import agendo.user.service.AccountService.Problem;
import agendo.user.service.AccountService.Purpose;
import agendo.user.service.UserSessionService;
import agendo.user.service.VerificationDelivery.Channel;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
class AccountController {
    private final AccountService accounts;
    private final UserSessionService sessions;
    private final String origin;
    private final boolean trustedProxy;

    AccountController(AccountService accounts, UserSessionService sessions,
                      @Value("${agendo.public-origin:}") String origin,
                      @Value("${agendo.account.trusted-proxy:false}") boolean trustedProxy) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.origin = origin;
        this.trustedProxy = trustedProxy;
    }

    @GetMapping("/account-capabilities")
    ResponseEntity<?> capabilities() {
        return response(200, Map.of("registration", accounts.registrationEnabled(),
                "email", accounts.available(Channel.EMAIL), "phone", accounts.available(Channel.SMS)));
    }

    @PostMapping(path = "/account-verifications", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> issue(HttpServletRequest request, @RequestBody JsonNode body) {
        requireOrigin(request);
        var purpose = switch (value(body, "purpose", "请选择验证码用途")) {
            case "REGISTER" -> Purpose.REGISTER;
            case "RESET" -> Purpose.RESET;
            case "BIND" -> Purpose.BIND;
            default -> throw invalid("purpose", "请选择验证码用途");
        };
        var actor = purpose == Purpose.BIND ? requireSession(request, true) : null;
        UUID id = accounts.issue(purpose, contact(body), source(request), actor);
        return response(202, Map.of("verificationId", id.toString()));
    }

    @PostMapping(path = "/accounts", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> register(HttpServletRequest request, @RequestBody JsonNode body) {
        requireOrigin(request);
        if (!accounts.registrationEnabled()) throw new Problem(403, "REGISTRATION_DISABLED", "暂未开放注册");
        var username = AccountFields.username(text(body, "username"));
        if (username == null) throw invalid("username", "请输入有效用户名");
        return response(201, accounts.register(contact(body), verificationId(body), code(body), username, password(body)));
    }

    @PostMapping(path = "/password-resets", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> reset(HttpServletRequest request, @RequestBody JsonNode body) {
        requireOrigin(request);
        accounts.reset(contact(body), verificationId(body), code(body), password(body));
        return response(204, null);
    }

    @GetMapping("/account/contact-bindings")
    ResponseEntity<?> bindings(HttpServletRequest request) {
        return response(200, accounts.bindings(requireSession(request, false)));
    }

    @PostMapping(path = "/account/contact-bindings", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> bind(HttpServletRequest request, @RequestBody JsonNode body) {
        requireOrigin(request);
        var actor = requireSession(request, true);
        String password = text(body, "currentPassword");
        if (!AccountFields.length(password, 1, 128)) throw invalid("currentPassword", "请输入当前密码");
        accounts.bind(actor, contact(body), verificationId(body), code(body), password);
        return response(204, null);
    }

    private void requireOrigin(HttpServletRequest request) {
        if (origin.isBlank() || !origin.equals(SessionController.singleHeader(request, HttpHeaders.ORIGIN))) {
            throw new Problem(403, "FORBIDDEN", "请从 AgenDo 网页访问");
        }
    }

    private String source(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        if (trustedProxy && ("127.0.0.1".equals(remote) || "::1".equals(remote) || "0:0:0:0:0:0:0:1".equals(remote))) {
            String client = SessionController.singleHeader(request, "X-Agendo-Client-IP");
            if (client != null && client.length() <= 45 && client.matches("[0-9.]+|[0-9a-fA-F:.]*:[0-9a-fA-F:.]+")) {
                return client;
            }
        }
        return remote;
    }

    private SessionActor requireSession(HttpServletRequest request, boolean write) {
        var session = sessions.fromCookie(SessionController.readCookie(request))
                .orElseThrow(() -> new Problem(401, "AUTH_REQUIRED", "请登录后继续"));
        if (write) {
            String token = SessionController.singleHeader(request, "X-CSRF-Token");
            if (token == null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                    session.csrfToken().getBytes(StandardCharsets.UTF_8))) {
                throw new Problem(403, "CSRF_INVALID", "请刷新页面后重试");
            }
        }
        return session.session().actor();
    }

    private static Contact contact(JsonNode body) {
        if (body.has("email") == body.has("phone")) throw invalid("contact", "请选择一种联系方式");
        var channel = body.has("email") ? Channel.EMAIL : Channel.SMS;
        String input = text(body, channel.field());
        String contact = channel == Channel.EMAIL ? AccountFields.email(input) : AccountFields.phone(input);
        if (contact == null) throw invalid(channel.field(), "请输入有效的" + (channel == Channel.EMAIL ? "邮箱" : "中国大陆手机号"));
        return new Contact(channel, contact);
    }

    private static String code(JsonNode body) {
        String code = value(body, "code", "请输入六位验证码");
        if (!code.matches("[0-9]{6}")) throw invalid("code", "请输入六位验证码");
        return code;
    }

    private static UUID verificationId(JsonNode body) {
        var value = value(body, "verificationId", "请先获取验证码");
        try {
            var id = UUID.fromString(value);
            if (id.version() == 4 && id.toString().equals(value)) return id;
        } catch (IllegalArgumentException ignored) {
            // Validation response is shared for all invalid verification identifiers.
        }
        throw invalid("verificationId", "请重新获取验证码");
    }

    private static String password(JsonNode body) {
        String password = text(body, "password");
        if (!AccountFields.newPassword(password)) throw invalid("password", "密码须为 8–128 位，包含英文字母和数字");
        if (!password.equals(text(body, "confirmPassword"))) throw invalid("confirmPassword", "两次密码输入不一致");
        return password;
    }

    private static String value(JsonNode body, String field, String message) {
        String text = text(body, field);
        if (text == null) throw invalid(field, message);
        return text;
    }

    private static String text(JsonNode body, String field) {
        var value = body.path(field);
        return value.isString() ? value.asString() : null;
    }

    private static IllegalField invalid(String field, String message) { return new IllegalField(field, message); }

    @ExceptionHandler(IllegalField.class)
    ResponseEntity<?> fieldError(IllegalField field) {
        return response(400, Map.of("code", "INVALID_REQUEST", "message", field.getMessage(),
                "requestId", UUID.randomUUID().toString(),
                "fieldErrors", List.of(SessionController.fieldError(field.field, field.getMessage()))));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> invalidJson() { return SessionController.error(400, "INVALID_REQUEST", "请求内容无效"); }

    @ExceptionHandler(Problem.class)
    ResponseEntity<?> problem(Problem problem) {
        return SessionController.error(problem.status(), problem.code(), problem.getMessage());
    }

    private static ResponseEntity<?> response(int status, Object body) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }

    private static final class IllegalField extends RuntimeException {
        private final String field;
        private IllegalField(String field, String message) { super(message); this.field = field; }
    }
}
