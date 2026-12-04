package agendo.notification;

import agendo.common.contract.PosId;
import agendo.notification.trigger.RocketReminderTrigger;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReminderTriggerTest {
    @Test
    void brokerTriggerCarriesOnlyLosslessScheduleIdentityAndTiming() {
        var trigger = new RocketReminderTrigger(PosId.parse("18446744073709551615"), PosId.parse("42"),
                Instant.parse("2026-11-29T09:00:00.123Z"));
        String expected = """
                {"scheduleId":"18446744073709551615","scheduleVersion":"42","scheduledAt":"2026-11-29T09:00:00.123Z"}
                """.stripTrailing();
        assertEquals(expected, new String(trigger.encode(), StandardCharsets.UTF_8));
        assertEquals(Optional.of(trigger), RocketReminderTrigger.decode(expected.getBytes(StandardCharsets.UTF_8)));
        assertTrue(RocketReminderTrigger.decode(expected.replace("\"42\"", "42").getBytes(StandardCharsets.UTF_8)).isEmpty());
    }
}
