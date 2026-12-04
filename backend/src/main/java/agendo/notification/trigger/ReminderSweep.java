package agendo.notification.trigger;

import agendo.application.usecase.notification.ProcessDueReminders;
import agendo.notification.service.ReminderScheduleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;

@Component
public class ReminderSweep {
    private static final Logger LOG = LoggerFactory.getLogger(ReminderSweep.class);
    private final ReminderScheduleService schedules;
    private final ProcessDueReminders processor;
    private final Clock clock;

    public ReminderSweep(ReminderScheduleService schedules, ProcessDueReminders processor, Clock clock) {
        this.schedules = schedules;
        this.processor = processor;
        this.clock = clock;
    }

    public void sweep() {
        for (var trigger : schedules.due(clock.instant())) {
            try {
                processor.process(trigger);
            } catch (RuntimeException failure) {
                LOG.warn("Unable to settle reminder schedule {}", trigger.scheduleId(), failure);
            }
        }
    }
}
