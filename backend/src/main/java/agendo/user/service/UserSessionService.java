package agendo.user.service;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.SessionExitHandler;
import agendo.common.contract.PosId;
import agendo.user.api.UserModuleApi;
import agendo.user.entity.UserAccount;
import agendo.user.entity.UserSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

@Service
public class UserSessionService implements UserModuleApi {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    private static final byte[] CSRF_CONTEXT = "agendo/session/csrf/v1".getBytes(StandardCharsets.US_ASCII);
    private static final String ACTIVE_SESSION = """
            SELECT s.id, s.user_id, s.expires_at, a.login_name
            FROM user_session s JOIN user_account a ON a.id = s.user_id
            WHERE a.enabled = TRUE AND s.revoked_at IS NULL AND s.expires_at > ? AND
            """;
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final String dummyHash;
    private final Clock clock;
    private final Duration ttl;
    private final ObjectProvider<SessionExitHandler> exitHandlers;

    public UserSessionService(JdbcTemplate jdbc, PasswordEncoder passwords, Clock clock,
                              @Value("${agendo.session.ttl:PT8H}") String ttl,
                              ObjectProvider<SessionExitHandler> exitHandlers) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
        this.clock = clock;
        this.ttl = Duration.parse(ttl);
        if (this.ttl.isZero() || this.ttl.isNegative()) {
            throw new IllegalArgumentException("Session lifetime must be positive");
        }
        this.exitHandlers = exitHandlers;
    }

    @Transactional
    public Optional<BrowserSession> login(String username, String password) {
        return login(LoginField.USERNAME, username, password);
    }

    public enum LoginField { USERNAME, EMAIL, PHONE }

    @Transactional
    public Optional<BrowserSession> login(LoginField field, String identifier, String password) {
        String column = switch (field) {
            case USERNAME -> "login_name";
            case EMAIL -> "email";
            case PHONE -> "phone";
        };
        var account = jdbc.query("SELECT id, login_name, password_hash, enabled FROM user_account WHERE " + column + " = ?",
                (row, index) -> new UserAccount(PosId.fromJdbc(row.getBigDecimal("id")),
                row.getString("login_name"), row.getString("password_hash"), row.getBoolean("enabled")),
                identifier).stream().findFirst();
        boolean matches = passwords.matches(password, account.map(UserAccount::passwordHash).orElse(dummyHash));
        if (!matches || account.isEmpty() || !account.get().enabled()) {
            return Optional.empty();
        }

        var user = account.get();
        var lockedHash = jdbc.query("""
                SELECT password_hash FROM user_account WHERE id = ? AND enabled = TRUE FOR UPDATE
                """, (row, index) -> row.getString("password_hash"), user.id().toJdbc()).stream().findFirst();
        if (lockedHash.filter(user.passwordHash()::equals).isEmpty()) {
            return Optional.empty();
        }

        UUID id = UUID.randomUUID();
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        var actor = new SessionActor(user.id(), id);
        Instant expiresAt = now().plus(ttl);
        jdbc.update("INSERT INTO user_session(id,user_id,token_hash,expires_at) VALUES (?,?,?,?)",
                uuidBytes(id), user.id().toJdbc(), digest(secret), utc(expiresAt));
        return Optional.of(new BrowserSession(new UserSession(actor, user.username(), expiresAt),
                URL_ENCODER.encodeToString(secret), csrfToken(secret)));
    }

    public Optional<BrowserSession> fromCookie(String token) {
        if (token == null || token.length() != 43) {
            return Optional.empty();
        }
        try {
            byte[] secret = URL_DECODER.decode(token);
            if (!URL_ENCODER.encodeToString(secret).equals(token)) {
                return Optional.empty();
            }
            return active("s.token_hash = ?", digest(secret))
                    .map(session -> new BrowserSession(session, token, csrfToken(secret)));
        } catch (IllegalArgumentException invalidToken) {
            return Optional.empty();
        }
    }

    @Override
    public SessionActor requireSession(UUID sessionId) {
        return active("s.id = ?", uuidBytes(sessionId)).map(UserSession::actor)
                .orElseThrow(() -> new IllegalStateException("Session is inactive"));
    }

    @Override
    public boolean isAuthorized(SessionActor actor) {
        return active("s.id = ?", uuidBytes(actor.sessionId()))
                .map(UserSession::actor).filter(actor::equals).isPresent();
    }

    @Transactional
    public boolean logout(SessionActor actor) {
        Instant now = now();
        byte[] sessionId = uuidBytes(actor.sessionId());
        var active = jdbc.queryForList("""
                SELECT id FROM user_session
                WHERE id = ? AND user_id = ? AND revoked_at IS NULL AND expires_at > ?
                FOR UPDATE
                """, byte[].class, sessionId, actor.userId().toJdbc(), utc(now));
        if (active.isEmpty()) {
            return false;
        }
        // Freeze unclaimed work before the session update can wait for an in-flight owner's account lock.
        exitHandlers.orderedStream().forEach(handler -> handler.onExit(actor));
        jdbc.update("UPDATE user_session SET revoked_at = ? WHERE id = ?", utc(now), sessionId);
        return true;
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void revokeAll(PosId userId) {
        var active = jdbc.query("""
                SELECT id FROM user_session WHERE user_id = ? AND revoked_at IS NULL AND expires_at > ? ORDER BY id
                """, (row, index) -> {
            var bytes = ByteBuffer.wrap(row.getBytes(1));
            return new SessionActor(userId, new UUID(bytes.getLong(), bytes.getLong()));
        }, userId.toJdbc(), utc(now()));
        active.forEach(this::logout);
    }

    public Duration ttl() {
        return ttl;
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean lockActiveSession(SessionActor actor) {
        if (!lockEnabledAccount(actor.userId())) return false;
        return !jdbc.query("""
                SELECT id FROM user_session WHERE id=? AND user_id=? AND revoked_at IS NULL
                    AND expires_at>? FOR UPDATE
                """, (row, index) -> row.getBytes("id"), uuidBytes(actor.sessionId()),
                actor.userId().toJdbc(), utc(now())).isEmpty();
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean lockEnabledAccount(PosId userId) {
        return jdbc.query("""
                SELECT enabled FROM user_account WHERE id = ? FOR UPDATE
                """, (row, index) -> row.getBoolean("enabled"), userId.toJdbc()).stream()
                .findFirst().orElse(false);
    }

    private Optional<UserSession> active(String selector, byte[] key) {
        return jdbc.query(ACTIVE_SESSION + selector, (row, index) -> mapSession(row), utc(now()), key)
                .stream().findFirst();
    }

    private static UserSession mapSession(ResultSet row) throws SQLException {
        var idBytes = ByteBuffer.wrap(row.getBytes("id"));
        var actor = new SessionActor(PosId.fromJdbc(row.getBigDecimal("user_id")),
                new UUID(idBytes.getLong(), idBytes.getLong()));
        return new UserSession(actor, row.getString("login_name"),
                row.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static byte[] uuidBytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).array();
    }

    private static String csrfToken(byte[] secret) {
        var hash = sha256();
        hash.update(CSRF_CONTEXT);
        return URL_ENCODER.encodeToString(hash.digest(secret));
    }

    private static byte[] digest(byte[] secret) {
        return sha256().digest(secret);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public record BrowserSession(UserSession session, String cookieValue, String csrfToken) {}
}
