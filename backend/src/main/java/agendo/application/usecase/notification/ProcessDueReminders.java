package agendo.application.usecase.notification;

import agendo.common.contract.PhasePorts.CalendarReminderCursor;
import agendo.common.contract.PhasePorts.ReminderCursor;
import agendo.common.contract.PhasePorts.ReminderEligibility;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PhasePorts.TypedProvider;
import agendo.notification.entity.ReminderSchedule.State;
import agendo.notification.entity.ReminderSchedule;
import agendo.notification.service.LogicalNotificationService;
import agendo.notification.service.ReminderScheduleService;
import agendo.notification.trigger.RocketReminderTrigger;
import agendo.user.api.UserModuleApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

@Component
public class ProcessDueReminders {
    public enum Outcome { SETTLED, SKIPPED, IGNORED }

    public static final Duration VALIDITY = ReminderScheduleService.VALIDITY;

    private final ReminderScheduleService schedules;
    private final LogicalNotificationService notifications;
    private final UserModuleApi accounts;
    private final Map<ResourceType, ReminderEligibility> eligibility;
    private final ObjectProvider<CalendarReminderCursor> seriesCursor;
    private final Clock clock;

    public ProcessDueReminders(ReminderScheduleService schedules, LogicalNotificationService notifications,
                               UserModuleApi accounts, List<TypedProvider<ReminderEligibility>> eligibility,
                               ObjectProvider<CalendarReminderCursor> seriesCursor, Clock clock) {
        this.schedules = schedules;
        this.notifications = notifications;
        this.accounts = accounts;
        this.eligibility = TypedProvider.index(eligibility);
        this.seriesCursor = seriesCursor;
        this.clock = clock;
    }

    @Transactional
    public Outcome process(RocketReminderTrigger trigger) {
        var schedule = schedules.findActive(trigger).orElse(null);
        if (schedule == null || clock.instant().isBefore(trigger.scheduledAt())) {
            return Outcome.IGNORED;
        }
        var provider = eligibility.get(schedule.target().target().type());
        if (provider == null) {
            return Outcome.IGNORED;
        }
        boolean enabled = accounts.lockEnabledAccount(schedule.userId());
        boolean eligible = enabled && provider.check(schedule.userId(), schedule.target(), schedule.intent());
        var now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        State state = !enabled ? State.CANCELED
                : !now.isBefore(trigger.scheduledAt().plus(VALIDITY)) ? State.EXPIRED
                : eligible ? State.PROCESSED : State.CANCELED;
        if (!schedules.finish(trigger, state)) {
            return Outcome.IGNORED;
        }
        if (state == State.PROCESSED) {
            notifications.create(schedule, now);
        }
        if (enabled && schedule.target().target().type() == ResourceType.CALENDAR_SERIES) {
            advanceSeries(schedule, now.minus(VALIDITY));
        }
        return state == State.PROCESSED ? Outcome.SETTLED : Outcome.SKIPPED;
    }

    private void advanceSeries(ReminderSchedule finished, Instant windowStart) {
        var calendar = seriesCursor.getObject();
        var series = finished.target().target();
        var cursor = new ReminderCursor(finished.target().occurrenceNo().orElseThrow(),
                finished.intent().dueAt(), windowStart);
        while (true) {
            var candidate = calendar.next(finished.userId(), series.id(), cursor).orElse(null);
            if (candidate == null) {
                return;
            }
            var occurrence = candidate.target().occurrenceNo().orElseThrow();
            var dueAt = candidate.intent().dueAt();
            int beforeOrAt = dueAt.compareTo(cursor.settledAt());
            if (!candidate.target().target().equals(series) || !dueAt.isAfter(windowStart)
                    || beforeOrAt < 0 || (beforeOrAt == 0
                    && occurrence.toJdbc().compareTo(cursor.settledOccurrence().toJdbc()) <= 0)) {
                throw new IllegalStateException("Calendar returned a non-advancing reminder cursor");
            }
            if (!schedules.wasConsumed(finished.userId(), candidate.target(), candidate.intent())) {
                schedules.replaceForUser(finished.userId(), candidate.target(), List.of(candidate.intent()));
                return;
            }
            cursor = new ReminderCursor(occurrence, dueAt, windowStart);
        }
    }
}
