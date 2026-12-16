package agendo.notification.entity;

import agendo.common.contract.PhasePorts.ReminderTarget;
import agendo.common.contract.PhasePorts.ScheduleIntent;
import agendo.common.contract.PosId;

public record ReminderSchedule(PosId id, PosId userId, ReminderTarget target, ScheduleIntent intent,
                               PosId version, State state) {
    public enum State { PENDING, ENQUEUED, PROCESSED, CANCELED, EXPIRED }
}
