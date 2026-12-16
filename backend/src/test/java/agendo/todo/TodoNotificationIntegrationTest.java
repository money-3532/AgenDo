package agendo.todo;

import agendo.application.usecase.notification.ProcessDueReminders;
import agendo.application.usecase.notification.ProcessDueReminders.Outcome;
import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.ReminderTarget;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import agendo.notification.api.NotificationModuleApi;
import agendo.notification.entity.ReminderSchedule;
import agendo.notification.trigger.RocketReminderTrigger;
import agendo.support.PhaseClock;
import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import agendo.todo.service.TodoService;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import phasefixtures.TodoTimeFixture;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class TodoNotificationIntegrationTest {
    @Test
    void rejectsAnElapsedPauseAndResumesOnlyTheFutureTodoReminderWithoutChangingTheLinkedEvent() throws Exception {
        try (var app = start()) {
            var http = new PhaseHttp(app);
            var actor = login(http);
            var owner = http.as("a");
            var event = owner.json("POST", "/calendar/events", Map.of("title", "关联日程", "date", "2026-11-30",
                    "allDay", true, "reminder", Map.of("type", "ALL_DAY_AT_TIME", "daysBefore", 0, "reminderTime", "09:00")));
            assertEquals(201, event.status(), event.body().toString());
            var eventTarget = new ReminderTarget(new Ref(ResourceType.CALENDAR_EVENT, PosId.parse(event.text("/id"))),
                    Optional.empty());
            var provider = app.getBean(NotificationModuleApi.class);
            var eventSchedules = provider.schedules(actor.userId(), eventTarget);
            assertEquals(1, eventSchedules.size());

            var deadline = Map.of("type", "DATE", "date", "2026-11-29");
            var clock = app.getBean(PhaseClock.class);
            var elapsedPause = Map.of("mode", "PAUSED", "resumeAt", clock.instant().toString());
            assertEquals(400, owner.json("POST", "/todos", Map.of("title", "过期暂停", "deadline", deadline,
                    "reminder", elapsedPause)).status());
            var todo = owner.json("POST", "/todos", Map.of("title", "待办提醒独立", "deadline", deadline,
                    "links", java.util.List.of(Map.of("type", "CALENDAR_EVENT", "id", event.text("/id")))));
            assertEquals(201, todo.status(), todo.body().toString());
            var id = PosId.parse(todo.text("/id"));
            var path = "/todos/" + id.decimal();
            assertEquals(400, owner.json("PATCH", path, Map.of("revision", todo.text("/revision"),
                    "reminder", elapsedPause)).status());

            var resumeAt = Instant.parse("2026-11-30T01:00:00Z");
            var paused = owner.json("PATCH", path, Map.of("revision", todo.text("/revision"),
                    "reminder", Map.of("mode", "PAUSED", "resumeAt", resumeAt.toString())));
            assertEquals(200, paused.status(), paused.body().toString());
            assertEquals("PAUSED", paused.text("/effectiveReminderMode"));
            var deleted = owner.json("DELETE", path + "?revision=" + paused.text("/revision"), null);
            assertEquals(200, deleted.status());
            clock.set(resumeAt.minusSeconds(1));
            login(http);
            var restored = owner.json("POST", "/recycle-bin/TODO/" + id.decimal() + "/restore",
                    Map.of("revision", deleted.text("/recycleRevision")));
            assertEquals(200, restored.status(), restored.body().toString());
            var restoredSchedules = schedules(app, actor, id);
            assertEquals(ReminderSchedule.State.CANCELED, restoredSchedules.get(0).state());
            assertEquals(ReminderSchedule.State.PENDING, restoredSchedules.get(1).state());
            assertEquals(resumeAt, restoredSchedules.get(1).intent().dueAt());
            assertEquals(eventSchedules, provider.schedules(actor.userId(), eventTarget));
            clock.set(resumeAt);
            assertEquals("ENABLED", owner.json("GET", path, null).text("/effectiveReminderMode"));
            assertEquals(Outcome.SETTLED, app.getBean(ProcessDueReminders.class).process(trigger(restoredSchedules.get(1))));
            assertEquals("待办提醒 · 待办提醒独立", owner.json("GET", "/notifications", null).text("/items/0/summary"));
            assertEquals(id.decimal(), owner.json("GET", "/notifications", null).text("/items/0/target/id"));
            assertEquals(eventSchedules, provider.schedules(actor.userId(), eventTarget));
        }
    }

    @Test
    void rollsBackTheTodoAndItsFirstScheduleWhenTheSecondScheduleFails() throws Exception {
        try (var app = start()) {
            var http = new PhaseHttp(app);
            var actor = login(http);
            var owner = http.as("a");
            var todo = owner.json("POST", "/todos", Map.of("title", "原待办"));
            assertEquals(201, todo.status());
            var jdbc = PhaseTestContext.jdbc(app);
            jdbc.execute("ALTER TABLE reminder_schedule ADD CHECK (reminder_kind <> 'TODO_OVERDUE')");
            var id = PosId.parse(todo.text("/id"));
            var path = "/todos/" + id.decimal();
            var failed = owner.json("PATCH", path, Map.of("revision", todo.text("/revision"), "title", "不应保存",
                    "deadline", Map.of("type", "DATE", "date", "2026-11-29")));
            assertEquals(500, failed.status());
            var reread = owner.json("GET", path, null);
            assertEquals(200, reread.status());
            assertEquals("原待办", reread.text("/title"));
            assertEquals(todo.text("/revision"), reread.text("/revision"));
            assertTrue(reread.body().path("deadline").isNull());
            assertTrue(schedules(app, actor, id).isEmpty());
        }
    }

    @Test
    void settlesTheCurrentCycleOnceEvenWhenTheTriggerArrivesJustAfterTheDeadline() throws Exception {
        try (var app = start()) {
            var http = new PhaseHttp(app);
            var actor = login(http);
            var owner = http.as("a");
            var todo = owner.json("POST", "/todos", Map.of("title", "改期待办", "deadline",
                    Map.of("type", "DATETIME", "date", "2026-11-29", "time", "17:00:00")));
            assertEquals(201, todo.status(), todo.body().toString());
            var id = PosId.parse(todo.text("/id"));
            var old = schedules(app, actor, id).get(0);
            var path = "/todos/" + id.decimal();
            var moved = owner.json("PATCH", path, Map.of("revision", todo.text("/revision"), "deadline",
                    Map.of("type", "DATETIME", "date", "2026-11-30", "time", "17:00:00")));
            assertEquals(200, moved.status(), moved.body().toString());
            var schedules = schedules(app, actor, id);
            var due = schedules.get(0);
            assertEquals("2", due.intent().cycle());
            assertEquals(Instant.parse("2026-11-30T09:00:00Z"), due.intent().dueAt());
            var clock = app.getBean(PhaseClock.class);
            clock.set(due.intent().dueAt().plusSeconds(1));
            login(http);
            assertEquals("OVERDUE", owner.json("GET", path, null).text("/displayStatus"));

            var dispatch = app.getBean(ProcessDueReminders.class);
            assertEquals(Outcome.IGNORED, dispatch.process(trigger(old)));
            assertEquals(Outcome.SETTLED, dispatch.process(trigger(due)));
            assertEquals(Outcome.IGNORED, dispatch.process(trigger(due)));
            var completed = owner.json("POST", path + "/state",
                    Map.of("action", "COMPLETE", "revision", moved.text("/revision")));
            assertEquals(200, completed.status());
            var reopened = owner.json("POST", path + "/state",
                    Map.of("action", "REOPEN", "revision", completed.text("/revision")));
            assertEquals(200, reopened.status());
            assertEquals(Outcome.IGNORED, dispatch.process(trigger(due)));
            assertEquals(1, owner.json("GET", "/notifications", null).body().path("items").size());

            var overdue = schedules(app, actor, id).get(1);
            assertEquals(Instant.parse("2026-12-01T01:00:00Z"), overdue.intent().dueAt());
            clock.set(overdue.intent().dueAt());
            assertEquals(Outcome.SETTLED, dispatch.process(trigger(overdue)));
            login(http);
            assertEquals(2, owner.json("GET", "/notifications", null).body().path("items").size());
        }
    }

    @Test
    void waitsForTheTodoWriteBeforeSettlingARealReminder() throws Exception {
        try (var app = start()) {
            var http = new PhaseHttp(app);
            var actor = login(http);
            var owner = http.as("a");
            var todo = owner.json("POST", "/todos", Map.of("title", "待办并发验证",
                    "deadline", Map.of("type", "DATE", "date", "2026-11-29")));
            assertEquals(201, todo.status(), todo.body().toString());
            var todoId = PosId.parse(todo.text("/id"));
            var due = schedules(app, actor, todoId).get(0);
            app.getBean(PhaseClock.class).set(due.intent().dueAt());

            var tasks = Executors.newSingleThreadExecutor();
            try {
                var entered = new CountDownLatch(1);
                var dispatch = app.getBean(ProcessDueReminders.class);
                var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
                var result = transaction.execute(status -> {
                    app.getBean(TodoService.class).update(actor, todoId, JsonNodeFactory.instance.objectNode()
                            .put("revision", todo.text("/revision")).put("description", "并发补充说明"));
                    var attempt = tasks.submit(() -> {
                        entered.countDown();
                        return dispatch.process(trigger(due));
                    });
                    assertDoesNotThrow(() -> assertTrue(entered.await(2, TimeUnit.SECONDS)));
                    assertThrows(TimeoutException.class, () -> attempt.get(750, TimeUnit.MILLISECONDS));
                    return attempt;
                });
                assertEquals(Outcome.SETTLED, result.get(5, TimeUnit.SECONDS));
                assertEquals(todoId.decimal(), owner.json("GET", "/notifications", null).text("/items/0/target/id"));
            } finally {
                tasks.shutdownNow();
            }
        }
    }

    private static ConfigurableApplicationContext start() throws Exception {
        return PhaseTestContext.emptyMySql().startWith(TodoTimeFixture.class, "--spring.profiles.active=local",
                "--agendo.demo.password=phase02-notification-test");
    }

    private static SessionActor login(PhaseHttp http) throws Exception {
        var login = http.as("a").json("POST", "/session",
                Map.of("username", "phase01_a", "password", "phase02-notification-test"));
        assertEquals(200, login.status());
        return new SessionActor(PosId.parse(login.text("/user/id")), UUID.randomUUID());
    }

    private static java.util.List<ReminderSchedule> schedules(ConfigurableApplicationContext app,
                                                              SessionActor actor, PosId todoId) {
        return app.getBean(NotificationModuleApi.class).schedules(actor.userId(),
                new ReminderTarget(new Ref(ResourceType.TODO, todoId), Optional.empty()));
    }

    private static RocketReminderTrigger trigger(ReminderSchedule schedule) {
        return new RocketReminderTrigger(schedule.id(), schedule.version(), schedule.intent().dueAt());
    }
}
