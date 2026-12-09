package agendo.notification;

import agendo.application.usecase.notification.ProcessDueReminders;
import agendo.application.usecase.notification.ProcessDueReminders.Outcome;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.notification.api.NotificationModuleApi;
import agendo.notification.entity.ReminderSchedule;
import agendo.notification.trigger.ReminderSweep;
import agendo.notification.trigger.RocketReminderTrigger;
import agendo.support.PhaseClock;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import phasefixtures.ReminderDispatchFixture;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReminderDispatchTest {
    @TempDir
    Path files;

    @Test
    void ignoresOldAndDuplicateMessages() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(ReminderDispatchFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase06-unit-test",
                "--agendo.files.root=" + files)) {
            var actor = new SessionActor(PosId.parse("1"), UUID.randomUUID());
            var target = new ReminderTarget(new Ref(ResourceType.TODO, PosId.parse("7")), Optional.empty());
            var writer = app.getBean(ReminderScheduleWriter.class);
            var notifications = app.getBean(NotificationModuleApi.class);
            var dispatch = app.getBean(ProcessDueReminders.class);
            var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var due = Instant.parse("2026-11-29T09:00:00Z");
            app.getBean(PhaseClock.class).set(due.plusSeconds(1));

            transaction.executeWithoutResult(status -> writer.replace(actor, target,
                    List.of(new ScheduleIntent("TODO_DUE", "1", due.minusSeconds(60)))));
            var obsolete = trigger(notifications.schedules(actor.userId(), target).get(0));
            transaction.executeWithoutResult(status -> writer.replace(actor, target,
                    List.of(new ScheduleIntent("TODO_DUE", "2", due))));
            var current = trigger(notifications.schedules(actor.userId(), target).get(0));

            assertEquals(Outcome.IGNORED, dispatch.process(obsolete));
            assertEquals(Outcome.SETTLED, dispatch.process(current));
            assertEquals(Outcome.IGNORED, dispatch.process(current));
            assertEquals(ReminderSchedule.State.PROCESSED, notifications.schedules(actor.userId(), target).get(0).state());
        }
    }

    private static RocketReminderTrigger trigger(ReminderSchedule schedule) {
        return new RocketReminderTrigger(schedule.id(), schedule.version(), schedule.intent().dueAt());
    }

    @Test
    void advancesSeriesByActualTimeEvenWhenOccurrenceNumberDecreases() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(ReminderDispatchFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase06-unit-test",
                "--agendo.files.root=" + files)) {
            var actor = new SessionActor(PosId.parse("1"), UUID.randomUUID());
            var target = new ReminderTarget(new Ref(ResourceType.CALENDAR_SERIES, PosId.parse("15")),
                    Optional.of(PosId.parse("5")));
            var writer = app.getBean(ReminderScheduleWriter.class);
            var notifications = app.getBean(NotificationModuleApi.class);
            var dispatch = app.getBean(ProcessDueReminders.class);
            var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var due = Instant.parse("2026-11-29T09:00:00Z");
            app.getBean(PhaseClock.class).set(due.plusSeconds(2));
            transaction.executeWithoutResult(status -> writer.replace(actor, target,
                    List.of(new ScheduleIntent("CALENDAR_EVENT", null, due))));
            var first = trigger(notifications.schedules(actor.userId(), target).get(0));

            assertEquals(Outcome.SETTLED, dispatch.process(first));
            var next = notifications.schedules(actor.userId(), target).get(0);
            assertEquals(ReminderSchedule.State.PENDING, next.state());
            assertEquals(Optional.of(PosId.parse("3")), next.target().occurrenceNo());
            assertEquals(due.plusSeconds(1), next.intent().dueAt());
            assertEquals(Outcome.IGNORED, dispatch.process(first));
            assertEquals(Outcome.SETTLED, dispatch.process(trigger(next)));
        }
    }

    @Test
    void repairsMissingBrokerTriggerWithoutReplayingExpiredSchedules() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(ReminderDispatchFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase06-unit-test",
                "--agendo.files.root=" + files)) {
            var actor = new SessionActor(PosId.parse("1"), UUID.randomUUID());
            var target = new ReminderTarget(new Ref(ResourceType.TODO, PosId.parse("7")), Optional.empty());
            var writer = app.getBean(ReminderScheduleWriter.class);
            var notification = app.getBean(NotificationModuleApi.class);
            var sweep = app.getBean(ReminderSweep.class);
            var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var now = Instant.parse("2026-11-29T09:00:00Z");
            app.getBean(PhaseClock.class).set(now);
            transaction.executeWithoutResult(status -> writer.replace(actor, target, List.of(
                    new ScheduleIntent("TODO_DUE", "1", now.minusSeconds(300)),
                    new ScheduleIntent("TODO_OVERDUE", "1", now.minusSeconds(299)))));

            sweep.sweep();
            assertEquals(List.of(ReminderSchedule.State.EXPIRED, ReminderSchedule.State.PROCESSED),
                    notification.schedules(actor.userId(), target).stream().map(ReminderSchedule::state).toList());
            sweep.sweep();
            assertEquals(List.of(ReminderSchedule.State.EXPIRED, ReminderSchedule.State.PROCESSED),
                    notification.schedules(actor.userId(), target).stream().map(ReminderSchedule::state).toList());
        }
    }
}
