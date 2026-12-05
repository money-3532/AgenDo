package agendo.notification.service;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.notification.api.NotificationModuleApi;
import agendo.notification.entity.ReminderSchedule;
import agendo.notification.entity.ReminderSchedule.State;
import agendo.notification.trigger.RocketReminderTrigger;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
public class ReminderScheduleService implements ReminderScheduleWriter, NotificationModuleApi {
    public static final Duration VALIDITY = Duration.ofMinutes(5);
    private final JdbcTemplate jdbc;

    public ReminderScheduleService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void replace(SessionActor actor, ReminderTarget target, List<ScheduleIntent> future) {
        replaceForUser(actor.userId(), target, future);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void replaceForUser(PosId userId, ReminderTarget target, List<ScheduleIntent> future) {
        String source = sourceKind(target);
        var desired = new LinkedHashMap<String, ScheduleIntent>();
        for (ScheduleIntent supplied : future) {
            var intent = new ScheduleIntent(supplied.kind(), supplied.cycle(),
                    supplied.dueAt().truncatedTo(ChronoUnit.MILLIS));
            validateIntent(target, intent);
            if (desired.putIfAbsent(scheduleKey(target, intent), intent) != null) {
                throw new IllegalArgumentException("Only one reminder may occupy a schedule identity");
            }
        }

        var current = jdbc.query("""
                SELECT * FROM reminder_schedule WHERE user_id=? AND source_kind=? AND source_id=?
                ORDER BY id FOR UPDATE
                """, ReminderScheduleService::read, userId.toJdbc(), source, target.target().id().toJdbc());
        for (ReminderSchedule stored : current) {
            ScheduleIntent replacement = desired.remove(scheduleKey(stored.target(), stored.intent()));
            boolean active = stored.state() == State.PENDING || stored.state() == State.ENQUEUED;
            if (replacement == null || wasConsumed(userId, target, replacement)) {
                if (active) {
                    jdbc.update("""
                            UPDATE reminder_schedule SET state='CANCELED', schedule_version=schedule_version+1
                            WHERE id=?
                            """, stored.id().toJdbc());
                }
                continue;
            }
            boolean unchanged = stored.target().equals(target) && stored.intent().equals(replacement);
            if ((active && unchanged) || (unchanged && stored.state() == State.EXPIRED)) {
                continue;
            }
            jdbc.update("""
                    UPDATE reminder_schedule
                    SET occurrence_no=?, cycle_no=?, reminder_kind=?, trigger_at=?, state='PENDING',
                        schedule_version=schedule_version+1 WHERE id=?
                    """, occurrence(target), cycle(replacement), replacement.kind(), utc(replacement.dueAt()),
                    stored.id().toJdbc());
        }
        desired.forEach((key, intent) -> {
            if (!wasConsumed(userId, target, intent)) {
                jdbc.update("""
                        INSERT INTO reminder_schedule
                            (user_id,schedule_key,source_kind,source_id,occurrence_no,cycle_no,reminder_kind,trigger_at,state)
                        VALUES (?,?,?,?,?,?,?,?,'PENDING')
                        """, userId.toJdbc(), key, source, target.target().id().toJdbc(), occurrence(target),
                        cycle(intent), intent.kind(), utc(intent.dueAt()));
            }
        });
    }

    @Override
    public List<ReminderSchedule> schedules(PosId userId, ReminderTarget target) {
        return jdbc.query("""
                SELECT * FROM reminder_schedule WHERE user_id=? AND source_kind=? AND source_id=?
                ORDER BY trigger_at,id
                """, ReminderScheduleService::read, userId.toJdbc(), sourceKind(target), target.target().id().toJdbc());
    }

    public Optional<ReminderSchedule> findActive(RocketReminderTrigger trigger) {
        return jdbc.query("""
                SELECT * FROM reminder_schedule WHERE id=? AND schedule_version=? AND trigger_at=?
                    AND state IN ('PENDING','ENQUEUED')
                """, ReminderScheduleService::read, trigger.scheduleId().toJdbc(), trigger.version().toJdbc(),
                utc(trigger.scheduledAt())).stream().findFirst();
    }

    public List<RocketReminderTrigger> due(Instant now) {
        return jdbc.query("""
                SELECT id, schedule_version, trigger_at FROM reminder_schedule
                WHERE state IN ('PENDING','ENQUEUED') AND trigger_at<=?
                ORDER BY trigger_at,id LIMIT 100
                """, ReminderScheduleService::readTrigger, utc(now));
    }

    public List<RocketReminderTrigger> pendingForBroker(Instant now, Instant horizon) {
        return jdbc.query("""
                SELECT id, schedule_version, trigger_at FROM reminder_schedule
                WHERE state='PENDING' AND trigger_at>? AND trigger_at<=?
                ORDER BY trigger_at,id LIMIT 100
                """, ReminderScheduleService::readTrigger, utc(now), utc(horizon));
    }

    public void markEnqueued(RocketReminderTrigger trigger) {
        jdbc.update("""
                UPDATE reminder_schedule SET state='ENQUEUED' WHERE id=? AND schedule_version=?
                    AND trigger_at=? AND state='PENDING'
                """, trigger.scheduleId().toJdbc(), trigger.version().toJdbc(), utc(trigger.scheduledAt()));
    }

    private static RocketReminderTrigger readTrigger(ResultSet row, int ignored) throws SQLException {
        return new RocketReminderTrigger(PosId.fromJdbc(row.getBigDecimal("id")),
                PosId.fromJdbc(row.getBigDecimal("schedule_version")),
                row.getObject("trigger_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean finish(RocketReminderTrigger trigger, State state) {
        return jdbc.update("""
                UPDATE reminder_schedule SET state=? WHERE id=? AND schedule_version=? AND trigger_at=?
                    AND state IN ('PENDING','ENQUEUED')
                """, state.name(), trigger.scheduleId().toJdbc(), trigger.version().toJdbc(),
                utc(trigger.scheduledAt())) == 1;
    }

    public boolean wasConsumed(PosId userId, ReminderTarget target, ScheduleIntent intent) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM logical_notification WHERE user_id=? AND business_key=?)
                """, Boolean.class, userId.toJdbc(), businessKey(target, intent)));
    }

    static String businessKey(ReminderTarget target, ScheduleIntent intent) {
        String prefix = sourceKind(target) + ":" + target.target().id().decimal();
        return switch (target.target().type()) {
            case TODO -> prefix + ":" + intent.cycle() + ":" + intent.kind();
            case CALENDAR_SERIES -> prefix + ":" + target.occurrenceNo().orElseThrow().decimal();
            default -> prefix;
        };
    }

    private static String scheduleKey(ReminderTarget target, ScheduleIntent intent) {
        String prefix = sourceKind(target) + ":" + target.target().id().decimal();
        return target.target().type() == ResourceType.TODO ? prefix + ":" + intent.kind() : prefix;
    }

    private static void validateIntent(ReminderTarget target, ScheduleIntent intent) {
        String kind = Objects.requireNonNull(intent.kind());
        if (kind.isEmpty() || kind.length() > 16) {
            throw new IllegalArgumentException("Invalid reminder kind");
        }
        boolean todo = target.target().type() == ResourceType.TODO;
        if (todo != (intent.cycle() != null)) {
            throw new IllegalArgumentException("Only Todo reminders have a deadline cycle");
        }
        cycle(intent);
        if ((target.target().type() == ResourceType.CALENDAR_SERIES) != target.occurrenceNo().isPresent()) {
            throw new IllegalArgumentException("A schedule intent for a series must identify its occurrence");
        }
    }

    static String sourceKind(ReminderTarget target) {
        return switch (target.target().type()) {
            case TODO -> "TODO";
            case CALENDAR_EVENT -> "EVENT";
            case CALENDAR_SERIES -> "SERIES";
            default -> throw new IllegalArgumentException("Unsupported reminder source");
        };
    }

    static ReminderTarget source(ResultSet row) throws SQLException {
        var type = switch (row.getString("source_kind")) {
            case "TODO" -> ResourceType.TODO;
            case "EVENT" -> ResourceType.CALENDAR_EVENT;
            case "SERIES" -> ResourceType.CALENDAR_SERIES;
            default -> throw new IllegalStateException("Unknown reminder source");
        };
        return new ReminderTarget(new Ref(type, PosId.fromJdbc(row.getBigDecimal("source_id"))),
                Optional.ofNullable(row.getBigDecimal("occurrence_no")).map(PosId::fromJdbc));
    }

    static ReminderSchedule read(ResultSet row, int ignored) throws SQLException {
        return new ReminderSchedule(PosId.fromJdbc(row.getBigDecimal("id")),
                PosId.fromJdbc(row.getBigDecimal("user_id")), source(row), intent(row),
                PosId.fromJdbc(row.getBigDecimal("schedule_version")), State.valueOf(row.getString("state")));
    }

    static ScheduleIntent intent(ResultSet row) throws SQLException {
        BigDecimal cycle = row.getBigDecimal("cycle_no");
        return new ScheduleIntent(row.getString("reminder_kind"),
                cycle == null ? null : PosId.fromJdbc(cycle).decimal(), triggerAt(row));
    }

    static Instant triggerAt(ResultSet row) throws SQLException {
        return row.getObject("trigger_at", LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    static BigDecimal occurrence(ReminderTarget target) {
        return target.occurrenceNo().map(PosId::toJdbc).orElse(null);
    }

    static BigDecimal cycle(ScheduleIntent intent) {
        return intent.cycle() == null ? null : PosId.parse(intent.cycle()).toJdbc();
    }

    static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
