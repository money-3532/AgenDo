package agendo.calendar.service;

import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.calendar.entity.CalendarEvent;
import agendo.calendar.entity.CalendarOccurrenceOverride;
import agendo.common.contract.PhasePorts.Event;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Set;
import java.util.function.Predicate;

@Service
public class RecurrenceService {
    static final LocalDate MAX_DATE = LocalDate.of(9999, 12, 31);
    private static final String SEGMENTS = """
            SELECT segment.*, anchor.revision AS series_revision
            FROM calendar_event segment JOIN calendar_event anchor ON anchor.anchor_key=segment.series_id
            WHERE segment.user_id=? AND anchor.user_id=segment.user_id AND segment.segment_state='ACTIVE'
                AND segment.deleted_at IS NULL
            """;
    private final JdbcTemplate jdbc;
    private static final tools.jackson.databind.json.JsonMapper JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();

    public RecurrenceService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Event activate(SessionActor actor, PosId id, CalendarEvent event, Rule rule) {
        var first = rule.first(event.date());
        jdbc.update("""
                UPDATE calendar_event SET series_id=id, is_anchor=TRUE, start_no=1, first_local_date=?,
                    recurrence=?, weekday_mask=?, month_day=? WHERE id=? AND user_id=?
                """, first, rule.type().name(), rule.weekdays(), rule.monthDay(), id.toJdbc(), actor.userId().toJdbc());
        return read(actor, id, PosId.parse("1"));
    }

    List<Event> range(SessionActor actor, LocalDate from, LocalDate to) {
        return range(actor, from, to, Integer.MAX_VALUE, fields -> true, event -> true);
    }

    List<Event> range(SessionActor actor, LocalDate from, LocalDate to, int segmentLimit,
                      Predicate<CalendarEvent> matchingFields, Predicate<Event> accepted) {
        var segments = jdbc.query(SEGMENTS, this::segment, actor.userId().toJdbc());
        var hidden = ranges(actor);
        var byKey = new HashMap<OccurrenceKey, CalendarOccurrenceOverride>();
        var overrides = jdbc.query("""
                SELECT o.* FROM calendar_event a JOIN calendar_occurrence_override o ON o.series_id=a.anchor_key
                WHERE a.user_id=?
                """, this::override, actor.userId().toJdbc());
        for (var override : overrides) {
            byKey.put(new OccurrenceKey(override.series(), override.number()), override);
        }
        var events = new ArrayList<Event>();
        for (var segment : segments) {
            if (!segment.fields().date().isBefore(to) || !matchingFields.test(segment.fields())) continue;
            var start = from.isAfter(segment.fields().date()) ? from : segment.fields().date();
            if (!start.isBefore(to)) continue;
            long first = segment.start() + segment.rule().count(segment.fields().date(), start);
            long end = Math.min(segment.end(), segment.start() + segment.rule().count(segment.fields().date(), to));
            int count = 0;
            for (var span : CalendarDeletionRange.visible(first, end, hidden.getOrDefault(segment.series(), List.of()))) {
                var day = span.first() == first ? start : segment.rule().at(segment.fields().date(), span.first() - segment.start());
                long number = span.first();
                while (number < span.end() && count < segmentLimit) {
                    if (segment.rule().matches(day)) {
                        if (!byKey.containsKey(new OccurrenceKey(segment.series(), number))) {
                            var event = segment.event(number, day);
                            if (accepted.test(event)) {
                                events.add(event);
                                count++;
                            }
                        }
                        number++;
                    }
                    day = day.plusDays(1);
                }
                if (count == segmentLimit) break;
            }
        }
        for (var override : overrides) {
            if (override.hidden() || CalendarDeletionRange.hidden(
                    hidden.getOrDefault(override.series(), List.of()), override.number())) continue;
            for (var segment : segments) {
                if (!segment.series().equals(override.series()) || !segment.contains(override.number())) continue;
                var event = segment.event(override.number(), override);
                if (!event.date().isBefore(from) && event.date().isBefore(to) && accepted.test(event)) events.add(event);
                break;
            }
        }
        return events;
    }

    Event read(SessionActor actor, PosId series, PosId occurrence) {
        return read(actor.userId(), series, occurrence);
    }

    Event read(PosId user, PosId series, PosId occurrence) {
        long number;
        try {
            number = occurrence.toJdbc().longValueExact();
        } catch (ArithmeticException invalid) {
            throw missing();
        }
        if (CalendarDeletionRange.hidden(ranges(user, series), number)) throw missing();
        var segment = segment(segments(user, series), number);
        var override = override(series, number);
        if (override != null && override.hidden()) throw missing();
        return segment.event(number, override);
    }

    List<CalendarDeletionRange> ranges(SessionActor actor, PosId series) {
        return ranges(actor.userId(), series);
    }

    List<CalendarDeletionRange> ranges(PosId user, PosId series) {
        return jdbc.query("SELECT deletion_ranges FROM calendar_event WHERE user_id=? AND anchor_key=?",
                (row, index) -> CalendarDeletionRange.parse(row.getString(1)), user.toJdbc(), series.toJdbc())
                .stream().findFirst().orElseGet(List::of);
    }

    private java.util.Map<PosId, List<CalendarDeletionRange>> ranges(SessionActor actor) {
        return jdbc.query("""
                SELECT anchor_key, deletion_ranges FROM calendar_event
                WHERE user_id=? AND anchor_key IS NOT NULL AND deletion_ranges IS NOT NULL
                """, result -> {
            var ranges = new HashMap<PosId, List<CalendarDeletionRange>>();
            while (result.next()) ranges.put(PosId.fromJdbc(result.getBigDecimal(1)),
                    CalendarDeletionRange.parse(result.getString(2)));
            return ranges;
        }, actor.userId().toJdbc());
    }

    List<Segment> segments(SessionActor actor, PosId series) {
        return segments(actor.userId(), series);
    }

    List<Segment> segments(PosId user, PosId series) {
        return jdbc.query(SEGMENTS + " AND segment.series_id=? ORDER BY segment.start_no", this::segment,
                user.toJdbc(), series.toJdbc());
    }

    static Segment segment(List<Segment> segments, long number) {
        return segments.stream().filter(candidate -> candidate.contains(number))
                .findFirst().orElseThrow(RecurrenceService::missing);
    }

    CalendarOccurrenceOverride override(PosId series, long number) {
        return jdbc.query("""
                SELECT * FROM calendar_occurrence_override WHERE series_id=? AND occurrence_no=?
                """, this::override, series.toJdbc(), number).stream().findFirst().orElse(null);
    }

    List<CalendarOccurrenceOverride> overrides(PosId series, long first) {
        return jdbc.query("""
                SELECT * FROM calendar_occurrence_override WHERE series_id=? AND occurrence_no>=?
                """, this::override, series.toJdbc(), first);
    }

    private CalendarOccurrenceOverride override(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        var fields = row.getString("fields");
        var snapshot = row.getString("historical_snapshot");
        return new CalendarOccurrenceOverride(PosId.fromJdbc(row.getBigDecimal("series_id")),
                row.getLong("occurrence_no"), fields == null ? null : JSON.readTree(fields),
                snapshot == null ? null : JSON.readTree(snapshot), !"VISIBLE".equals(row.getString("skip_mode")));
    }

    private record OccurrenceKey(PosId series, long number) {}
    private Segment segment(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        var fields = CalendarService.fields(row);
        var end = row.getBigDecimal("end_no_exclusive");
        return new Segment(PosId.fromJdbc(row.getBigDecimal("id")), PosId.fromJdbc(row.getBigDecimal("series_id")),
                PosId.fromJdbc(row.getBigDecimal("series_revision")), row.getLong("start_no"),
                end == null ? Long.MAX_VALUE : end.longValueExact(), fields,
                new Rule(Type.valueOf(row.getString("recurrence")),
                        row.getObject("weekday_mask", Integer.class), row.getObject("month_day", Integer.class)));
    }

    static Failure missing() {
        return new Failure(404, "RESOURCE_NOT_FOUND", "找不到该日程实例");
    }

    record Segment(PosId id, PosId series, PosId revision, long start, long end, CalendarEvent fields, Rule rule) {
        boolean contains(long number) {
            return number >= start && number < end;
        }

        Event event(long number, CalendarOccurrenceOverride override) {
            var date = rule.at(fields.date(), number - start);
            var scheduled = event(number, date);
            if (override == null) return scheduled;
            var display = override.apply(CalendarEvent.from(scheduled));
            var history = override.historicalSnapshot();
            return new Event(null, series, scheduled.occurrenceNo(), revision, display.title(), display.date(),
                    display.allDay(), display.startTime(), display.endTime(), display.description(), display.location(),
                    history != null && history.has("recurrence") ? history.path("recurrence") : rule.json(),
                    display.reminder());
        }

        Event event(long number, LocalDate date) {
            return new Event(null, series, PosId.parse(Long.toString(number)), revision, fields.title(), date,
                    fields.allDay(), fields.startTime(), fields.endTime(), fields.description(), fields.location(),
                    rule.json(), fields.reminder());
        }
    }

    enum Type { DAILY, WEEKLY, MONTHLY }

    record Rule(Type type, Integer weekdays, Integer monthDay) {
        static Rule parse(JsonNode input, LocalDate date) {
            var type = input.path("type").asString("");
            return switch (type) {
                case "DAILY" -> {
                    CalendarEvent.validateFields(input, Set.of("type"));
                    yield new Rule(Type.DAILY, null, null);
                }
                case "WEEKLY" -> {
                    CalendarEvent.validateFields(input, Set.of("type", "weekdays"));
                    var selected = input.path("weekdays");
                    if (selected.isMissingNode()) {
                        yield new Rule(Type.WEEKLY, 1 << (date.getDayOfWeek().getValue() - 1), null);
                    }
                    if (!selected.isArray() || selected.isEmpty()) throw invalid();
                    int mask = 0;
                    for (var day : selected) {
                        int bit = 1 << (integer(day, 7) - 1);
                        if ((mask & bit) != 0) throw invalid();
                        mask |= bit;
                    }
                    yield new Rule(Type.WEEKLY, mask, null);
                }
                case "MONTHLY" -> {
                    CalendarEvent.validateFields(input, Set.of("type", "dayOfMonth"));
                    var selected = input.path("dayOfMonth");
                    if (selected.isMissingNode()) throw invalid();
                    yield new Rule(Type.MONTHLY, null, integer(selected, 31));
                }
                default -> throw invalid();
            };
        }

        private static int integer(JsonNode input, int maximum) {
            if (!input.isIntegralNumber() || input.decimalValue().compareTo(BigDecimal.ONE) < 0
                    || input.decimalValue().compareTo(BigDecimal.valueOf(maximum)) > 0) throw invalid();
            return input.asInt();
        }

        private static Failure invalid() {
            return CalendarEvent.invalid("重复方式或日期不符合要求。请选择每天、每周或每月。每周需选择不重复的星期，每月需指定几号。");
        }

        boolean matches(LocalDate day) {
            return switch (type) {
                case DAILY -> true;
                case WEEKLY -> (weekdays & (1 << (day.getDayOfWeek().getValue() - 1))) != 0;
                case MONTHLY -> day.getDayOfMonth() == monthDay;
            };
        }

        LocalDate first(LocalDate from) {
            var date = from;
            while (!matches(date)) {
                if (!date.isBefore(MAX_DATE)) throw invalid();
                date = date.plusDays(1);
            }
            return date;
        }

        long count(LocalDate from, LocalDate to) {
            long days = ChronoUnit.DAYS.between(from, to);
            if (days <= 0 || type == Type.DAILY) return Math.max(0, days);
            if (type == Type.WEEKLY) {
                long weeks = days / 7;
                long result = weeks * Integer.bitCount(weekdays);
                for (var day = from.plusWeeks(weeks); day.isBefore(to); day = day.plusDays(1)) {
                    if (matches(day)) result++;
                }
                return result;
            }
            var month = YearMonth.from(from);
            var last = YearMonth.from(to.minusDays(1));
            long result = 0;
            while (!month.isAfter(last)) {
                if (monthDay <= month.lengthOfMonth()) {
                    var candidate = month.atDay(monthDay);
                    if (!candidate.isBefore(from) && candidate.isBefore(to)) result++;
                }
                month = month.plusMonths(1);
            }
            return result;
        }

        LocalDate at(LocalDate first, long offset) {
            if (type == Type.DAILY && offset >= 0 && offset <= ChronoUnit.DAYS.between(first, MAX_DATE)) {
                return first.plusDays(offset);
            }
            long low = first.toEpochDay();
            long high = MAX_DATE.toEpochDay();
            if (offset < 0 || offset >= count(first, MAX_DATE.plusDays(1))) throw missing();
            while (low < high) {
                long middle = (low + high) / 2;
                if (count(first, LocalDate.ofEpochDay(middle + 1)) > offset) high = middle;
                else low = middle + 1;
            }
            return LocalDate.ofEpochDay(low);
        }

        JsonNode json() {
            var result = JsonNodeFactory.instance.objectNode().put("type", type.name());
            if (type == Type.WEEKLY) {
                var days = result.putArray("weekdays");
                for (int index = 0; index < 7; index++) {
                    if ((weekdays & (1 << index)) != 0) days.add(index + 1);
                }
            }
            if (type == Type.MONTHLY) result.put("dayOfMonth", monthDay);
            return result;
        }
    }
}
