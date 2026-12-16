package agendo.user.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
class ApiOriginGuard extends OncePerRequestFilter {
    private final String publicOrigin;
    private final JsonMapper json;

    ApiOriginGuard(@Value("${agendo.public-origin:}") String publicOrigin, JsonMapper json) {
        this.publicOrigin = publicOrigin;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var origins = Collections.list(request.getHeaders(HttpHeaders.ORIGIN));
        if (origins.isEmpty() || (!publicOrigin.isBlank() && origins.equals(List.of(publicOrigin)))) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), Map.of("code", "FORBIDDEN", "message", "请从 AgenDo 网页访问",
                "requestId", UUID.randomUUID().toString()));
    }
}
