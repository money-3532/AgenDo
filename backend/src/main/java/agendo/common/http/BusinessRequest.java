package agendo.common.http;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import agendo.user.service.UserSessionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

@Component
public class BusinessRequest {
    private final UserSessionService sessions;

    public BusinessRequest(UserSessionService sessions) {
        this.sessions = sessions;
    }

    public SessionActor actor(HttpServletRequest request, boolean write) {
        var cookies = request.getCookies();
        var tokens = cookies == null ? java.util.List.<String>of() : Arrays.stream(cookies)
                .filter(cookie -> "JSESSIONID".equals(cookie.getName())).map(cookie -> cookie.getValue()).toList();
        var browser = sessions.fromCookie(tokens.size() == 1 ? tokens.get(0) : null)
                .orElseThrow(() -> new Failure(401, "AUTH_REQUIRED", "请登录后继续"));
        if (write) {
            var headers = Collections.list(request.getHeaders("X-CSRF-Token"));
            if (headers.size() != 1 || !MessageDigest.isEqual(headers.get(0).getBytes(StandardCharsets.UTF_8),
                    browser.csrfToken().getBytes(StandardCharsets.UTF_8))) {
                throw new Failure(403, "CSRF_INVALID", "请刷新页面后重试");
            }
        }
        return browser.session().actor();
    }

    public static PosId id(String value) {
        try {
            return PosId.parse(value);
        } catch (IllegalArgumentException invalid) {
            throw invalid();
        }
    }

    public static PosId id(JsonNode value) {
        if (!value.isString()) throw invalid();
        return id(value.asString());
    }

    public static int limit(String value) {
        if (!value.matches("[1-9][0-9]?|100")) throw invalid();
        return Integer.parseInt(value);
    }

    public static agendo.common.contract.PhasePorts.ResourceType type(String value) {
        try {
            return agendo.common.contract.PhasePorts.ResourceType.valueOf(value);
        } catch (IllegalArgumentException invalidType) {
            throw invalid();
        }
    }

    public static String text(JsonNode node, int max) {
        if (!node.isString()) throw invalid();
        return text(node.asString(), max);
    }

    public static String text(String value, int max) {
        String result = value.replaceAll("^ +| +$", "");
        if (result.isEmpty() || result.codePointCount(0, result.length()) > max
                || result.codePoints().anyMatch(Character::isISOControl)) throw validation();
        return result;
    }

    public static Failure invalid() { return new Failure(400, "INVALID_REQUEST", "请检查提交的信息"); }
    public static Failure missing() { return new Failure(404, "RESOURCE_NOT_FOUND", "找不到该内容"); }
    public static Failure conflict() { return new Failure(409, "REVISION_CONFLICT", "内容已更新，请刷新后重试"); }
    public static Failure validation() { return new Failure(422, "VALIDATION_FAILED", "提交内容不符合要求"); }

    public static class Failure extends RuntimeException {
        private final int status;
        private final String code;

        public Failure(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }
        public String code() { return code; }
    }

    record ErrorBody(String code, String message, UUID requestId) {}
}
