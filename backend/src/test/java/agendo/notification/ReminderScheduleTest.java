package agendo.notification;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.notification.api.NotificationModuleApi;
import agendo.notification.entity.ReminderSchedule;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ReminderScheduleTest {
    private static final SessionActor ACTOR = new SessionActor(PosId.parse("1"), UUID.randomUUID());
    private static final ReminderTarget TARGET =
            new ReminderTarget(new Ref(ResourceType.TODO, PosId.parse("7")), Optional.empty());
    private static final Instant DUE = Instant.parse("2026-11-29T09:00:00Z");
    private static final Instant OVERDUE = Instant.parse("2026-11-30T01:00:00Z");

    @Test
    void recordsBothTodoIntentsWithoutChangingEqualScheduleVersions() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start()) {
            var writers = app.getBeansOfType(ReminderScheduleWriter.class);
            assertEquals(1, writers.size(), "the shared reminder writer is registered");
            var writer = writers.values().iterator().next();
            var notifications = app.getBean(NotificationModuleApi.class);
            var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var future = List.of(new ScheduleIntent("TODO_DUE", "1", DUE),
                    new ScheduleIntent("TODO_OVERDUE", "1", OVERDUE));

            transaction.executeWithoutResult(status -> writer.replace(ACTOR, TARGET, future));
            var original = notifications.schedules(ACTOR.userId(), TARGET);
            assertEquals(List.of(DUE, OVERDUE), original.stream().map(s -> s.intent().dueAt()).toList());

            transaction.executeWithoutResult(status -> writer.replace(ACTOR, TARGET, future));
            assertEquals(original.stream().map(ReminderSchedule::version).toList(),
                    notifications.schedules(ACTOR.userId(), TARGET).stream().map(ReminderSchedule::version).toList());
        }
    }

    @Test
    void changedDeadlineCancelsOldTimesAndRollbackKeepsThePreviousPlan() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start()) {
            var writer = app.getBean(ReminderScheduleWriter.class);
            var notifications = app.getBean(NotificationModuleApi.class);
            var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var original = new ScheduleIntent("TODO_DUE", "1", DUE);
            transaction.executeWithoutResult(status -> writer.replace(ACTOR, TARGET, List.of(original)));
            var first = notifications.schedules(ACTOR.userId(), TARGET).get(0);
            var replacement = new ScheduleIntent("TODO_OVERDUE", "2", OVERDUE);

            transaction.executeWithoutResult(status -> {
                writer.replace(ACTOR, TARGET, List.of(replacement));
                status.setRollbackOnly();
            });
            assertEquals(List.of(first), notifications.schedules(ACTOR.userId(), TARGET));

            transaction.executeWithoutResult(status -> writer.replace(ACTOR, TARGET, List.of(replacement)));
            var changed = notifications.schedules(ACTOR.userId(), TARGET);
            assertEquals(ReminderSchedule.State.CANCELED, changed.get(0).state());
            assertNotEquals(first.version(), changed.get(0).version());
            assertEquals(replacement, changed.get(1).intent());
        }
    }
}
