package agendo.notification.controller;

import agendo.common.contract.PosId;
import agendo.notification.service.PushSubscriptionService;
import agendo.user.api.BrowserRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/push-subscriptions")
public class PushSubscriptionController {
    private final BrowserRequest browser;
    private final PushSubscriptionService subscriptions;

    public PushSubscriptionController(BrowserRequest browser, PushSubscriptionService subscriptions) {
        this.browser = browser;
        this.subscriptions = subscriptions;
    }

    @PostMapping
    public ResponseEntity<?> register(HttpServletRequest request, @RequestBody JsonNode body) {
        var session = browser.authenticate(request).orElse(null);
        if (session == null) return unauthorized();
        if (!browser.validCsrf(request, session)) return csrf();
        try {
            var keys = body.path("keys");
            if (!body.isObject() || !Set.of("endpoint", "keys", "expirationTime").containsAll(body.propertyNames())
                    || !body.path("endpoint").isString() || !keys.isObject()
                    || !keys.propertyNames().equals(Set.of("p256dh", "auth"))) return invalid();
            var expiration = body.path("expirationTime");
            Instant expires = null;
            if (!expiration.isMissingNode() && !expiration.isNull()) {
                if (!expiration.isIntegralNumber() || !expiration.canConvertToLong()
                        || expiration.asLong() < 0 || expiration.asLong() > 253402300799999L) return invalid();
                expires = Instant.ofEpochMilli(expiration.asLong());
            }
            byte[] key = key(keys.path("p256dh"), 65);
            if (key[0] != 4) return invalid();
            byte[] auth = key(keys.path("auth"), 16);
            var result = subscriptions.register(session.session().actor(), body.path("endpoint").asString(), key, auth, expires);
            if (result == null) return missing();
            return ResponseEntity.status(result.created() ? 201 : 200).header("Cache-Control", "no-store")
                    .body(Map.of("id", result.id(), "active", true));
        } catch (PushSubscriptionService.InactiveSession unauthorized) {
            return unauthorized();
        } catch (IllegalArgumentException invalid) {
            return invalid();
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> revoke(HttpServletRequest request, @PathVariable String id) {
        var session = browser.authenticate(request).orElse(null);
        if (session == null) return unauthorized();
        if (!browser.validCsrf(request, session)) return csrf();
        try {
            return subscriptions.revoke(session.session().actor(), PosId.parse(id))
                    ? ResponseEntity.noContent().header("Cache-Control", "no-store").build() : missing();
        } catch (PushSubscriptionService.InactiveSession unauthorized) {
            return unauthorized();
        } catch (IllegalArgumentException invalid) {
            return invalid();
        }
    }

    private static byte[] key(JsonNode input, int length) {
        if (!input.isString()) throw new IllegalArgumentException();
        var raw = input.asString();
        if (raw.length() != (length * 8 + 5) / 6) throw new IllegalArgumentException();
        var bytes = Base64.getUrlDecoder().decode(raw);
        if (bytes.length != length || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(raw)) {
            throw new IllegalArgumentException();
        }
        return bytes;
    }

    private static ResponseEntity<?> invalid() { return error(400, "INVALID_REQUEST", "请检查设备订阅"); }
    private static ResponseEntity<?> unauthorized() { return error(401, "AUTH_REQUIRED", "请登录后继续"); }
    private static ResponseEntity<?> csrf() { return error(403, "CSRF_INVALID", "请刷新页面后重试"); }
    private static ResponseEntity<?> missing() { return error(404, "RESOURCE_NOT_FOUND", "找不到设备订阅"); }

    private static ResponseEntity<?> error(int status, String code, String message) {
        return ResponseEntity.status(status).header("Cache-Control", "no-store")
                .body(Map.of("code", code, "message", message, "requestId", UUID.randomUUID().toString()));
    }
}
