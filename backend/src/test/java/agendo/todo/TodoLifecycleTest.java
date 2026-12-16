package agendo.todo;

import agendo.common.contract.PhasePorts.ListFilter;
import agendo.common.contract.PhasePorts.Action;
import agendo.common.contract.PhasePorts.ActionBinding;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.Todo;
import agendo.common.contract.PhasePorts.OwnedRecycle;
import agendo.common.contract.PhasePorts.RecycleKey;
import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.ReminderTarget;
import agendo.common.contract.PhasePorts.ScheduleIntent;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PosId;
import agendo.support.PhaseClock;
import agendo.support.PhaseHttp;
import agendo.user.service.UserSessionService;
import org.junit.jupiter.api.Test;
import phasefixtures.TodoTimeFixture;
import phasefixtures.TodoScheduleFixture;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.EnumMap;
import java.util.Optional;
import java.util.Set;

import static agendo.todo.TodoCrudTest.login;
import static agendo.todo.TodoCrudTest.start;
import static org.junit.jupiter.api.Assertions.*;

class TodoLifecycleTest {
    @Test
    void approvedTodoActionsUseTheSamePublicWrites() throws Exception {
        try (var application = start()) {
            var http = new PhaseHttp(application);
            var login = http.as("phase01_a").json("POST", "/session", Map.of(
                    "username", "phase01_a", "password", "phase02-isolated-test"));
            var actor = application.getBean(UserSessionService.class)
                    .fromCookie(login.cookie().split("=", 2)[1]).orElseThrow().session().actor();
            var actions = new EnumMap<Action, ActionBinding<?, ?>>(Action.class);
            application.getBeansOfType(ActionBinding.class).values().forEach(binding -> { if (binding.action().name().startsWith("TODO_")) actions.put(binding.action(), binding); });
            assertEquals(Set.of(Action.TODO_CREATE, Action.TODO_UPDATE, Action.TODO_SET_STATE, Action.TODO_DELETE),
                    actions.keySet());
            var created = (Todo) invoke(actions.get(Action.TODO_CREATE), actor, Map.of("title", "已确认待办"));
            var edited = (Todo) invoke(actions.get(Action.TODO_UPDATE), actor, Map.of("id", created.id().decimal(),
                    "revision", created.revision().decimal(), "changes", Map.of("priority", "URGENT")));
            var completed = (Todo) invoke(actions.get(Action.TODO_SET_STATE), actor, Map.of("id", edited.id().decimal(),
                    "revision", edited.revision().decimal(), "action", "COMPLETE"));
            var user = http.as("phase01_a");
            var path = "/todos/" + created.id().decimal();
            assertEquals("URGENT", user.json("GET", path, null).text("/priority"));
            assertEquals("COMPLETED", user.json("GET", path, null).text("/status"));
            invoke(actions.get(Action.TODO_DELETE), actor, Map.of("id", completed.id().decimal(),
                    "revision", completed.revision().decimal()));
            assertEquals(404, user.json("GET", path, null).status());
        }
    }

    private static <A, R> R invoke(ActionBinding<A, R> binding, SessionActor actor, Object args) {
        return binding.handler().apply(actor, JsonMapper.builder().build().convertValue(args, binding.payloadType()));
    }
    @Test
    void terminalTransitions() throws Exception {
        try (var application = start(TodoTimeFixture.class)) {
            var user = login(new PhaseHttp(application), "phase01_a");
            var created = user.json("POST", "/todos", Map.of("title", "状态转换"));
            var path = "/todos/" + created.text("/id");
            var completed = state(user, path, created, "COMPLETE");
            assertEquals(200, completed.status());
            assertEquals("COMPLETED", user.json("GET", path, null).text("/status"));
            var rejected = state(user, path, completed, "CANCEL");
            assertEquals(422, rejected.status());
            assertEquals("INVALID_TRANSITION", rejected.text("/code"));
            var reopened = state(user, path, completed, "REOPEN");
            assertEquals("OPEN", reopened.text("/status"));
            var canceled = state(user, path, reopened, "CANCEL");
            assertEquals("CANCELED", canceled.text("/status"));
            application.getBean(PhaseClock.class).set(Instant.parse("2026-11-30T04:00:00Z"));
            var reread = user.json("GET", path, null);
            assertEquals("CANCELED", reread.text("/status"));
            assertEquals(canceled.text("/revision"), reread.text("/revision"));
        }
    }

    @Test
    void recycleAndRestore() throws Exception {
        try (var application = start()) {
            var http = new PhaseHttp(application);
            var loggedIn = http.as("phase01_a").json("POST", "/session", Map.of(
                    "username", "phase01_a", "password", "phase02-isolated-test"));
            assertEquals(200, loggedIn.status());
            var actor = application.getBean(UserSessionService.class)
                    .fromCookie(loggedIn.cookie().split("=", 2)[1]).orElseThrow().session().actor();
            var user = http.as("phase01_a");
            var created = user.json("POST", "/todos", Map.of("title", "恢复原待办", "description", "原内容"));
            var path = "/todos/" + created.text("/id");
            var completed = state(user, path, created, "COMPLETE");
            var deleted = user.json("DELETE", path + "?revision=" + completed.text("/revision"), null);
            assertEquals(200, deleted.status());
            assertEquals(created.text("/id"), deleted.text("/target/id"));
            assertEquals(404, user.json("GET", path, null).status());
            var recycle = application.getBean("todoRecycleHandler", OwnedRecycle.class);
            var item = recycle.list(actor, new ListFilter(List.of(ResourceType.TODO), 25, null)).items().get(0);
            assertEquals(deleted.text("/recycleItemId"), item.id());
            assertEquals(deleted.text("/recycleRevision"), item.revision().decimal());
            var restored = recycle.restore(actor, new RecycleKey(ResourceType.TODO, item.id()), item.revision());
            assertEquals(PosId.parse(created.text("/id")), restored.target().id());
            var reread = user.json("GET", path, null);
            assertEquals(200, reread.status());
            assertEquals("恢复原待办", reread.text("/title"));
            assertEquals("原内容", reread.text("/description"));
            assertEquals("COMPLETED", reread.text("/status"));
            assertEquals(restored.revision().decimal(), reread.text("/revision"));
            assertNotEquals(item.revision().decimal(), reread.text("/revision"));
        }
    }

    private static PhaseHttp.Reply state(PhaseHttp.UserClient user, String path, PhaseHttp.Reply current,
                                         String action) throws Exception {
        return user.json("POST", path + "/state", Map.of("revision", current.text("/revision"), "action", action));
    }

    @Test
    void rollsBackOnScheduleFailure() throws Exception {
        try (var application = start(TodoScheduleFixture.class)) {
            var user = login(new PhaseHttp(application), "phase01_a");
            var created = user.json("POST", "/todos", Map.of("title", "提醒失败回滚", "deadline",
                    Map.of("type", "DATE", "date", "2026-11-29")));
            assertEquals(201, created.status());
            var path = "/todos/" + created.text("/id");
            application.getBean(TodoScheduleFixture.RecordingWriter.class).failNextWrite();
            assertEquals(503, state(user, path, created, "COMPLETE").status());
            var reread = user.json("GET", path, null);
            assertEquals(200, reread.status());
            assertEquals("OPEN", reread.text("/status"));
            assertEquals(created.text("/revision"), reread.text("/revision"));
        }
    }

    @Test
    void restoresOnlyFutureReminders() throws Exception {
        try (var application = start(TodoScheduleFixture.class)) {
            var http = new PhaseHttp(application);
            var loggedIn = http.as("phase01_a").json("POST", "/session", Map.of(
                    "username", "phase01_a", "password", "phase02-isolated-test"));
            assertEquals(200, loggedIn.status());
            var actor = application.getBean(UserSessionService.class)
                    .fromCookie(loggedIn.cookie().split("=", 2)[1]).orElseThrow().session().actor();
            var user = http.as("phase01_a");
            var writer = application.getBean(TodoScheduleFixture.RecordingWriter.class);
            var clock = application.getBean(PhaseClock.class);
            var due = Instant.parse("2026-11-29T09:00:00Z");
            var overdue = Instant.parse("2026-11-30T01:00:00Z");
            var created = user.json("POST", "/todos", Map.of("title", "只恢复未来提醒", "deadline",
                    Map.of("type", "DATE", "date", "2026-11-29")));
            assertEquals(201, created.status());
            var id = PosId.parse(created.text("/id"));
            var target = new ReminderTarget(new Ref(ResourceType.TODO, id), Optional.empty());
            var path = "/todos/" + id.decimal();
            var initial = writer.lastPlan(target);
            assertEquals(List.of(due, overdue), initial.stream().map(ScheduleIntent::dueAt).toList());
            var cycle = initial.get(0).cycle();
            var completed = state(user, path, created, "COMPLETE");
            assertEquals(200, completed.status());
            assertTrue(writer.lastPlan(target).isEmpty());
            clock.set(due.plusSeconds(3600));
            var reopened = state(user, path, completed, "REOPEN");
            assertEquals(200, reopened.status());
            assertEquals(List.of(new ScheduleIntent("TODO_OVERDUE", cycle, overdue)), writer.lastPlan(target));
            var deleted = user.json("DELETE", path + "?revision=" + reopened.text("/revision"), null);
            assertEquals(200, deleted.status());
            assertTrue(writer.lastPlan(target).isEmpty());
            var recycle = application.getBean("todoRecycleHandler", OwnedRecycle.class);
            var restored = recycle.restore(actor, new RecycleKey(ResourceType.TODO, deleted.text("/recycleItemId")),
                    PosId.parse(deleted.text("/recycleRevision")));
            assertEquals(List.of(new ScheduleIntent("TODO_OVERDUE", cycle, overdue)), writer.lastPlan(target));

            var resume = due.plusSeconds(7200);
            var paused = user.json("PATCH", path, Map.of("revision", restored.revision().decimal(),
                    "reminder", Map.of("mode", "PAUSED", "resumeAt", resume.toString())));
            assertEquals(200, paused.status());
            assertEquals("PAUSED", paused.text("/effectiveReminderMode"));
            clock.set(resume);
            var elapsed = user.json("GET", path, null);
            assertEquals("ENABLED", elapsed.text("/effectiveReminderMode"));
            assertEquals(paused.text("/revision"), elapsed.text("/revision"));
            var closed = user.json("PATCH", path, Map.of("revision", elapsed.text("/revision"),
                    "reminder", Map.of("mode", "CLOSED")));
            assertEquals("CLOSED", closed.text("/effectiveReminderMode"));
            assertTrue(writer.lastPlan(target).isEmpty());
            clock.set(resume.plusSeconds(60));
            assertEquals("CLOSED", user.json("GET", path, null).text("/effectiveReminderMode"));
            var enabled = user.json("PATCH", path, Map.of("revision", closed.text("/revision"),
                    "reminder", Map.of("mode", "ENABLED")));
            assertEquals("ENABLED", enabled.text("/effectiveReminderMode"));
            assertEquals(List.of(new ScheduleIntent("TODO_OVERDUE", cycle, overdue)), writer.lastPlan(target));
        }
    }
}
