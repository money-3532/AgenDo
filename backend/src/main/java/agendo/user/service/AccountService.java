package agendo.user.service;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import agendo.user.service.VerificationDelivery.Channel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;

@Service
public class AccountService {
    public enum Purpose { REGISTER, RESET, BIND }
    public record Contact(Channel channel, String value) {}
    public record Account(String id, String username) {}
    private record Credential(PosId id, String passwordHash, long version) {}
    private record Limit(LocalDateTime start, int count, LocalDateTime last) {}
    private record Challenge(byte[] digest, LocalDateTime expires, int failed, boolean spent,
                             PosId owner, long version) {}
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final UserSessionService sessions;
    private final VerificationDelivery delivery;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final byte[] key;
    private final boolean registration;

    public AccountService(JdbcTemplate jdbc, PasswordEncoder passwords, UserSessionService sessions,
                          VerificationDelivery delivery, PlatformTransactionManager manager, Clock clock,
                          @Value("${agendo.account.registration-enabled:true}") boolean registration,
                          @Value("${agendo.account.verification-secret:}") String secret) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.sessions = sessions;
        this.delivery = delivery;
        this.transactions = new TransactionTemplate(manager);
        this.clock = clock;
        this.registration = registration;
        this.key = secret.getBytes(StandardCharsets.UTF_8);
    }

    public boolean registrationEnabled() { return registration; }
    public boolean available(Channel channel) { return key.length >= 32 && delivery.available(channel); }

    public UUID issue(Purpose purpose, Contact contact, String source, SessionActor actor) {
        requireAvailable(purpose, contact);
        UUID id = UUID.randomUUID();
        String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        boolean send = Boolean.TRUE.equals(transactions.execute(status -> {
            LocalDateTime now = now();
            byte[] contactKey = contactKey(contact);
            countRequest(digest("source:" + source), now, false);
            countRequest(digest("contact:" + contact.channel() + ":" + contact.value()), now, true);
            Credential owner = switch (purpose) {
                case REGISTER -> null;
                case RESET -> byContact(contact);
                case BIND -> byId(actor.userId(), false);
            };
            jdbc.update("""
                    UPDATE account_verification SET spent = TRUE
                    WHERE contact_key = ? AND purpose = ? AND spent = FALSE
                      AND (? <> 'BIND' OR account_id = ?)
                    """, contactKey, purpose.name(), purpose.name(), owner == null ? null : owner.id().toJdbc());
            jdbc.update("""
                    INSERT INTO account_verification(id,purpose,contact_key,code_digest,account_id,credential_version,expires_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, id.toString(), purpose.name(), contactKey, digest("code:" + id + ":" + code),
                    owner == null ? null : owner.id().toJdbc(), owner == null ? null : owner.version(), now.plusMinutes(10));
            return purpose == Purpose.REGISTER || owner != null;
        }));
        if (send) delivery.enqueue(contact.channel(), contact.value(), purpose.name(), code);
        return id;
    }

    public Account register(Contact contact, UUID id, String code, String username, String password) {
        requireAvailable(Purpose.REGISTER, contact);
        return verify(Purpose.REGISTER, contact, id, code, challenge -> {
            String field = contact.channel().field();
            try {
                jdbc.update("INSERT INTO user_account(login_name,password_hash,created_at," + field + ") VALUES (?,?,?,?)",
                        username, passwords.encode(password), now(), contact.value());
            } catch (DuplicateKeyException conflict) {
                if (contactTaken(contact)) throw contactConflict();
                throw new Problem(409, "USERNAME_TAKEN", "用户名已被使用");
            }
            return new Account(byContact(contact).id().decimal(), username);
        });
    }

    public void reset(Contact contact, UUID id, String code, String password) {
        requireAvailable(Purpose.RESET, contact);
        verify(Purpose.RESET, contact, id, code, challenge -> {
            if (challenge.owner() == null) return null;
            Credential owner = byId(challenge.owner(), true);
            if (owner == null || owner.version() != challenge.version()) return null;
            jdbc.update("UPDATE user_account SET password_hash=?, credential_version=credential_version+1 WHERE id=?",
                    passwords.encode(password), owner.id().toJdbc());
            sessions.revokeAll(owner.id());
            return true;
        });
    }

    public void bind(SessionActor actor, Contact contact, UUID id, String code, String currentPassword) {
        requireAvailable(Purpose.BIND, contact);
        verify(Purpose.BIND, contact, id, code, challenge -> {
            if (!actor.userId().equals(challenge.owner())) return null;
            if (!sessions.lockActiveSession(actor)) throw new Problem(401, "AUTH_REQUIRED", "请重新登录");
            Credential owner = byId(actor.userId(), false);
            if (owner == null || owner.version() != challenge.version()) return null;
            if (!passwords.matches(currentPassword, owner.passwordHash())) {
                countFailure(id);
                return false;
            }
            String field = contact.channel().field();
            try {
                int updated = jdbc.update("UPDATE user_account SET " + field + "=? WHERE id=? AND " + field + " IS NULL",
                        contact.value(), actor.userId().toJdbc());
                if (updated != 1) throw new Problem(409, "CONTACT_ALREADY_BOUND", "本账号已有此类型的联系方式");
            } catch (DuplicateKeyException duplicate) {
                throw contactConflict();
            }
            return true;
        });
    }

    public record BoundContacts(boolean email, boolean phone) {}

    public BoundContacts bindings(SessionActor actor) {
        return jdbc.queryForObject("SELECT email IS NOT NULL, phone IS NOT NULL FROM user_account WHERE id=?",
                (row, index) -> new BoundContacts(row.getBoolean(1), row.getBoolean(2)), actor.userId().toJdbc());
    }

    private <T> T verify(Purpose purpose, Contact contact, UUID id, String code, Function<Challenge, T> action) {
        T result = transactions.execute(status -> {
            var challenge = jdbc.query("""
                    SELECT code_digest,expires_at,failed_attempts,spent,account_id,credential_version
                    FROM account_verification WHERE id=? AND purpose=? AND contact_key=? FOR UPDATE
                    """, (row, index) -> {
                var owner = row.getBigDecimal("account_id");
                return new Challenge(row.getBytes("code_digest"), row.getObject("expires_at", LocalDateTime.class),
                        row.getInt("failed_attempts"), row.getBoolean("spent"),
                        owner == null ? null : PosId.fromJdbc(owner), row.getLong("credential_version"));
            }, id.toString(), purpose.name(), contactKey(contact)).stream().findFirst().orElse(null);
            if (challenge == null || challenge.spent() || !challenge.expires().isAfter(now()) || challenge.failed() >= 5) {
                return null;
            }
            if (!MessageDigest.isEqual(challenge.digest(), digest("code:" + id + ":" + code))) {
                countFailure(id);
                return null;
            }
            T changed = action.apply(challenge);
            if (changed != null && !Boolean.FALSE.equals(changed)) {
                jdbc.update("UPDATE account_verification SET spent=TRUE WHERE id=?", id.toString());
            }
            return changed;
        });
        if (result == null) throw new Problem(400, "VERIFICATION_INVALID", "验证码错误、已过期或已使用");
        if (Boolean.FALSE.equals(result)) throw new Problem(400, "AUTH_INVALID", "当前密码不正确");
        return result;
    }

    private void countFailure(UUID id) {
        jdbc.update("UPDATE account_verification SET failed_attempts=failed_attempts+1 WHERE id=?", id.toString());
    }

    private void countRequest(byte[] limitKey, LocalDateTime now, boolean cooldown) {
        jdbc.update("""
                INSERT INTO account_verification_limit(limit_key,window_started_at,request_count)
                VALUES (?,?,0) ON DUPLICATE KEY UPDATE limit_key=account_verification_limit.limit_key
                """, limitKey, now);
        Limit current = jdbc.queryForObject("""
                SELECT window_started_at,request_count,last_requested_at FROM account_verification_limit
                WHERE limit_key=? FOR UPDATE
                """, (row, index) -> new Limit(row.getObject(1, LocalDateTime.class), row.getInt(2),
                row.getObject(3, LocalDateTime.class)), limitKey);
        boolean fresh = !current.start().plusMinutes(10).isAfter(now);
        if ((!fresh && current.count() >= 5)
                || (cooldown && current.last() != null && current.last().plusSeconds(60).isAfter(now))) {
            throw new Problem(429, "VERIFICATION_RATE_LIMIT", "请求过于频繁，请稍后再试");
        }
        jdbc.update("""
                UPDATE account_verification_limit SET window_started_at=?,request_count=?,last_requested_at=? WHERE limit_key=?
                """, fresh ? now : current.start(), fresh ? 1 : current.count() + 1, now, limitKey);
    }

    private boolean contactTaken(Contact contact) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM user_account WHERE " + contact.channel().field() + "=?)",
                Boolean.class, contact.value()));
    }

    private Credential byContact(Contact contact) {
        return credential("SELECT id,password_hash,credential_version FROM user_account WHERE enabled=TRUE AND "
                + contact.channel().field() + "=?", contact.value());
    }

    private Credential byId(PosId id, boolean lock) {
        return credential("SELECT id,password_hash,credential_version FROM user_account WHERE enabled=TRUE AND id=?"
                + (lock ? " FOR UPDATE" : ""), id.toJdbc());
    }

    private Credential credential(String sql, Object parameter) {
        return jdbc.query(sql, (row, index) -> new Credential(PosId.fromJdbc(row.getBigDecimal(1)),
                row.getString(2), row.getLong(3)), parameter).stream().findFirst().orElse(null);
    }

    private void requireAvailable(Purpose purpose, Contact contact) {
        if (purpose == Purpose.REGISTER && !registration) {
            throw new Problem(403, "REGISTRATION_DISABLED", "暂未开放注册");
        }
        if (!available(contact.channel())) throw new Problem(503, "DEPENDENCY_UNAVAILABLE", "此验证码渠道暂不可用");
    }

    private Problem contactConflict() {
        return new Problem(409, "CONTACT_TAKEN", "此联系方式已绑定账号");
    }

    private byte[] contactKey(Contact contact) {
        return digest("verification:" + contact.channel() + ":" + contact.value());
    }

    private byte[] digest(String data) {
        try {
            var hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key, "HmacSHA256"));
            return hmac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Cannot authenticate account verification", exception);
        }
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    public static final class Problem extends RuntimeException {
        private final int status;
        private final String code;
        public Problem(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
        public int status() { return status; }
        public String code() { return code; }
    }
}
