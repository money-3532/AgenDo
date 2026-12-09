package agendo.calendar.service;

import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.calendar.entity.CalendarEvent;
import agendo.calendar.entity.CalendarOccurrenceOverride;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import static agendo.calendar.entity.CalendarEvent.BUSINESS_ZONE;
import static agendo.calendar.service.CalendarDeletionRange.Span;
import static agendo.calendar.service.CalendarScopeService.sequence;
import static agendo.calendar.service.CalendarScopeService.startsAt;
import static agendo.calendar.service.CalendarScopeService.utc;
import static agendo.calendar.service.RecurrenceService.segment;

@Service
public class CalendarSeriesUndo {
    private final JdbcTemplate jdbc;
    private final RecurrenceService recurrence;
    private final CalendarScopeService scope;
    private final CalendarReminderCoordinator reminders;
    private final Clock clock;

    CalendarSeriesUndo(JdbcTemplate jdbc, RecurrenceService recurrence, CalendarScopeService scope,
                       CalendarReminderCoordinator reminders, Clock clock) {
        this.jdbc = jdbc;
        this.recurrence = recurrence;
        this.scope = scope;
        this.reminders = reminders;
        this.clock = clock;
    }

    public Snapshot beforeEdit(SessionActor actor, PosId series, PosId occurrence, String requestedScope, PosId revision) {
        scope.lockRevision(actor, series, revision);
        var editScope = CalendarScopeService.Scope.parse(requestedScope);
        boolean single = editScope == CalendarScopeService.Scope.THIS;
        long first = editScope == CalendarScopeService.Scope.ENTIRE_SERIES
                ? scope.firstFuture(recurrence.segments(actor, series), clock.instant()) : sequence(occurrence);
        long end = single ? Math.addExact(first, 1) : Long.MAX_VALUE;
        return snapshot(actor, series, first, end, single);
    }

    public Edit afterEdit(SessionActor actor, PosId series, Snapshot before) {
        return new Edit(before, snapshot(actor, series, before.first(), before.end(), before.single()));
    }

    public UndoScope preview(PosId series, Edit edit) {
        return plan(series, edit.before(), edit.after(), clock.instant());
    }

    @Transactional
    public PosId restore(SessionActor actor, PosId series, PosId expected, Edit edit, UndoScope confirmed) {
        var revision = scope.lockRevision(actor, series, expected);
        var before = edit.before();
        var now = clock.instant();
        var current = snapshot(actor, series, before.first(), before.end(), before.single());
        var safe = plan(series, before, current, now);
        if (!safe.equals(confirmed) || safe.occurrenceRanges().isEmpty()) {
            throw new Failure(409, "UNDO_CONFLICT", "日程的可撤销范围已变化，请重新预览");
        }
        var ranges = safe.occurrenceRanges().stream().map(OccurrenceRange::span).toList();
        var reminder = reminders.current(actor.userId(), series);
        if (!before.single()) restoreSegments(actor, series, before, ranges, now);
        restoreOverrides(actor, series, before, ranges);
        reminders.refresh(actor, series, reminder);
        return scope.increment(series, revision);
    }

    private Snapshot snapshot(SessionActor actor, PosId series, long first, long end, boolean single) {
        var segments = recurrence.segments(actor, series).stream()
                .filter(segment -> segment.end() > first && segment.start() < end)
                .map(segment -> new SavedSegment(segment.start(), segment.end(), CalendarScopeService.fields(segment.fields()),
                        segment.rule().json())).toList();
        var visible = CalendarDeletionRange.visible(first, end, recurrence.ranges(actor, series));
        var overrides = recurrence.overrides(series, first).stream()
                .filter(override -> !override.hidden() && contains(visible, override.number()))
                .map(override -> new SavedOverride(override.number(), override.fields(), override.historicalSnapshot()))
                .sorted(Comparator.comparingLong(SavedOverride::number)).toList();
        return new Snapshot(first, end, single, segments, overrides, visible);
    }

    private UndoScope plan(PosId series, Snapshot before, Snapshot current, Instant now) {
        var previous = segments(series, before);
        var changed = segments(series, current);
        var beforeOverrides = index(before);
        var currentOverrides = index(current);
        var special = new TreeSet<Long>(beforeOverrides.keySet());
        special.addAll(currentOverrides.keySet());

        var candidates = new ArrayList<Span>();
        for (var original : previous) {
            for (var active : changed) {
                long first = Math.max(firstFuture(original, now), firstFuture(active, now));
                long end = Math.min(original.end(), active.end());
                if (first < end) candidates.add(new Span(first, end));
            }
        }

        var excluded = new ArrayList<Span>();
        for (long number : special) {
            if (!contains(before.visible(), number) || !contains(current.visible(), number)) continue;
            var original = segment(previous, number).event(number, override(series, beforeOverrides.get(number)));
            var active = segment(changed, number).event(number, override(series, currentOverrides.get(number)));
            var point = new Span(number, number + 1);
            if (startsAt(original).isAfter(now) && startsAt(active).isAfter(now)) candidates.add(point);
            else excluded.add(point);
        }

        var eligible = new ArrayList<Span>();
        var retained = new ArrayList<Span>();
        var candidateRanges = merge(candidates);
        for (var requested : before.visible()) {
            var safe = new ArrayList<Span>();
            for (var visible : current.visible()) {
                var overlap = overlap(requested, visible);
                if (overlap == null) continue;
                for (var candidate : candidateRanges) {
                    var intersection = overlap(overlap, candidate);
                    if (intersection != null) safe.addAll(CalendarDeletionRange.subtract(intersection, excluded));
                }
            }
            eligible.addAll(safe);
            retained.addAll(CalendarDeletionRange.subtract(requested, safe));
        }
        return new UndoScope(ranges(eligible), ranges(retained));
    }

    private void restoreSegments(SessionActor actor, PosId series, Snapshot before, List<Span> selected, Instant now) {
        for (var active : recurrence.segments(actor, series)) {
            var original = new Span(active.start(), active.end());
            var preserved = CalendarDeletionRange.subtract(original, selected);
            if (preserved.equals(List.of(original))) continue;
            jdbc.update("UPDATE calendar_event SET segment_state='SUPERSEDED' WHERE id=?", active.id().toJdbc());
            for (var piece : preserved) insert(actor, series, active, piece, now);
        }
        for (var original : segments(series, before)) {
            for (var range : selected) {
                var piece = overlap(new Span(original.start(), original.end()), range);
                if (piece != null) insert(actor, series, original, piece, now);
            }
        }
    }

    private void restoreOverrides(SessionActor actor, PosId series, Snapshot before, List<Span> selected) {
        for (var range : selected) {
            jdbc.update("""
                    DELETE FROM calendar_occurrence_override WHERE series_id=? AND occurrence_no>=? AND occurrence_no<?
                      AND skip_mode='VISIBLE'
                    """, series.toJdbc(), range.first(), range.end());
        }
        var active = recurrence.segments(actor, series);
        for (var saved : before.overrides()) {
            long number = saved.number();
            if (!contains(selected, number)) continue;
            var source = segment(active, number);
            var original = source.event(number, (CalendarOccurrenceOverride) null);
            var display = source.event(number, override(series, saved));
            jdbc.update("""
                    INSERT INTO calendar_occurrence_override(series_id,occurrence_no,event_id,original_start_at,
                        effective_start_at,fields,historical_snapshot) VALUES (?,?,?,?,?,?,?)
                    """, series.toJdbc(), number, source.id().toJdbc(), utc(startsAt(original)), utc(startsAt(display)),
                    saved.fields() == null ? null : saved.fields().toString(),
                    saved.history() == null ? null : saved.history().toString());
        }
    }

    private void insert(SessionActor actor, PosId series, RecurrenceService.Segment source, Span range, Instant now) {
        var date = source.rule().at(source.fields().date(), range.first() - source.start());
        scope.insertSegment(actor, series, range.first(), range.databaseEnd(), source.fields(), source.rule(), date, now);
    }

    private static long firstFuture(RecurrenceService.Segment segment, Instant now) {
        var local = now.atOffset(BUSINESS_ZONE);
        var fields = segment.fields();
        var firstDate = fields.date();
        var cutoff = local.toLocalDate();
        var time = fields.allDay() ? LocalTime.MIDNIGHT : fields.startTime();
        if (!time.isAfter(local.toLocalTime())) cutoff = cutoff.plusDays(1);
        if (cutoff.isAfter(RecurrenceService.MAX_DATE)) return segment.end();
        long first = segment.start() + segment.rule().count(firstDate, cutoff);
        long count = segment.rule().count(firstDate, RecurrenceService.MAX_DATE.plusDays(1));
        return first - segment.start() < count ? first : segment.end();
    }

    private static List<RecurrenceService.Segment> segments(PosId series, Snapshot snapshot) {
        return snapshot.segments().stream().map(saved -> {
            var fields = CalendarEvent.parse(saved.fields(), null);
            return new RecurrenceService.Segment(null, series, null, saved.first(), saved.end(), fields,
                    RecurrenceService.Rule.parse(saved.rule(), fields.date()));
        }).toList();
    }

    private static Map<Long, SavedOverride> index(Snapshot snapshot) {
        return snapshot.overrides().stream().collect(Collectors.toMap(SavedOverride::number, Function.identity()));
    }

    private static CalendarOccurrenceOverride override(PosId series, SavedOverride saved) {
        return saved == null ? null : new CalendarOccurrenceOverride(series, saved.number(), saved.fields(), saved.history(), false);
    }

    private static boolean contains(List<Span> ranges, long number) {
        return ranges.stream().anyMatch(range -> range.first() <= number && number < range.end());
    }

    private static Span overlap(Span left, Span right) {
        long first = Math.max(left.first(), right.first());
        long end = Math.min(left.end(), right.end());
        return first < end ? new Span(first, end) : null;
    }

    private static List<Span> merge(List<Span> ranges) {
        var merged = new ArrayList<Span>();
        for (var range : ranges.stream().sorted(Comparator.comparingLong(Span::first)).toList()) {
            int last = merged.size() - 1;
            if (last >= 0 && merged.get(last).end() >= range.first()) {
                var previous = merged.get(last);
                merged.set(last, new Span(previous.first(), Math.max(previous.end(), range.end())));
            } else {
                merged.add(range);
            }
        }
        return merged;
    }

    private static List<OccurrenceRange> ranges(List<Span> spans) {
        return merge(spans).stream().map(span -> new OccurrenceRange(Long.toString(span.first()),
                span.end() == Long.MAX_VALUE ? null : Long.toString(span.end()))).toList();
    }

    record SavedSegment(long first, long end, JsonNode fields, JsonNode rule) {}
    record SavedOverride(long number, JsonNode fields, JsonNode history) {
        SavedOverride {
            if (fields != null && fields.isNull()) fields = null;
            if (history != null && history.isNull()) history = null;
        }
    }
    public record Snapshot(long first, long end, boolean single, List<SavedSegment> segments,
                           List<SavedOverride> overrides, List<Span> visible) {}
    public record Edit(Snapshot before, Snapshot after) {}
    public record UndoScope(List<OccurrenceRange> occurrenceRanges, List<OccurrenceRange> retainedOccurrenceRanges) {}
    public record OccurrenceRange(String firstOccurrenceNo, String endOccurrenceNoExclusive) {
        Span span() {
            return new Span(Long.parseLong(firstOccurrenceNo),
                    endOccurrenceNoExclusive == null ? Long.MAX_VALUE : Long.parseLong(endOccurrenceNoExclusive));
        }
    }
}
