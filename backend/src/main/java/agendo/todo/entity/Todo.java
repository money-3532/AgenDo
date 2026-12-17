package agendo.todo.entity;

import agendo.todo.api.TodoModuleApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

public record Todo(Deadline deadline) {
    public static final ZoneOffset BUSINESS_ZONE = ZoneOffset.ofHours(8);

    public record Deadline(LocalDate date, LocalTime time) {
        public String type() {
            return time == null ? "DATE" : "DATETIME";
        }

        public static Deadline fromJson(JsonNode input) {
            if (input.isMissingNode() || input.isNull()) return null;
            var type = input.path("type").asString("");
            var date = input.path("date").asString("");
            var time = input.path("time").asString("");
            String reason = "截止日期缺失或不完整，请提供年月日，例如2026-12-27。";
            try {
                if (date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                    reason = "截止日期不存在或年份小于1000，请核对年月日，例如2026-12-27。";
                    var parsedDate = LocalDate.parse(date);
                    if (parsedDate.getYear() >= 1000) {
                        reason = type.equals("DATETIME") ? "截止时刻缺失或超出范围，请用00:00到23:59之间的时间，例如14:30。" :
                                "截止时间的类型和内容不匹配，请只填日期或同时提供日期和时刻，例如2026-12-27 14:30。";
                        if (type.equals("DATE") && input.size() == 2) return new Deadline(parsedDate, null);
                        if (type.equals("DATETIME") && input.size() == 3 && time.matches("[0-9]{2}:[0-9]{2}(:[0-9]{2})?")) {
                            return new Deadline(parsedDate, LocalTime.parse(time));
                        }
                    }
                }
            } catch (DateTimeParseException ignored) {
                // Keep the reason for the component being parsed.
            }
            throw new Failure(400, "INVALID_REQUEST", reason);
        }

        public JsonNode toJson() {
            var result = JsonNodeFactory.instance.objectNode().put("type", type()).put("date", date.toString());
            if (time != null) result.put("time", time.toString());
            return result;
        }

        public boolean overdueAt(Instant now) {
            return time == null ? now.atOffset(BUSINESS_ZONE).toLocalDate().isAfter(date)
                    : now.isAfter(date.atTime(time).toInstant(BUSINESS_ZONE));
        }
    }
}
