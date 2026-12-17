package agendo.todo.service;

import agendo.common.contract.PhasePorts.ScheduleIntent;
import agendo.common.contract.PhasePorts.Todo;
import agendo.todo.api.TodoModuleApi.Failure;
import agendo.todo.entity.Todo.Deadline;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

import static agendo.todo.entity.Todo.BUSINESS_ZONE;

final class TodoReminderPlan {
    private static final String DUE = "TODO_DUE";
    private static final String OVERDUE = "TODO_OVERDUE";

    static List<ScheduleIntent> candidates(Todo todo, String cycle) {
        if (!"OPEN".equals(todo.status()) || todo.deadline() == null) return List.of();
        var deadline = Deadline.fromJson(todo.deadline());
        var control = Control.fromJson(todo.reminder());
        if (control.mode().equals("CLOSED")) return List.of();
        var daily = deadline.date().atTime(17, 0).toInstant(BUSINESS_ZONE);
        var overdue = deadline.date().plusDays(1).atTime(9, 0).toInstant(BUSINESS_ZONE);
        var result = new ArrayList<ScheduleIntent>(2);
        if ((deadline.time() == null || !deadline.time().isBefore(LocalTime.of(17, 0)))
                && control.allows(daily)) result.add(new ScheduleIntent(DUE, cycle, daily));
        if (control.allows(overdue)) result.add(new ScheduleIntent(OVERDUE, cycle, overdue));
        return List.copyOf(result);
    }

    static boolean currentlyEligible(Todo todo, ScheduleIntent intent, Instant now) {
        return "ENABLED".equals(todo.effectiveReminderMode()) && !now.isBefore(intent.dueAt());
    }

    record Control(String mode, Instant resumeAt) {
        static Control fromRequest(JsonNode input, Instant now) {
            var control = fromJson(input);
            if (control.resumeAt() != null && !control.resumeAt().isAfter(now)) {
                throw new Failure(400, "INVALID_REQUEST", "恢复提醒的时间必须晚于当前时间");
            }
            return control;
        }

        static Control fromJson(JsonNode input) {
            if (input.isMissingNode()) return new Control("ENABLED", null);
            var mode = input.path("mode").asString("");
            if ((mode.equals("ENABLED") || mode.equals("CLOSED")) && input.size() == 1) {
                return new Control(mode, null);
            }
            if (mode.equals("PAUSED") && input.size() == 2) {
                var value = input.path("resumeAt").asString("");
                try {
                    if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,3})?(Z|[+-][0-9]{2}:[0-9]{2})")) {
                        var timestamp = OffsetDateTime.parse(value);
                        if (Math.abs(timestamp.getOffset().getTotalSeconds()) <= 14 * 3600) {
                            return new Control(mode, timestamp.toInstant());
                        }
                    }
                } catch (DateTimeParseException invalid) {
                    throw invalidReminder();
                }
            }
            throw invalidReminder();
        }

        String effectiveAt(Instant now) {
            return mode.equals("PAUSED") && !now.isBefore(resumeAt) ? "ENABLED" : mode;
        }

        JsonNode toJson() {
            var object = JsonNodeFactory.instance.objectNode().put("mode", mode);
            if (resumeAt != null) object.put("resumeAt", resumeAt.toString());
            return object;
        }

        LocalDateTime utcResume() {
            return resumeAt == null ? null : LocalDateTime.ofInstant(resumeAt, ZoneOffset.UTC);
        }

        boolean allows(Instant dueAt) {
            return resumeAt == null || !dueAt.isBefore(resumeAt);
        }

        private static Failure invalidReminder() {
            return new Failure(400, "INVALID_REQUEST", "未识别待办提醒方式，请选择开启、关闭或暂停。暂停时需提供含时区的恢复时间，例如2026-12-27T09:00:00+08:00。");
        }
    }
}
