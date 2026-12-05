package agendo.user.api;

import agendo.user.service.UserSessionService;
import agendo.user.service.UserSessionService.BrowserSession;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;

@Component
public class BrowserRequest {
    private final UserSessionService sessions;

    public BrowserRequest(UserSessionService sessions) {
        this.sessions = sessions;
    }

    public Optional<BrowserSession> authenticate(HttpServletRequest request) {
        var cookies = request.getCookies();
        if (cookies == null) return Optional.empty();
        var matches = Arrays.stream(cookies).filter(cookie -> cookie.getName().equals("JSESSIONID")).toList();
        return matches.size() == 1 ? sessions.fromCookie(matches.get(0).getValue()) : Optional.empty();
    }

    public boolean validCsrf(HttpServletRequest request, BrowserSession session) {
        var tokens = Collections.list(request.getHeaders("X-CSRF-Token"));
        return tokens.size() == 1 && tokens.get(0).length() == 43
                && MessageDigest.isEqual(session.csrfToken().getBytes(StandardCharsets.UTF_8),
                tokens.get(0).getBytes(StandardCharsets.UTF_8));
    }
}
