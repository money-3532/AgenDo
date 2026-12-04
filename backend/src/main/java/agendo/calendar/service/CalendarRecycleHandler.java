package agendo.calendar.service;

import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.calendar.entity.CalendarEvent;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.relation.api.RelationModuleApi;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import static agendo.calendar.service.RecurrenceService.missing;
import static agendo.common.contract.PhasePorts.ResourceType.CALENDAR_EVENT;
import static agendo.common.contract.PhasePorts.ResourceType.CALENDAR_SERIES;

@Service
public class CalendarRecycleHandler implements OwnedRecycle {
    private static final PosId ONE = PosId.parse("1");
    private static final String ORDINARY = """
            SELECT id, title, revision, deleted_at FROM calendar_event
            WHERE user_id=? AND series_id IS NULL AND deleted_at IS NOT NULL
            """;
    private final JdbcTemplate jdbc;
    private final CalendarScopeService scope;
    private final RecurrenceService recurrence;
    private final CalendarService calendar;
    private final CalendarReminderCoordinator reminders;
    private final RelationModuleApi relations;

    public CalendarRecycleHandler(JdbcTemplate jdbc, CalendarScopeService scope, RecurrenceService recurrence,
                                  CalendarService calendar, CalendarReminderCoordinator reminders,
                                  RelationModuleApi relations) {
        this.jdbc = jdbc;
        this.scope = scope;
        this.recurrence = recurrence;
        this.calendar = calendar;
        this.reminders = reminders;
        this.relations = relations;
    }

    @Override
    public Page<RecycleItem> list(SessionActor actor, ListFilter filter) {
        if (filter.limit() < 1 || filter.limit() > 100) throw CalendarEvent.invalid("回收箱每页为 1 至 100 条");
        var items = new ArrayList<RecycleItem>();
        if (filter.types().isEmpty() || filter.types().contains(CALENDAR_EVENT)) {
            items.addAll(jdbc.query(ORDINARY, (row, index) -> {
                var id = PosId.fromJdbc(row.getBigDecimal("id"));
                return new RecycleItem(id.decimal(), new Ref(CALENDAR_EVENT, id),
                        PosId.fromJdbc(row.getBigDecimal("revision")), row.getString("title"),
                        row.getObject("deleted_at", LocalDateTime.class).toInstant(ZoneOffset.UTC), null, null);
            }, actor.userId().toJdbc()));
        }
        if (filter.types().isEmpty() || filter.types().contains(CALENDAR_SERIES)) {
            jdbc.query("""
                    SELECT anchor_key, deletion_ranges FROM calendar_event
                    WHERE user_id=? AND anchor_key IS NOT NULL AND deletion_ranges IS NOT NULL
                    """, row -> {
                var series = PosId.fromJdbc(row.getBigDecimal(1));
                for (var range : CalendarDeletionRange.parse(row.getString(2))) {
                    if (!range.purged()) items.add(new RecycleItem(range.id().toString(),
                            new Ref(CALENDAR_SERIES, series), ONE, range.title(), range.removedAt(),
                            range.scope().name(), PosId.parse(Long.toString(range.selected()))));
                }
            }, actor.userId().toJdbc());
        }
        items.sort(Comparator.comparing(RecycleItem::deletedAt).reversed().thenComparing(RecycleItem::id));
        int start = 0;
        if (filter.cursor() != null) {
            while (start < items.size() && !items.get(start).id().equals(filter.cursor())) start++;
            if (start == items.size()) throw CalendarEvent.invalid("回收箱分页位置无效");
            start++;
        }
        int end = Math.min(items.size(), start + filter.limit());
        return new Page<>(items.subList(start, end), end < items.size() ? items.get(end - 1).id() : null);
    }

    @Override
    @Transactional
    public Restored restore(SessionActor actor, RecycleKey key, PosId revision) {
        return restoreAtRevision(actor, key, revision, null);
    }

    @Transactional
    public Restored restoreAtRevision(SessionActor actor, RecycleKey key, PosId revision, PosId targetRevision) {
        if (key.type() == CALENDAR_EVENT) {
            var id = ordinary(actor, key, revision);
            jdbc.update("UPDATE calendar_event SET deleted_at=NULL, revision=revision+1 WHERE id=?", id.toJdbc());
            var event = calendar.read(actor, id);
            calendar.reschedule(actor, event);
            return new Restored(new Ref(CALENDAR_EVENT, id), event.revision(), List.of());
        }
        var locked = series(actor, key, revision, targetRevision);
        var before = reminders.current(actor.userId(), locked.series());
        var remaining = locked.ranges().stream().filter(item -> !item.id().equals(locked.entry().id())).toList();
        scope.storeRanges(locked.series(), remaining);
        if (locked.entry().scope() == CalendarScopeService.Scope.THIS) {
            jdbc.update("""
                    UPDATE calendar_occurrence_override SET skip_mode='VISIBLE'
                    WHERE series_id=? AND occurrence_no=? AND skip_mode='RECYCLED'
                    """, locked.series().toJdbc(), locked.entry().selected());
        }
        var next = scope.increment(locked.series(), locked.revision());
        reminders.refresh(actor, locked.series(), before);
        return new Restored(new Ref(CALENDAR_SERIES, locked.series()), next, List.of());
    }

    @Override
    @Transactional
    public PurgeOutcome purge(SessionActor actor, RecycleKey key, PosId revision) {
        if (key.type() == CALENDAR_EVENT) {
            var id = ordinary(actor, key, revision);
            relations.recordPurged(actor, new Ref(CALENDAR_EVENT, id));
            jdbc.update("DELETE FROM calendar_event WHERE id=?", id.toJdbc());
            return new PurgeOutcome(Optional.empty());
        }
        var locked = series(actor, key, revision, null);
        var entry = locked.entry();
        var id = locked.series().toJdbc();
        if (entry.scope() == CalendarScopeService.Scope.ENTIRE_SERIES) {
            relations.recordPurged(actor, new Ref(CALENDAR_SERIES, locked.series()));
            jdbc.update("DELETE FROM calendar_occurrence_override WHERE series_id=?", id);
            jdbc.update("DELETE FROM calendar_event WHERE series_id=? AND NOT is_anchor", id);
            jdbc.update("""
                    UPDATE calendar_event SET segment_state='PURGED', title=NULL, description=NULL, location=NULL,
                        first_local_date=NULL, all_day=NULL, start_local_time=NULL, end_local_time=NULL,
                        recurrence=NULL, weekday_mask=NULL, month_day=NULL, reminder=NULL, deletion_ranges=NULL,
                        revision=revision+1 WHERE anchor_key=?
                    """, id);
        } else {
            var ranges = locked.ranges().stream().map(item -> item.id().equals(entry.id())
                    ? new CalendarDeletionRange(item.id(), item.first(), item.end(), item.selected(), item.scope(),
                            null, item.removedAt(), true) : item).toList();
            scope.storeRanges(locked.series(), ranges);
            jdbc.update("""
                    UPDATE calendar_occurrence_override SET fields=NULL, historical_snapshot=NULL, skip_mode='PURGED'
                    WHERE series_id=? AND occurrence_no>=? AND occurrence_no<?
                    """, id, entry.first(), entry.end());
            scope.increment(locked.series(), locked.revision());
        }
        return new PurgeOutcome(Optional.empty());
    }

    private PosId ordinary(SessionActor actor, RecycleKey key, PosId revision) {
        var id = PosId.parse(key.itemId());
        var current = jdbc.query(ORDINARY + " AND id=? FOR UPDATE",
                (row, index) -> PosId.fromJdbc(row.getBigDecimal("revision")), actor.userId().toJdbc(), id.toJdbc())
                .stream().findFirst().orElseThrow(RecurrenceService::missing);
        check(current, revision);
        return id;
    }

    private LockedRange series(SessionActor actor, RecycleKey key, PosId revision, PosId targetRevision) {
        if (key.type() != CALENDAR_SERIES) throw missing();
        var match = jdbc.query("""
                SELECT anchor_key FROM calendar_event WHERE user_id=? AND anchor_key IS NOT NULL
                    AND JSON_CONTAINS(deletion_ranges, JSON_OBJECT('id',?))
                """, (row, index) -> PosId.fromJdbc(row.getBigDecimal(1)), actor.userId().toJdbc(), key.itemId())
                .stream().findFirst().orElseThrow(RecurrenceService::missing);
        var anchorRevision = scope.lockRevision(actor, match, targetRevision);
        var ranges = recurrence.ranges(actor, match);
        var entry = ranges.stream().filter(item -> !item.purged() && item.id().toString().equals(key.itemId()))
                .findFirst().orElseThrow(RecurrenceService::missing);
        check(ONE, revision);
        return new LockedRange(match, anchorRevision, ranges, entry);
    }

    private static void check(PosId actual, PosId expected) {
        if (!actual.equals(expected)) throw new Failure(409, "REVISION_CONFLICT", "回收记录已更新，请刷新后重试");
    }

    private record LockedRange(PosId series, PosId revision, List<CalendarDeletionRange> ranges,
                               CalendarDeletionRange entry) {}
}
