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
            throw invalid("未能确定是否全天，请说明是全天，或给出起止时间，例如09:00到10:00。");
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
            throw invalid("日程包含不支持的内容，请分开填写日程信息、重复规则和提醒。");
        }
    }

    public static LocalDate date(JsonNode input) {
        return date(input.asString(""));
    }

    public static LocalDate date(String value) {
        try {
            if (value.matches("[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}")) return LocalDate.parse(value);
        } catch (DateTimeParseException ignored) {
            throw invalid("日程日期缺失、格式不完整或日期不存在，请填写真实年月日，例如2026-12-27。");
        }
        throw invalid("日程日期缺失、格式不完整或日期不存在，请填写真实年月日，例如2026-12-27。");
    }

    public static LocalTime timeField(JsonNode input, String field, LocalTime fallback) {
        var value = input.path(field);
        if (value.isMissingNode()) return fallback;
        return value.isNull() ? null : time(value, field.equals("startTime") ? "开始时间" : "结束时间");
    }

    public static LocalTime time(JsonNode input) {
        return time(input, "提醒时间");
    }

    private static LocalTime time(JsonNode input, String field) {
        String value = input.asString("");
        try {
            if (value.matches("[0-9]{2}:[0-9]{2}")) return LocalTime.parse(value);
        } catch (DateTimeParseException ignored) {
            throw invalid(field + "超出范围，请用00:00到23:59之间的时间，例如09:30。");
        }
        throw invalid(field + "需要两位小时和两位分钟，请用24小时制，例如09:30。");
    }

    public static void validateTimes(boolean allDay, LocalTime start, LocalTime end) {
        if (allDay ? start != null || end != null : start == null || end == null || end.isBefore(start)) {
            throw new Failure(422, "VALIDATION_FAILED", allDay ? "全天日程不能同时填写具体时间，请取消全天或去掉起止时间。" :
                    start == null || end == null ? "定时日程需要开始和结束时间，例如09:00到10:00。" :
                    "结束时间早于开始时间，请填写同一天内的起止时间，例如09:00到10:00。");
        }
    }

    private static String string(JsonNode input, String field, String fallback, int limit, boolean nullable) {
        var value = input.path(field);
        if (value.isMissingNode() && (fallback != null || nullable)) return fallback;
        if (nullable && value.isNull()) return null;
        String label = field.equals("title") ? "日程标题" : field.equals("location") ? "地点" : "日程说明";
        if (!value.isString()) throw invalid(label + "缺失或未整理成文字，请填写不超过" + limit + "字的文字。");
        String content = field.equals("description") ? value.asString().strip()
                : value.asString().replaceAll("^ +| +$", "");
        if (content.isEmpty() || content.codePointCount(0, content.length()) > limit
                || (!field.equals("description") && content.codePoints().anyMatch(Character::isISOControl))) {
            throw invalid(label + (content.isEmpty() ? "为空，请填写文字或省略可选项。" :
                    content.codePointCount(0, content.length()) > limit ? "过长，请缩短到" + limit + "字以内。" :
                    "含换行或控制字符，请改为单行文字。"));
        }
        return content;
    }

    public static Failure invalid(String message) {
        return new Failure(400, "INVALID_REQUEST", message);
    }
}
