package agendo.calendar.service;

import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.calendar.entity.CalendarEvent;
import agendo.calendar.entity.CalendarOccurrenceOverride;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
public class CalendarReminderCoordinator implements ReminderEligibility, CalendarReminderCursor {
    private static final Comparator<ScheduledTarget> TRIGGER_ORDER =
            Comparator.comparing((ScheduledTarget candidate) -> candidate.intent().dueAt())
                    .thenComparing(candidate -> candidate.target().occurrenceNo().orElseThrow().toJdbc());
    private final RecurrenceService recurrence;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ObjectProvider<ReminderScheduleWriter> writers;

    public CalendarReminderCoordinator(RecurrenceService recurrence, JdbcTemplate jdbc, Clock clock,
                                       ObjectProvider<ReminderScheduleWriter> writers) {
        this.recurrence = recurrence;
        this.jdbc = jdbc;
        this.clock = clock;
        this.writers = writers;
    }

    public java.util.Optional<String> reminderTitle(PosId owner, ReminderTarget target) {
        if (target.target().type() == ResourceType.CALENDAR_SERIES) {
            if (target.occurrenceNo().isEmpty()) return Optional.empty();
            try {
                return Optional.of(recurrence.read(owner, target.target().id(), target.occurrenceNo().get()).title());
            } catch (Failure unavailable) {
                if (unavailable.status() == 404) return Optional.empty();
                throw unavailable;
            }
        }
        return jdbc.query("SELECT title FROM calendar_event WHERE user_id=? AND id=? AND deleted_at IS NULL AND series_id IS NULL",
                (row, index) -> row.getString(1), owner.toJdbc(), target.target().id().toJdbc()).stream().findFirst();
    }

    @Override
    @Transactional
    public boolean check(PosId user, ReminderTarget target, ScheduleIntent intent) {
        Event event;
        if (target.target().type() == ResourceType.CALENDAR_EVENT && target.occurrenceNo().isEmpty()) {
            event = jdbc.query("""
                    SELECT * FROM calendar_event WHERE user_id=? AND id=? AND series_id IS NULL AND deleted_at IS NULL FOR UPDATE
                    """, (row, index) -> CalendarService.fields(row).event(target.target().id(),
                    PosId.fromJdbc(row.getBigDecimal("revision"))), user.toJdbc(), target.target().id().toJdbc())
                    .stream().findFirst().orElse(null);
        } else if (target.target().type() == ResourceType.CALENDAR_SERIES && target.occurrenceNo().isPresent()) {
            var series = target.target().id();
            var locked = jdbc.query("""
                    SELECT id FROM calendar_event WHERE user_id=? AND anchor_key=? AND segment_state<>'PURGED' FOR UPDATE
                    """, (row, index) -> row.getBigDecimal(1), user.toJdbc(), series.toJdbc());
            if (locked.isEmpty()) return false;
            try {
                event = recurrence.read(user, series, target.occurrenceNo().get());
            } catch (Failure unavailable) {
                if (unavailable.status() == 404) return false;
                throw unavailable;
            }
        } else {
            return false;
        }
        if (event == null || intent.dueAt().isAfter(clock.instant())) return false;
        var due = CalendarReminderPlan.trigger(CalendarEvent.from(event));
        return due != null && CalendarReminderPlan.intent(due).equals(intent);
    }

    @Override
    public Optional<ScheduledTarget> next(PosId user, PosId series, ReminderCursor cursor) {
        return Optional.ofNullable(find(user, series, cursor.exclusiveWindowStart(), cursor.settledAt(),
                cursor.settledOccurrence()));
    }

    ScheduledTarget current(PosId user, PosId series) {
        return find(user, series, clock.instant(), null, null);
    }

    void refresh(SessionActor actor, PosId series, ScheduledTarget before) {
        var after = current(actor.userId(), series);
        if (Objects.equals(before, after)) return;
        var writer = writer();
        if (before != null && (after == null || !before.target().equals(after.target()))) {
            writer.replace(actor, before.target(), List.of());
        }
        if (after != null) writer.replace(actor, after.target(), List.of(after.intent()));
    }

    ReminderScheduleWriter writer() {
        var result = writers.getIfAvailable();
        if (result == null) throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "日程提醒暂不可用");
        return result;
    }

    private ScheduledTarget find(PosId user, PosId series, Instant now, Instant previous, PosId afterNumber) {
        var segments = recurrence.segments(user, series);
        if (segments.isEmpty()) return null;
        var masks = recurrence.ranges(user, series);
        var overrides = new HashMap<Long, CalendarOccurrenceOverride>();
        ScheduledTarget earliest = null;
        for (var override : recurrence.overrides(series, 1)) {
            overrides.put(override.number(), override);
            if (override.hidden() || CalendarDeletionRange.hidden(masks, override.number())) continue;
            for (var segment : segments) {
                if (!segment.contains(override.number())) continue;
                earliest = earlier(earliest, eligible(segment.event(override.number(), override), now, previous, afterNumber));
                break;
            }
        }
        var date = (previous != null && previous.isAfter(now) ? previous : now)
                .atOffset(CalendarEvent.BUSINESS_ZONE).toLocalDate();
        for (var segment : segments) {
            var fields = segment.fields();
            if (CalendarReminderPlan.trigger(fields) == null) continue;
            long first = segment.start() + segment.rule().count(fields.date(), date);
            long rangeEnd = Math.min(segment.end(), segment.start()
                    + segment.rule().count(fields.date(), RecurrenceService.MAX_DATE.plusDays(1)));
            if (first >= rangeEnd) continue;
            for (var span : CalendarDeletionRange.visible(first, rangeEnd, masks)) {
                for (long number = span.first(); number < span.end(); number++) {
                    if (overrides.containsKey(number)) continue;
                    var candidate = eligible(segment.event(number, (CalendarOccurrenceOverride) null),
                            now, previous, afterNumber);
                    if (candidate != null) {
                        earliest = earlier(earliest, candidate);
                        break;
                    }
                }
            }
        }
        return earliest;
    }

    private static ScheduledTarget eligible(Event event, Instant now, Instant previous, PosId afterNumber) {
        var when = CalendarReminderPlan.trigger(CalendarEvent.from(event));
        if (when == null || !when.isAfter(now)) return null;
        if (previous != null && (when.isBefore(previous)
                || when.equals(previous) && event.occurrenceNo().toJdbc().compareTo(afterNumber.toJdbc()) <= 0)) {
            return null;
        }
        return new ScheduledTarget(new ReminderTarget(new Ref(ResourceType.CALENDAR_SERIES, event.seriesId()),
                Optional.of(event.occurrenceNo())), CalendarReminderPlan.intent(when));
    }

    private static ScheduledTarget earlier(ScheduledTarget first, ScheduledTarget second) {
        return first == null || second != null && TRIGGER_ORDER.compare(first, second) > 0 ? second : first;
    }
}
