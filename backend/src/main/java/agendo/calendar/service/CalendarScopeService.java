package agendo.calendar.service;

import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.calendar.api.CalendarModuleApi.Deleted;
import agendo.calendar.entity.CalendarEvent;
import agendo.common.contract.PhasePorts.Event;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PosId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;

import static agendo.calendar.entity.CalendarEvent.BUSINESS_ZONE;
import static agendo.calendar.service.RecurrenceService.missing;
import static agendo.calendar.service.RecurrenceService.segment;

@Service
public class CalendarScopeService {
    private static final PosId ONE = PosId.parse("1");
    private final JdbcTemplate jdbc;
    private final RecurrenceService recurrence;
    private final Clock clock;
    private final CalendarReminderCoordinator reminders;

    public CalendarScopeService(JdbcTemplate jdbc, RecurrenceService recurrence, Clock clock,
                                CalendarReminderCoordinator reminders) {
        this.jdbc = jdbc;
        this.recurrence = recurrence;
        this.clock = clock;
        this.reminders = reminders;
    }

    @Transactional
    public ScopeResult edit(SessionActor actor, PosId series, PosId occurrence, JsonNode input) {
        CalendarEvent.validateFields(input, Set.of("revision", "scope", "changes"));
        var scope = Scope.parse(input.path("scope").asString(""));
        var raw = input.path("changes");
        if (!raw.isObject() || raw.isEmpty() || raw.has("revision")) throw CalendarEvent.invalid("请填写要修改的内容");
        var patch = (ObjectNode) raw.deepCopy();
        var ruleInput = patch.remove("recurrence");
        if (scope == Scope.THIS && ruleInput != null) throw CalendarEvent.invalid("仅本次不能修改重复方式");
        var revision = lockRevision(actor, series, CalendarService.revision(input.path("revision")));
        var segments = recurrence.segments(actor, series);
        long selected = sequence(occurrence);
        var selectedSegment = segment(segments, selected);
        var current = recurrence.read(actor, series, occurrence);
        var before = reminders.current(actor.userId(), series);
        var now = clock.instant();
        boolean changed;
        if (scope == Scope.THIS) {
            var existing = recurrence.override(series, selected);
            var original = selectedSegment.event(selected, (agendo.calendar.entity.CalendarOccurrenceOverride) null);
            if (existing == null && !patch.has("reminder")) patch.putObject("reminder").put("type", "NONE");
            var edited = CalendarEvent.parse(patch, CalendarEvent.from(current));
            CalendarReminderPlan.trigger(edited);
            changed = existing == null || !edited.equals(CalendarEvent.from(current));
            if (changed) putOverride(selectedSegment.id(), series, selected, startsAt(original), edited);
        } else {
            long first = scope == Scope.ENTIRE_SERIES ? firstFuture(segments, now) : selected;
            var source = segment(segments, first);
            var original = source.event(first, (agendo.calendar.entity.CalendarOccurrenceOverride) null);
            var after = CalendarEvent.parse(patch, CalendarEvent.from(original));
            CalendarReminderPlan.trigger(after);
            var rule = ruleInput == null ? source.rule() : RecurrenceService.Rule.parse(ruleInput,
                    now.atOffset(BUSINESS_ZONE).toLocalDate());
            LocalDate earliest = after.date();
            if (scope == Scope.ENTIRE_SERIES) {
                var localNow = now.atOffset(BUSINESS_ZONE);
                LocalTime start = after.allDay() ? LocalTime.MIDNIGHT : after.startTime();
                LocalDate cutoff = localNow.toLocalDate();
                if (!start.isAfter(localNow.toLocalTime())) cutoff = cutoff.plusDays(1);
                if (earliest.isBefore(cutoff)) earliest = cutoff;
            }
            LocalDate replacementDate = rule.first(earliest);
            updateSuffix(actor, series, first, segments, after, rule, replacementDate, scope, now);
            changed = true;
        }
        if (changed) reminders.refresh(actor, series, before);
        return new ScopeResult(series, occurrence, scope, changed ? increment(series, revision) : revision, changed);
    }

    @Transactional
    public Deleted delete(SessionActor actor, PosId series, PosId occurrence, PosId expected, String scopeValue) {
        var scope = Scope.parse(scopeValue);
        var revision = lockRevision(actor, series, expected);
        var current = recurrence.read(actor, series, occurrence);
        var before = reminders.current(actor.userId(), series);
        long selected = sequence(occurrence);
        var ranges = new ArrayList<>(recurrence.ranges(actor, series));
        var entry = new CalendarDeletionRange(UUID.randomUUID(), scope == Scope.ENTIRE_SERIES ? 1 : selected,
                scope == Scope.THIS ? selected + 1 : Long.MAX_VALUE, selected, scope, current.title(), clock.instant(), false);
        ranges.add(entry);
        storeRanges(series, ranges);
        if (scope == Scope.THIS) {
            var source = segment(recurrence.segments(actor, series), selected);
            var original = source.event(selected, (agendo.calendar.entity.CalendarOccurrenceOverride) null);
            jdbc.update("""
                    INSERT INTO calendar_occurrence_override (series_id, occurrence_no, event_id, original_start_at,
                        effective_start_at, skip_mode) VALUES (?,?,?,?,?,'RECYCLED')
                    ON DUPLICATE KEY UPDATE skip_mode='RECYCLED'
                    """, series.toJdbc(), selected, source.id().toJdbc(), utc(startsAt(original)), utc(startsAt(current)));
        }
        reminders.refresh(actor, series, before);
        return new Deleted(new Ref(ResourceType.CALENDAR_SERIES, series), increment(series, revision),
                entry.id().toString(), ONE);
    }

    void storeRanges(PosId series, List<CalendarDeletionRange> ranges) {
        jdbc.update("UPDATE calendar_event SET deletion_ranges=? WHERE anchor_key=?",
                ranges.isEmpty() ? null : CalendarDeletionRange.serialize(ranges), series.toJdbc());
    }

    PosId lockRevision(SessionActor actor, PosId series, PosId expected) {
        var revisions = jdbc.query("""
                SELECT revision FROM calendar_event WHERE anchor_key=? AND user_id=?
                    AND segment_state <> 'PURGED' FOR UPDATE
                """, (row, index) -> PosId.fromJdbc(row.getBigDecimal(1)), series.toJdbc(), actor.userId().toJdbc());
        var revision = revisions.stream().findFirst().orElseThrow(RecurrenceService::missing);
        if (expected != null && !expected.equals(revision)) {
            throw new Failure(409, "REVISION_CONFLICT", "日程已更新，请刷新后重试");
        }
        return revision;
    }

    PosId increment(PosId series, PosId revision) {
        jdbc.update("UPDATE calendar_event SET revision=revision+1 WHERE anchor_key=?", series.toJdbc());
        return PosId.fromJdbc(revision.toJdbc().add(BigDecimal.ONE));
    }

    private long firstFuture(List<RecurrenceService.Segment> segments, Instant now) {
        var local = now.atOffset(BUSINESS_ZONE);
        for (var segment : segments) {
            var fields = segment.fields();
            var date = local.toLocalDate();
            LocalTime start = fields.allDay() ? LocalTime.MIDNIGHT : fields.startTime();
            if (!start.isAfter(local.toLocalTime())) date = date.plusDays(1);
            if (fields.date().isAfter(date)) date = fields.date();
            long first = segment.start() + segment.rule().count(fields.date(), date);
            if (first < segment.end()) return first;
        }
        throw missing();
    }

    private void updateSuffix(SessionActor actor, PosId series, long first, List<RecurrenceService.Segment> segments,
                              CalendarEvent after, RecurrenceService.Rule rule, LocalDate replacementDate,
                              Scope scope, Instant now) {
        var ranges = recurrence.ranges(actor, series);
        for (var override : recurrence.overrides(series, first)) {
            if (override.hidden() || CalendarDeletionRange.hidden(ranges, override.number())) continue;
            var previous = segment(segments, override.number()).event(override.number(), override);
            if (scope == Scope.ENTIRE_SERIES && !startsAt(previous).isAfter(now)) {
                var snapshot = fields(CalendarEvent.from(previous));
                snapshot.set("recurrence", previous.recurrence());
                jdbc.update("""
                        UPDATE calendar_occurrence_override SET historical_snapshot=?
                        WHERE series_id=? AND occurrence_no=?
                        """, snapshot.toString(), series.toJdbc(), override.number());
            } else {
                jdbc.update("""
                        DELETE FROM calendar_occurrence_override WHERE series_id=? AND occurrence_no=?
                        """, series.toJdbc(), override.number());
            }
        }
        var editable = CalendarDeletionRange.visible(first, Long.MAX_VALUE, ranges);
        for (var old : segments) {
            var original = new CalendarDeletionRange.Span(old.start(), old.end());
            var preserved = CalendarDeletionRange.subtract(original, editable);
            if (preserved.equals(List.of(original))) continue;
            jdbc.update("UPDATE calendar_event SET segment_state='SUPERSEDED' WHERE id=?", old.id().toJdbc());
            for (var span : preserved) {
                var date = old.rule().at(old.fields().date(), span.first() - old.start());
                insertSegment(actor, series, span.first(), span.databaseEnd(), old.fields(), old.rule(), date, now);
            }
        }
        for (var span : editable) {
            var date = rule.at(replacementDate, span.first() - first);
            insertSegment(actor, series, span.first(), span.databaseEnd(), after, rule, date, now);
        }
    }

    void insertSegment(SessionActor actor, PosId series, long first, Long end, CalendarEvent fields,
                       RecurrenceService.Rule rule, LocalDate date, Instant now) {
        jdbc.update("""
                INSERT INTO calendar_event (user_id, series_id, start_no, end_no_exclusive, title, first_local_date,
                    all_day, start_local_time, end_local_time, description, location, reminder, recurrence,
                    weekday_mask, month_day, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, actor.userId().toJdbc(), series.toJdbc(), first, end, fields.title(), date, fields.allDay(),
                fields.startTime(), fields.endTime(), fields.description(), fields.location(), fields.reminder().toString(),
                rule.type().name(), rule.weekdays(), rule.monthDay(), utc(now));
    }

    private void putOverride(PosId source, PosId series, long number, Instant original, CalendarEvent edited) {
        var effective = edited.date().atTime(edited.allDay() ? LocalTime.MIDNIGHT : edited.startTime())
                .toInstant(BUSINESS_ZONE);
        jdbc.update("""
                INSERT INTO calendar_occurrence_override (series_id, occurrence_no, event_id, original_start_at,
                    effective_start_at, fields) VALUES (?,?,?,?,?,?) AS incoming
                ON DUPLICATE KEY UPDATE effective_start_at=incoming.effective_start_at,
                    fields=incoming.fields, historical_snapshot=NULL
                """, series.toJdbc(), number, source.toJdbc(), utc(original), utc(effective), fields(edited).toString());
    }

    static long sequence(PosId occurrence) {
        try {
            return occurrence.toJdbc().longValueExact();
        } catch (ArithmeticException tooLarge) {
            throw missing();
        }
    }

    static Instant startsAt(Event event) {
        return event.date().atTime(event.allDay() ? LocalTime.MIDNIGHT : event.startTime()).toInstant(BUSINESS_ZONE);
    }

    static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static ObjectNode fields(CalendarEvent fields) {
        var json = JsonNodeFactory.instance.objectNode().put("title", fields.title())
                .put("date", fields.date().toString()).put("allDay", fields.allDay())
                .put("startTime", fields.startTime() == null ? null : fields.startTime().toString())
                .put("endTime", fields.endTime() == null ? null : fields.endTime().toString())
                .put("description", fields.description()).put("location", fields.location());
        json.set("reminder", fields.reminder());
        return json;
    }

    enum Scope {
        THIS, THIS_AND_FOLLOWING, ENTIRE_SERIES;

        static Scope parse(String value) {
            try {
                return Scope.valueOf(value);
            } catch (IllegalArgumentException invalid) {
                throw CalendarEvent.invalid("日程操作范围无效");
            }
        }
    }

    public record ScopeResult(PosId seriesId, PosId occurrenceNo, Scope scope, PosId revision, boolean changed) {}
}
