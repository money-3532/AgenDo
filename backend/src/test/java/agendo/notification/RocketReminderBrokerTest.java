package agendo.notification;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.notification.api.NotificationModuleApi;
import agendo.notification.entity.ReminderSchedule.State;
import agendo.notification.trigger.RocketReminderBroker;
import agendo.support.PhaseClock;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import phasefixtures.ReminderDispatchFixture;

import java.nio.file.Path;
import java.time.Instant;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@EnabledIfEnvironmentVariable(named = "AGENDO_TEST_ROCKETMQ", matches = "127\\.0\\.0\\.1:[0-9]+")
class RocketReminderBrokerTest {
    @TempDir
    Path files;

    @Test
    void brokerDeliversAnEnqueuedScheduleWithoutRunningTheDatabaseSweep() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(ReminderDispatchFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase06-unit-test",
                "--agendo.files.root=" + files,
                "--agendo.rocketmq.nameserver=" + System.getenv("AGENDO_TEST_ROCKETMQ"),
                "--agendo.rocketmq.topic=AgendoPhase06ReminderDelay")) {
            var clock = app.getBean(PhaseClock.class);
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            var due = now.plusSeconds(12);
            clock.set(now);
            var actor = new SessionActor(PosId.parse("1"), UUID.randomUUID());
            var target = new ReminderTarget(new Ref(ResourceType.TODO, PosId.parse("7")), Optional.empty());
            var writer = app.getBean(ReminderScheduleWriter.class);
            var notifications = app.getBean(NotificationModuleApi.class);
            var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            transaction.executeWithoutResult(status -> writer.replace(actor, target,
                    List.of(new ScheduleIntent("TODO_DUE", "1", due))));

            app.getBean(RocketReminderBroker.class).publish();
            assertEquals(State.ENQUEUED, notifications.schedules(actor.userId(), target).get(0).state());
            clock.set(due);
            awaitProcessed(notifications, actor, target, due);
        }
    }

    @Test
    void brokerRetainsADelayWhileTheApplicationConsumerIsStopped() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(ReminderDispatchFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase06-unit-test",
                "--agendo.files.root=" + files,
                "--agendo.rocketmq.nameserver=" + System.getenv("AGENDO_TEST_ROCKETMQ"),
                "--agendo.rocketmq.topic=AgendoPhase06ReminderDelay")) {
            var clock = app.getBean(PhaseClock.class);
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            var due = now.plusSeconds(20);
            clock.set(now);
            var actor = new SessionActor(PosId.parse("1"), UUID.randomUUID());
            var target = new ReminderTarget(new Ref(ResourceType.TODO, PosId.parse("8")), Optional.empty());
            var writer = app.getBean(ReminderScheduleWriter.class);
            var notifications = app.getBean(NotificationModuleApi.class);
            var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            transaction.executeWithoutResult(status -> writer.replace(actor, target,
                    List.of(new ScheduleIntent("TODO_DUE", "1", due))));
            var broker = app.getBean(RocketReminderBroker.class);
            broker.publish();
            assertEquals(State.ENQUEUED, notifications.schedules(actor.userId(), target).get(0).state());
            broker.stop();
            while (Instant.now().isBefore(due.plusSeconds(2))) Thread.sleep(100);
            assertFalse(broker.isRunning(), "The reminder background jobs are disabled in this test");
            assertEquals(State.ENQUEUED, notifications.schedules(actor.userId(), target).get(0).state());
            clock.set(due.plusSeconds(2));
            broker.start();
            awaitProcessed(notifications, actor, target, due);
        }
    }

    private static void awaitProcessed(NotificationModuleApi notifications, SessionActor actor, ReminderTarget target,
                                       Instant due) throws InterruptedException {
        var end = Instant.now().plusSeconds(40);
        while (Instant.now().isBefore(end)
                && notifications.schedules(actor.userId(), target).get(0).state() != State.PROCESSED) {
            Thread.sleep(250);
        }
        assertEquals(State.PROCESSED, notifications.schedules(actor.userId(), target).get(0).state());
        System.out.printf("Confirmed broker settlement %d ms after scheduled time%n", Duration.between(due, Instant.now()).toMillis());
    }
}
