package agendo.notification;

import agendo.common.contract.PhasePorts.Page;
import agendo.common.contract.PosId;
import agendo.notification.entity.LogicalNotification;
import agendo.notification.service.NotificationInbox;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NotificationInboxTest {
    private static final PosId OWNER = PosId.parse("1");
    private static final PosId OTHER = PosId.parse("2");

    @Test
    void pagesOnlyTheOwnersNotificationsInDescendingTimeAndIdOrder() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start()) {
            var jdbc = PhaseTestContext.jdbc(app);
            insert(jdbc, 11, OWNER, "TODO", 701, null, "2026-11-29T09:01:00.200");
            insert(jdbc, 12, OWNER, "SERIES", 702, 3, "2026-11-29T09:01:00.200");
            insert(jdbc, 13, OWNER, "EVENT", 703, null, "2026-11-29T09:00:00.000");
            insert(jdbc, 14, OTHER, "TODO", 704, null, "2026-11-29T09:02:00.000");
            var inbox = app.getBean(NotificationInbox.class);

            var first = inbox.list(OWNER, false, false, 1, null);
            assertEquals(List.of(PosId.parse("12")), ids(first));
            var series = first.items().get(0);
            assertEquals("CALENDAR_SERIES", series.target().type().name());
            assertEquals(PosId.parse("702"), series.target().id());
            assertEquals(PosId.parse("3"), series.occurrenceNo());
            assertEquals(Instant.parse("2026-11-29T09:00:00Z"), series.scheduledAt());
            assertEquals(Instant.parse("2026-11-29T09:01:00.200Z"), series.createdAt());
            assertFalse(series.read());
            assertFalse(series.dismissed());
            assertNotNull(first.nextCursor());

            insert(jdbc, 15, OWNER, "TODO", 705, null, "2026-11-29T10:01:00.000");
            var second = inbox.list(OWNER, false, false, 1, first.nextCursor());
            assertEquals(List.of(PosId.parse("11")), ids(second));
            var third = inbox.list(OWNER, false, false, 1, second.nextCursor());
            assertEquals(List.of(PosId.parse("13")), ids(third));
            assertNull(third.nextCursor());

            assertThrows(IllegalArgumentException.class,
                    () -> inbox.list(OTHER, false, false, 1, first.nextCursor()));
            assertThrows(IllegalArgumentException.class,
                    () -> inbox.list(OWNER, true, false, 1, first.nextCursor()));
            assertThrows(IllegalArgumentException.class,
                    () -> inbox.list(OWNER, false, true, 1, first.nextCursor()));
            assertThrows(IllegalArgumentException.class, () -> inbox.list(OWNER, false, false, 1, "bad cursor"));
            assertThrows(IllegalArgumentException.class, () -> inbox.list(OWNER, false, false, 0, null));
            assertThrows(IllegalArgumentException.class, () -> inbox.list(OWNER, false, false, 101, null));
        }
    }

    private static List<PosId> ids(Page<LogicalNotification> page) {
        return page.items().stream().map(LogicalNotification::id).toList();
    }

    private static void insert(JdbcTemplate jdbc, int id, PosId owner, String kind, int source,
                               Integer occurrence, String createdAt) {
        jdbc.update("""
                INSERT INTO logical_notification
                    (id,user_id,business_key,source_kind,source_id,occurrence_no,reminder_kind,trigger_at,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, id, owner.toJdbc(), "inbox-test-" + id, kind, source, occurrence, "REMINDER",
                LocalDateTime.parse("2026-11-29T09:00:00"), LocalDateTime.parse(createdAt));
    }
}
