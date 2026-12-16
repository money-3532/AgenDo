package agendo.calendar.service;

import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.calendar.entity.CalendarEvent;
import agendo.common.contract.PhasePorts.ScheduleIntent;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Set;

import static agendo.calendar.entity.CalendarEvent.BUSINESS_ZONE;

final class CalendarReminderPlan {
    private static final String KIND = "CALENDAR_DUE";

    private CalendarReminderPlan() {}

    static Instant trigger(CalendarEvent event) {
        var reminder = event.reminder();
        String type = reminder.path("type").asString("");
        return switch (type) {
            case "NONE" -> {
                CalendarEvent.validateFields(reminder, Set.of("type"));
                yield null;
            }
            case "ALL_DAY_AT_TIME" -> {
                CalendarEvent.validateFields(reminder, Set.of("type", "daysBefore", "reminderTime"));
                if (!event.allDay()) throw incompatible();
                int days = integer(reminder.path("daysBefore"), Set.of(0, 1));
                yield event.date().minusDays(days).atTime(CalendarEvent.time(reminder.path("reminderTime")))
                        .toInstant(BUSINESS_ZONE);
            }
            case "BEFORE_MINUTES", "BEFORE_DAYS" -> {
                CalendarEvent.validateFields(reminder, Set.of("type", "value"));
                if (event.allDay()) throw incompatible();
                boolean minutes = type.equals("BEFORE_MINUTES");
                int value = integer(reminder.path("value"), minutes ? Set.of(5, 15, 30, 60) : Set.of(1));
                var start = event.date().atTime(event.startTime());
                yield (minutes ? start.minusMinutes(value) : start.minusDays(value)).toInstant(BUSINESS_ZONE);
            }
            default -> throw CalendarEvent.invalid("提醒设置无效");
        };
    }

    static ScheduleIntent intent(Instant due) {
        return new ScheduleIntent(KIND, null, due);
    }

    private static int integer(JsonNode value, Set<Integer> values) {
        int parsed = value.asInt(Integer.MIN_VALUE);
        if (!value.isIntegralNumber() || !values.contains(parsed)) throw CalendarEvent.invalid("提醒设置无效");
        return parsed;
    }

    private static Failure incompatible() {
        return new Failure(422, "VALIDATION_FAILED", "提醒方式与日程类型不匹配");
    }
}
