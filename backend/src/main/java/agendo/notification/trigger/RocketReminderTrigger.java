package agendo.notification.trigger;

import agendo.common.contract.PosId;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

public record RocketReminderTrigger(PosId scheduleId, PosId version, Instant scheduledAt) {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    public RocketReminderTrigger {
        Objects.requireNonNull(scheduleId);
        Objects.requireNonNull(version);
        if (!scheduledAt.equals(scheduledAt.truncatedTo(ChronoUnit.MILLIS))) {
            throw new IllegalArgumentException("Expected a millisecond reminder timestamp");
        }
    }

    public byte[] encode() {
        return JSON.createObjectNode()
                .put("scheduleId", scheduleId.decimal())
                .put("scheduleVersion", version.decimal())
                .put("scheduledAt", scheduledAt.toString())
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    public static Optional<RocketReminderTrigger> decode(byte[] message) {
        if (message == null || message.length == 0 || message.length > 256) {
            return Optional.empty();
        }
        try {
            var fields = JSON.readTree(message);
            if (!fields.isObject() || fields.size() != 3 || !fields.path("scheduledAt").isString()) {
                return Optional.empty();
            }
            return Optional.of(new RocketReminderTrigger(PosId.fromJson(fields.path("scheduleId")),
                    PosId.fromJson(fields.path("scheduleVersion")),
                    Instant.parse(fields.path("scheduledAt").asString())));
        } catch (IllegalArgumentException | java.time.DateTimeException | tools.jackson.core.JacksonException invalid) {
            return Optional.empty();
        }
    }
}
