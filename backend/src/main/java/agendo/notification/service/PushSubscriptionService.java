package agendo.notification.service;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import agendo.user.service.UserSessionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class PushSubscriptionService {
    private final JdbcTemplate jdbc;
    private final UserSessionService sessions;
    private final Clock clock;
    private final java.util.Set<String> allowedHosts;

    public PushSubscriptionService(JdbcTemplate jdbc, UserSessionService sessions, Clock clock,
            @Value("${agendo.push.allowed-hosts:fcm.googleapis.com,updates.push.services.mozilla.com}") String hosts) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.clock = clock;
        this.allowedHosts = Arrays.stream(hosts.split(",")).map(String::strip)
                .map(host -> host.toLowerCase(Locale.ROOT)).filter(host -> !host.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    public record Registration(PosId id, boolean created) {}

    @Transactional
    public Registration register(SessionActor actor, String endpoint, byte[] key, byte[] auth, Instant expires) {
        if (!allowed(endpoint) || (expires != null && !expires.isAfter(clock.instant()))) {
            throw new IllegalArgumentException("Subscription endpoint or expiry is invalid");
        }
        if (!sessions.lockActiveSession(actor)) throw new InactiveSession();
        var hash = endpointHash(endpoint);
        boolean created;
        try {
            jdbc.update("""
                    INSERT INTO push_subscription(user_id,session_id,endpoint_hash,endpoint,client_key,auth_secret,expires_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, actor.userId().toJdbc(), uuid(actor.sessionId()), hash, endpoint, key, auth,
                    expires == null ? null : ReminderScheduleService.utc(expires));
            created = true;
        } catch (DuplicateKeyException duplicateEndpoint) {
            created = false;
        }
        int rows = jdbc.update("""
                UPDATE push_subscription SET session_id=?,client_key=?,auth_secret=?,expires_at=?,revoked_at=NULL
                WHERE endpoint_hash=? AND user_id=?
                """, uuid(actor.sessionId()), key, auth, expires == null ? null : ReminderScheduleService.utc(expires),
                hash, actor.userId().toJdbc());
        if (rows == 0) return null;
        var id = jdbc.queryForObject("SELECT id FROM push_subscription WHERE endpoint_hash=? AND user_id=?",
                java.math.BigDecimal.class, hash, actor.userId().toJdbc());
        return new Registration(PosId.fromJdbc(id), created);
    }

    @Transactional
    public boolean revoke(SessionActor actor, PosId id) {
        if (!sessions.lockActiveSession(actor)) throw new InactiveSession();
        return jdbc.update("""
                UPDATE push_subscription SET revoked_at=COALESCE(revoked_at,?)
                WHERE id=? AND user_id=? AND session_id=?
                """, ReminderScheduleService.utc(clock.instant()), id.toJdbc(), actor.userId().toJdbc(),
                uuid(actor.sessionId())) == 1;
    }

    public boolean allowed(String endpoint) {
        if (endpoint.isEmpty() || endpoint.length() > 2048 || endpoint.chars().anyMatch(c -> c < 33 || c > 126)) return false;
        try {
            var uri = URI.create(endpoint);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getFragment() != null || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
            var host = uri.getHost().toLowerCase(Locale.ROOT);
            return host.matches("[a-z0-9.-]+\\.[a-z][a-z0-9-]*") && allowedHosts.contains(host);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static byte[] endpointHash(String endpoint) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(endpoint.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static byte[] uuid(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    public static final class InactiveSession extends RuntimeException {}
}
