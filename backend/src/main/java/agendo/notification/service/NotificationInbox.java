package agendo.notification.service;

import agendo.common.contract.PhasePorts.Page;
import agendo.common.contract.PhasePorts.TypedProvider;
import agendo.common.contract.PhasePorts.ReminderTitle;
import java.util.List;
import java.util.Map;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PosId;
import agendo.notification.entity.LogicalNotification;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;

@Service
public class NotificationInbox {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    private final Map<ResourceType, ReminderTitle> titles;

    public NotificationInbox(JdbcTemplate jdbc, Clock clock, List<TypedProvider<ReminderTitle>> readers) {
        this.titles = TypedProvider.index(readers);
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Page<LogicalNotification> list(PosId owner, boolean unread, boolean dismissed, int limit, String cursor) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid limit");
        String scope = owner.decimal() + ":" + unread + ":" + dismissed + ":";
        var before = Instant.parse("9999-01-01T00:00:00Z");
        var id = PosId.parse("18446744073709551615");
        if (cursor != null) {
            if (cursor.length() > 2048) throw new IllegalArgumentException("Invalid cursor");
            String value = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
            if (!value.startsWith(scope)) throw new IllegalArgumentException("Invalid cursor scope");
            String[] boundary = value.substring(scope.length()).split(",", -1);
            if (boundary.length != 2) throw new IllegalArgumentException("Invalid cursor");
            try {
                before = Instant.ofEpochMilli(Long.parseLong(boundary[0]));
                id = PosId.parse(boundary[1]);
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Invalid cursor", invalid);
            }
            var item = find(owner, id);
            if (item.isEmpty() || !item.get().createdAt().equals(before)) {
                throw new IllegalArgumentException("Invalid cursor boundary");
            }
        }
        var time = ReminderScheduleService.utc(before);
        var rows = jdbc.query("""
                SELECT * FROM logical_notification WHERE user_id=?
                  AND (?=FALSE OR read_at IS NULL) AND (?=TRUE OR dismissed_at IS NULL)
                  AND (created_at<? OR (created_at=? AND id<?))
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, this::map, owner.toJdbc(), unread, dismissed, time, time, id.toJdbc(), limit + 1);
        var items = rows.subList(0, Math.min(rows.size(), limit));
        if (rows.size() <= limit) return new Page<>(items, null);
        var last = items.get(items.size() - 1);
        var value = scope + last.createdAt().toEpochMilli() + "," + last.id().decimal();
        return new Page<>(items, Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.US_ASCII)));
    }

    @Transactional
    public Optional<LogicalNotification> update(PosId owner, PosId id, Boolean read, Boolean dismissed) {
        if (read == null && dismissed == null) throw new IllegalArgumentException("No notification fields");
        var now = ReminderScheduleService.utc(clock.instant());
        jdbc.update("""
                UPDATE logical_notification
                SET read_at=CASE WHEN ? IS NULL THEN read_at WHEN ? THEN COALESCE(read_at,?) ELSE NULL END,
                    dismissed_at=CASE WHEN ? IS NULL THEN dismissed_at WHEN ? THEN COALESCE(dismissed_at,?) ELSE NULL END
                WHERE user_id=? AND id=?
                """, read, read, now, dismissed, dismissed, now, owner.toJdbc(), id.toJdbc());
        return find(owner, id);
    }

    private Optional<LogicalNotification> find(PosId owner, PosId id) {
        return jdbc.query("SELECT * FROM logical_notification WHERE user_id=? AND id=?",
                this::map, owner.toJdbc(), id.toJdbc()).stream().findFirst();
    }

    private LogicalNotification map(ResultSet row, int index) throws SQLException {
        var target = ReminderScheduleService.source(row);
        var reader = titles.get(target.target().type());
        var prefix = target.target().type() == ResourceType.TODO ? "待办提醒" : "日程提醒";
        var summary = reader == null ? prefix : reader.read(PosId.fromJdbc(row.getBigDecimal("user_id")), target)
                .map(title -> prefix + " · " + title).orElse(prefix);
        return new LogicalNotification(PosId.fromJdbc(row.getBigDecimal("id")), target.target(),
                target.occurrenceNo().orElse(null), timestamp(row, "trigger_at"), timestamp(row, "created_at"),
                row.getObject("read_at") != null, row.getObject("dismissed_at") != null,
                summary);
    }

    private static Instant timestamp(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }
}
