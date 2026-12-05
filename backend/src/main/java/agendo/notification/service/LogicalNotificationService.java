package agendo.notification.service;

import agendo.notification.entity.ReminderSchedule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

import static agendo.notification.service.ReminderScheduleService.*;

@Service
public class LogicalNotificationService {
    private final JdbcTemplate jdbc;

    public LogicalNotificationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void create(ReminderSchedule schedule, Instant now) {
        var user = schedule.userId().toJdbc();
        var target = schedule.target();
        var intent = schedule.intent();
        String key = businessKey(target, intent);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM logical_notification WHERE user_id=? AND business_key=?)
                """, Boolean.class, user, key))) {
            return;
        }
        jdbc.update("""
                INSERT INTO logical_notification
                    (user_id,business_key,source_kind,source_id,occurrence_no,cycle_no,reminder_kind,trigger_at,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, user, key, sourceKind(target), target.target().id().toJdbc(), occurrence(target), cycle(intent),
                intent.kind(), utc(intent.dueAt()), utc(now));
        jdbc.update("""
                INSERT INTO notification_delivery (notification_id,subscription_id,state,next_attempt_at)
                SELECT n.id,s.id,'PENDING',? FROM logical_notification n
                JOIN push_subscription s ON s.user_id=n.user_id AND s.revoked_at IS NULL
                WHERE n.user_id=? AND n.business_key=?
                """, utc(now), user, key);
    }
}
