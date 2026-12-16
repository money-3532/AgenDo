package agendo.notification.service;

import agendo.common.contract.PosId;
import agendo.common.contract.PhasePorts.ReminderTarget;
import agendo.common.contract.PhasePorts.ScheduleIntent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static agendo.notification.service.ReminderScheduleService.utc;
import static agendo.notification.service.ReminderScheduleService.VALIDITY;

@Service
public class PushDeliveryService {
    private static final int CLAIM_RECOVERY_SECONDS = 30;
    private static final String DELIVERY_JOINS = """
            JOIN logical_notification n ON n.id=d.notification_id
            JOIN push_subscription s ON s.id=d.subscription_id AND s.user_id=n.user_id
            JOIN user_session u ON u.id=s.session_id AND u.user_id=s.user_id
            JOIN user_account a ON a.id=u.user_id
            """;
    private static final String ACTIVE = """
            a.enabled AND u.revoked_at IS NULL AND u.expires_at>?
            AND s.revoked_at IS NULL AND (s.expires_at IS NULL OR s.expires_at>?)
            AND n.trigger_at>?
            """;

    private final JdbcTemplate jdbc;
    PushDeliveryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void settleExpired(Instant now) {
        jdbc.update("""
                UPDATE notification_delivery SET state='UNKNOWN' WHERE state='CLAIMED' AND claimed_at<=?
                """, utc(now.minusSeconds(CLAIM_RECOVERY_SECONDS)));
        jdbc.update("UPDATE notification_delivery d " + DELIVERY_JOINS + """
                SET d.state='EXPIRED',d.next_attempt_at=NULL
                WHERE d.state='PENDING' AND NOT (
                """ + ACTIVE + ")", utc(now), utc(now), utc(now.minus(VALIDITY)));
    }

    public List<Pending> due(Instant now) {
        return jdbc.query("""
                SELECT d.id AS delivery_id,n.* FROM notification_delivery d
                JOIN logical_notification n ON n.id=d.notification_id
                WHERE d.state='PENDING' AND d.next_attempt_at<=?
                ORDER BY d.next_attempt_at,d.id LIMIT 100
                """, (row, index) -> new Pending(row.getBigDecimal("delivery_id"),
                        PosId.fromJdbc(row.getBigDecimal("user_id")), ReminderScheduleService.source(row),
                        ReminderScheduleService.intent(row)), utc(now));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Claimed claim(BigDecimal id, Instant now) {
        if (jdbc.update("UPDATE notification_delivery d " + DELIVERY_JOINS + """
                SET d.state='CLAIMED',d.claimed_at=?,d.next_attempt_at=NULL,d.attempt_count=d.attempt_count+1
                WHERE d.id=? AND d.state='PENDING' AND d.next_attempt_at<=? AND
                """ + ACTIVE, utc(now), id, utc(now), utc(now), utc(now), utc(now.minus(VALIDITY))) != 1) return null;

        var claimed = jdbc.query("""
                SELECT n.id,n.trigger_at,d.attempt_count,s.endpoint,s.client_key,s.auth_secret
                FROM notification_delivery d
                """ + DELIVERY_JOINS + "WHERE d.id=? AND d.state='CLAIMED' AND " + ACTIVE,
                (row, index) -> new Claimed(PosId.fromJdbc(row.getBigDecimal("id")),
                        ReminderScheduleService.triggerAt(row).plus(VALIDITY),
                        row.getInt("attempt_count"), row.getString("endpoint"), row.getBytes("client_key"),
                        row.getBytes("auth_secret")), id, utc(now), utc(now), utc(now.minus(VALIDITY)));
        return claimed.get(0);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void discard(BigDecimal id, Instant now) {
        jdbc.update("""
                UPDATE notification_delivery SET state='EXPIRED',next_attempt_at=NULL
                WHERE id=? AND state='PENDING' AND next_attempt_at<=?
                """, id, utc(now));
    }

    public void complete(BigDecimal id, Claimed delivery, PushGateway.Result outcome, Instant completed) {
        switch (outcome) {
            case ACCEPTED -> finish(id, "ACCEPTED", null, completed);
            case UNKNOWN -> finish(id, "UNKNOWN", null, null);
            case TERMINAL_FAILURE -> finish(id, "FAILED", null, null);
            case RETRYABLE_FAILURE -> {
                var retry = completed.plusSeconds(delivery.attempt() == 1 ? 15 : 60);
                if (delivery.attempt() < 3 && retry.isBefore(delivery.expiresAt())) {
                    finish(id, "PENDING", retry, null);
                } else {
                    finish(id, "FAILED", null, null);
                }
            }
        }
    }

    private void finish(BigDecimal id, String state, Instant next, Instant accepted) {
        jdbc.update("""
                UPDATE notification_delivery SET state=?,next_attempt_at=?,accepted_at=?
                WHERE id=? AND state='CLAIMED'
                """, state, next == null ? null : utc(next), accepted == null ? null : utc(accepted), id);
    }

    public record Pending(BigDecimal id, PosId user, ReminderTarget target, ScheduleIntent intent) {}

    public record Claimed(PosId notificationId, Instant expiresAt, int attempt,
                          String endpoint, byte[] key, byte[] auth) {}
}
