package agendo.calendar.service;

import agendo.calendar.api.CalendarModuleApi;
import agendo.calendar.entity.CalendarEvent;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Comparator;
import java.nio.charset.StandardCharsets;

@Service
public class CalendarService implements CalendarModuleApi, ReferenceOwner {
    private static final String ORDINARY = """
            SELECT * FROM calendar_event
            WHERE user_id = ? AND id = ? AND series_id IS NULL AND deleted_at IS NULL
            """;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final CalendarReminderCoordinator reminders;
    private final RecurrenceService recurrence;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public CalendarService(JdbcTemplate jdbc, Clock clock, CalendarReminderCoordinator reminders,
                           RecurrenceService recurrence) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.reminders = reminders;
        this.recurrence = recurrence;
    }

    public static void validateAgentCreate(JsonNode input) {
        if (input.has("links") || input.has("newAssets")) throw CalendarEvent.invalid("请把关联和新附件作为独立步骤");
        boolean hasStart = input.hasNonNull("startTime");
        boolean hasEnd = input.hasNonNull("endTime");
        if (input.path("allDay").asBoolean(false) && (hasStart || hasEnd)) {
            throw CalendarEvent.invalid("草稿同时设置了全天和具体时间，请确认日程应该使用哪一种。");
        }
        if (hasStart != hasEnd || (input.path("allDay").isBoolean()
                && !input.path("allDay").asBoolean() && !hasStart)) {
            throw CalendarEvent.invalid("这个定时日程缺少" + (hasStart ? "结束时间" : hasEnd ? "开始时间" : "开始和结束时间")
                    + "，请补充同一天的起止时间，例如09:00到10:00。如果只有截止时间，可以改建待办。");
        }
        var event = CalendarEvent.parse(input, null);
        CalendarReminderPlan.trigger(event);
        var rule = input.path("recurrence");
        if (!rule.isMissingNode() && !rule.isNull()) RecurrenceService.Rule.parse(rule, event.date());
    }

    @Override
    @Transactional
    public Event create(SessionActor actor, CreateEventRequest command) {
        var input = command.fields();
        var event = CalendarEvent.parse(input, null);
        var trigger = CalendarReminderPlan.trigger(event);
        var ruleInput = input.path("recurrence");
        var rule = ruleInput.isMissingNode() || ruleInput.isNull() ? null
                : RecurrenceService.Rule.parse(ruleInput, clock.instant().atOffset(CalendarEvent.BUSINESS_ZONE).toLocalDate());
        jdbc.update("""
                INSERT INTO calendar_event (user_id, title, first_local_date, all_day, start_local_time,
                    end_local_time, description, location, reminder, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, actor.userId().toJdbc(), event.title(), event.date(), event.allDay(),
                event.startTime(), event.endTime(), event.description(), event.location(),
                event.reminder().toString(), now());
        var id = PosId.fromJdbc(jdbc.queryForObject("SELECT LAST_INSERT_ID()", BigDecimal.class));
        var created = rule == null ? read(actor, id) : recurrence.activate(actor, id, event, rule);
        if (rule == null) replaceReminder(actor, created, trigger, false);
        else reminders.refresh(actor, id, null);
        return created;
    }

    @Override
    public Event read(SessionActor actor, PosId id) {
        return ordinary(actor, id, false);
    }

    @Override
    @Transactional
    public void lockActive(SessionActor actor, Ref target) {
        if (target.type() == ResourceType.CALENDAR_EVENT) {
            ordinary(actor, target.id(), true);
            return;
        }
        if (target.type() != ResourceType.CALENDAR_SERIES) throw RecurrenceService.missing();
        var locked = jdbc.query("""
                SELECT id FROM calendar_event WHERE user_id=? AND anchor_key=? AND segment_state<>'PURGED' FOR UPDATE
                """, (row, index) -> row.getBigDecimal(1), actor.userId().toJdbc(), target.id().toJdbc());
        if (locked.isEmpty() || CalendarDeletionRange.visible(1, Long.MAX_VALUE,
                recurrence.ranges(actor, target.id())).isEmpty()) throw RecurrenceService.missing();
    }

    public ReferenceSnapshot referenceSnapshot(SessionActor actor, Ref target) {
        var sql = switch (target.type()) {
            case CALENDAR_EVENT -> """
                    SELECT revision, deleted_at, NULL AS deletion_ranges
                    FROM calendar_event WHERE user_id=? AND id=? AND series_id IS NULL
                    """;
            case CALENDAR_SERIES -> """
                    SELECT revision, deleted_at, deletion_ranges
                    FROM calendar_event WHERE user_id=? AND anchor_key=? AND segment_state<>'PURGED'
                    """;
            default -> throw RecurrenceService.missing();
        };
        return jdbc.query(sql, (row, index) -> {
            boolean recycled = target.type() == ResourceType.CALENDAR_EVENT
                    ? row.getTimestamp("deleted_at") != null
                    : CalendarDeletionRange.visible(1, Long.MAX_VALUE,
                            CalendarDeletionRange.parse(row.getString("deletion_ranges"))).isEmpty();
            return new ReferenceSnapshot(PosId.fromJdbc(row.getBigDecimal("revision")), recycled);
        }, actor.userId().toJdbc(), target.id().toJdbc()).stream().findFirst()
                .orElseThrow(RecurrenceService::missing);
    }

    @Override
    public Event occurrence(SessionActor actor, PosId series, PosId number) {
        return recurrence.read(actor, series, number);
    }

    @Override
    public List<Event> conflicts(SessionActor actor, JsonNode input) {
        CalendarEvent.validateFields(input, Set.of("date", "allDay", "startTime", "endTime", "exclude"));
        var date = CalendarEvent.date(input.path("date"));
        var allDayNode = input.path("allDay");
        if (!allDayNode.isBoolean()) throw CalendarEvent.invalid("全天标记无效");
        boolean allDay = allDayNode.asBoolean();
        var start = CalendarEvent.timeField(input, "startTime", null);
        var end = CalendarEvent.timeField(input, "endTime", null);
        CalendarEvent.validateTimes(allDay, start, end);
        var exclude = input.path("exclude");
        if (!exclude.isMissingNode()) {
            CalendarEvent.validateFields(exclude, Set.of("id", "seriesId", "occurrenceNo"));
            if (!(exclude.size() == 1 && exclude.has("id")
                    || exclude.size() == 2 && exclude.has("seriesId") && exclude.has("occurrenceNo"))) {
                throw CalendarEvent.invalid("排除项编号无效");
            }
            for (String key : exclude.propertyNames()) revision(exclude.path(key));
        }
        if (!allDay && start.equals(end)) return List.of();
        return events(actor, date, date.plusDays(1)).stream()
                .filter(event -> event.id() == null
                        ? !event.seriesId().decimal().equals(exclude.path("seriesId").asString(""))
                            || !event.occurrenceNo().decimal().equals(exclude.path("occurrenceNo").asString(""))
                        : !event.id().decimal().equals(exclude.path("id").asString("")))
                .filter(event -> event.allDay() || !event.startTime().equals(event.endTime())
                        && (allDay || event.startTime().isBefore(end) && start.isBefore(event.endTime())))
                .toList();
    }

    private List<Event> ordinaryRange(SessionActor actor, LocalDate from, LocalDate to) {
        return jdbc.query("""
                SELECT * FROM calendar_event WHERE user_id=? AND deleted_at IS NULL AND series_id IS NULL
                    AND first_local_date>=? AND first_local_date<?
                ORDER BY first_local_date, all_day DESC, start_local_time, id
                """, this::ordinaryRow, actor.userId().toJdbc(), from, to);
    }

    private List<Event> events(SessionActor actor, LocalDate from, LocalDate to) {
        var events = new ArrayList<>(ordinaryRange(actor, from, to));
        events.addAll(recurrence.range(actor, from, to));
        events.sort(Comparator.comparing(Event::date).thenComparing(event -> !event.allDay())
                .thenComparing(Event::startTime, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(event -> (event.id() == null ? event.seriesId() : event.id()).toJdbc())
                .thenComparing(event -> event.occurrenceNo() == null ? BigDecimal.ZERO : event.occurrenceNo().toJdbc()));
        return events;
    }

    @Override
    public Page<Event> occurrences(SessionActor actor, String fromValue, String toValue, String cursor, int limit) {
        var from = CalendarEvent.date(fromValue);
        var to = CalendarEvent.date(toValue);
        if (!from.isBefore(to) || ChronoUnit.DAYS.between(from, to) > 93 || limit < 1 || limit > 100) {
            throw CalendarEvent.invalid("查询范围须在 1 至 93 天，且每页为 1 至 100 条");
        }
        var items = events(actor, from, to);
        int start = 0;
        if (cursor != null) {
            while (start < items.size() && !cursor.equals(cursor(actor, from, to, items.get(start)))) start++;
            if (start == items.size()) throw CalendarEvent.invalid("日程分页位置无效");
            start++;
        }
        int end = Math.min(start + limit, items.size());
        return new Page<>(items.subList(start, end), end < items.size()
                ? cursor(actor, from, to, items.get(end - 1)) : null);
    }

    private static String cursor(SessionActor actor, LocalDate from, LocalDate to, Event event) {
        String target = event.id() == null ? event.seriesId().decimal() + "/" + event.occurrenceNo().decimal()
                : event.id().decimal();
        var identity = actor.userId().decimal() + "/" + from + "/" + to + "/" + target;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(identity.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    @Transactional
    public Event update(SessionActor actor, PosId id, JsonNode input) {
        var current = ordinary(actor, id, true);
        verifyRevision(current, revision(input.path("revision")));
        var event = CalendarEvent.parse(input, CalendarEvent.from(current));
        var trigger = CalendarReminderPlan.trigger(event);
        var oldTrigger = CalendarReminderPlan.trigger(CalendarEvent.from(current));
        jdbc.update("""
                UPDATE calendar_event SET title=?, first_local_date=?, all_day=?, start_local_time=?,
                    end_local_time=?, description=?, location=?, reminder=?, revision=revision+1
                WHERE id=?
                """, event.title(), event.date(), event.allDay(), event.startTime(), event.endTime(),
                event.description(), event.location(), event.reminder().toString(), id.toJdbc());
        var updated = read(actor, id);
        if (!java.util.Objects.equals(oldTrigger, trigger) || !current.reminder().equals(event.reminder())) {
            replaceReminder(actor, updated, trigger, oldTrigger != null);
        }
        return updated;
    }

    @Override
    @Transactional
    public Deleted delete(SessionActor actor, PosId id, PosId revision) {
        var current = ordinary(actor, id, true);
        verifyRevision(current, revision);
        jdbc.update("UPDATE calendar_event SET deleted_at=?, revision=revision+1 WHERE id=?", now(), id.toJdbc());
        if (CalendarReminderPlan.trigger(CalendarEvent.from(current)) != null) {
            replaceReminder(actor, current, null, true);
        }
        var updated = PosId.fromJdbc(revision.toJdbc().add(BigDecimal.ONE));
        return new Deleted(new Ref(ResourceType.CALENDAR_EVENT, id), updated, id.decimal(), updated);
    }

    private Event ordinary(SessionActor actor, PosId id, boolean lock) {
        return jdbc.query(ORDINARY + (lock ? " FOR UPDATE" : ""), this::ordinaryRow,
                actor.userId().toJdbc(), id.toJdbc()).stream().findFirst()
                .orElseThrow(() -> new Failure(404, "RESOURCE_NOT_FOUND", "找不到该日程"));
    }

    private Event ordinaryRow(ResultSet row, int index) throws SQLException {
        return fields(row).event(PosId.fromJdbc(row.getBigDecimal("id")), PosId.fromJdbc(row.getBigDecimal("revision")));
    }

    static CalendarEvent fields(ResultSet row) throws SQLException {
        var reminder = row.getString("reminder");
        return new CalendarEvent(row.getString("title"), row.getObject("first_local_date", LocalDate.class),
                row.getBoolean("all_day"), row.getObject("start_local_time", LocalTime.class),
                row.getObject("end_local_time", LocalTime.class), row.getString("description"),
                row.getString("location"), JSON.readTree(reminder == null ? "{\"type\":\"NONE\"}" : reminder));
    }

    private void replaceReminder(SessionActor actor, Event event, Instant trigger, boolean cancel) {
        boolean future = trigger != null && trigger.isAfter(clock.instant());
        if (!future && !cancel) return;
        var writer = reminders.writer();
        var ref = event.id() != null ? new Ref(ResourceType.CALENDAR_EVENT, event.id())
                : new Ref(ResourceType.CALENDAR_SERIES, event.seriesId());
        writer.replace(actor, new ReminderTarget(ref, Optional.ofNullable(event.occurrenceNo())),
                future ? List.of(CalendarReminderPlan.intent(trigger)) : List.of());
    }

    void reschedule(SessionActor actor, Event event) {
        replaceReminder(actor, event, CalendarReminderPlan.trigger(CalendarEvent.from(event)), false);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    public static PosId revision(JsonNode revision) {
        try {
            return PosId.fromJson(revision);
        } catch (IllegalArgumentException invalid) {
            throw CalendarEvent.invalid("日程修订编号无效");
        }
    }

    public static void verifyRevision(Event current, PosId revision) {
        if (!current.revision().equals(revision)) {
            throw new Failure(409, "REVISION_CONFLICT", "日程已更新，请刷新后重试");
        }
    }
}
