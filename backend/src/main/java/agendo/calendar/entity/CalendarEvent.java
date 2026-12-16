package agendo.calendar.entity;

import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.common.contract.PhasePorts.Event;
import agendo.common.contract.PosId;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Set;

public record CalendarEvent(String title, LocalDate date, boolean allDay, LocalTime startTime,
                            LocalTime endTime, String description, String location, JsonNode reminder) {
    public static final ZoneOffset BUSINESS_ZONE = ZoneOffset.ofHours(8);
    private static final Set<String> CREATE_FIELDS = Set.of(
            "title", "date", "allDay", "startTime", "endTime", "description", "location", "reminder",
            "recurrence", "links", "newAssets");
    private static final Set<String> UPDATE_FIELDS = Set.of(
            "revision", "title", "date", "allDay", "startTime", "endTime", "description", "location", "reminder");

    public static CalendarEvent from(Event event) {
        return new CalendarEvent(event.title(), event.date(), event.allDay(), event.startTime(),
                event.endTime(), event.description(), event.location(), event.reminder());
    }

    public static CalendarEvent parse(JsonNode input, CalendarEvent current) {
        validateFields(input, current == null ? CREATE_FIELDS : UPDATE_FIELDS);
        String title = string(input, "title", current == null ? null : current.title, 200, false);
        var dateValue = input.path("date");
        LocalDate date = dateValue.isMissingNode() && current != null ? current.date : date(dateValue);
        var allDayValue = input.path("allDay");
        if (!allDayValue.isBoolean() && !(allDayValue.isMissingNode() && current != null)) {
            throw invalid("全天标记无效");
        }
        boolean allDay = allDayValue.isMissingNode() ? current.allDay : allDayValue.asBoolean();
        LocalTime start = timeField(input, "startTime", current == null ? null : current.startTime);
        LocalTime end = timeField(input, "endTime", current == null ? null : current.endTime);
        validateTimes(allDay, start, end);
        String description = string(input, "description", current == null ? null : current.description, 4000, true);
        String location = string(input, "location", current == null ? null : current.location, 255, true);
        var reminder = input.path("reminder");
        if (reminder.isMissingNode()) {
            reminder = current == null ? JsonNodeFactory.instance.objectNode().put("type", "NONE") : current.reminder;
        }
        return new CalendarEvent(title, date, allDay, start, end, description, location, reminder);
    }

    public Event event(PosId id, PosId revision) {
        return new Event(id, null, null, revision, title, date, allDay, startTime, endTime,
                description, location, null, reminder);
    }

    public static void validateFields(JsonNode input, Set<String> allowed) {
        if (!input.isObject() || !allowed.containsAll(input.propertyNames())) {
            throw invalid("日程请求包含无效字段");
        }
    }

    public static LocalDate date(JsonNode input) {
        return date(input.asString(""));
    }

    public static LocalDate date(String value) {
        try {
            if (value.matches("[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}")) return LocalDate.parse(value);
        } catch (DateTimeParseException ignored) {
            throw invalid("日程日期无效");
        }
        throw invalid("日程日期无效");
    }

    public static LocalTime timeField(JsonNode input, String field, LocalTime fallback) {
        var value = input.path(field);
        if (value.isMissingNode()) return fallback;
        return value.isNull() ? null : time(value);
    }

    public static LocalTime time(JsonNode input) {
        String value = input.asString("");
        try {
            if (value.matches("[0-9]{2}:[0-9]{2}")) return LocalTime.parse(value);
        } catch (DateTimeParseException ignored) {
            throw invalid("日程时间无效");
        }
        throw invalid("日程时间无效");
    }

    public static void validateTimes(boolean allDay, LocalTime start, LocalTime end) {
        if (allDay ? start != null || end != null : start == null || end == null || end.isBefore(start)) {
            throw new Failure(422, "VALIDATION_FAILED", "请检查日程开始与结束时间");
        }
    }

    private static String string(JsonNode input, String field, String fallback, int limit, boolean nullable) {
        var value = input.path(field);
        if (value.isMissingNode() && (fallback != null || nullable)) return fallback;
        if (nullable && value.isNull()) return null;
        if (!value.isString()) throw invalid("日程文字字段无效");
        String content = field.equals("description") ? value.asString().strip()
                : value.asString().replaceAll("^ +| +$", "");
        if (content.isEmpty() || content.codePointCount(0, content.length()) > limit
                || (!field.equals("description") && content.codePoints().anyMatch(Character::isISOControl))) {
            throw invalid("日程文字字段无效");
        }
        return content;
    }

    public static Failure invalid(String message) {
        return new Failure(400, "INVALID_REQUEST", message);
    }
}
