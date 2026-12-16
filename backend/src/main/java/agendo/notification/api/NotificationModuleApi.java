package agendo.notification.api;

import agendo.common.contract.PhasePorts.ReminderTarget;
import agendo.common.contract.PosId;
import agendo.notification.entity.ReminderSchedule;

import java.util.List;

public interface NotificationModuleApi {
    List<ReminderSchedule> schedules(PosId userId, ReminderTarget target);
}
