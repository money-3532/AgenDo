package agendo.agent;

import agendo.agent.execution.AgentAnalysisService;
import agendo.agent.execution.AgentToolCatalog;
import agendo.agent.execution.StructuredModelClient;
import agendo.common.contract.PhasePorts.Analysis;
import agendo.common.contract.PhasePorts.OwnedSearch;
import agendo.common.contract.PhasePorts.Page;
import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PhasePorts.SearchHit;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.Todo;
import agendo.common.contract.PhasePorts.TypedProvider;
import agendo.common.contract.PosId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentBatchSelectionTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final SessionActor actor = new SessionActor(PosId.parse("1"), UUID.randomUUID());

    @Test
    void allowsEveryMatchedTodoWhenTheRequestSaysAll() {
        var result = service(true).analyze(actor, "把未完成的作业待办全部调到下周一", Optional.empty());

        assertEquals("CANDIDATES", result.kind());
        assertEquals(2, result.candidates().size());
        assertEquals("11", result.candidates().at("/0/draft/id").asString());
        assertEquals("12", result.candidates().at("/1/draft/id").asString());
    }

    @Test
    void doesNotSilentlyUpdateOnlyTheFirstTodoWithoutAllIntent() {
        var result = service(false).analyze(actor, "把未完成的作业待办调到下周一", Optional.empty());

        assertEquals("CLARIFICATION", result.kind());
        assertTrue(result.message().contains("完成数学的作业"));
        assertTrue(result.message().contains("完成英语的作业"));
        assertTrue(result.message().contains("回复“全部”"));
    }

    @Test
    void acceptsAllAfterTheUserRepliesAllToTheClarification() {
        var result = service(true).analyze(actor,
                "把未完成的作业待办调到下周一\n补充：全部", Optional.empty());

        assertEquals("CANDIDATES", result.kind());
        assertEquals(2, result.candidates().size());
    }

    @Test
    void confirmationAlsoAllowsAllCanonicalCandidatesWithoutStoredSelection() {
        var result = service(true).analyze(actor,
                "把未完成的作业待办调到下周一\n补充：确认", Optional.empty());

        assertEquals("CANDIDATES", result.kind());
        assertEquals(2, result.candidates().size());
    }

    @Test
    void allIntentExpandsMissingCandidatesInsteadOfAskingAgain() {
        var result = service(false).analyze(actor, "把未完成的作业待办全部调到下周一", Optional.empty());

        assertEquals("CANDIDATES", result.kind());
        assertEquals(2, result.candidates().size());
        assertEquals("11", result.candidates().at("/0/draft/id").asString());
        assertEquals("12", result.candidates().at("/1/draft/id").asString());
    }

    @Test
    void unfinishedFilterKeepsOnlyOpenTodosWhenExpandingTheBatch() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("model", (StructuredModelClient) (input, tools) -> {
            tools.searchOwned("作业");
            return new Analysis("CANDIDATES", updates("11", "12", "13"), null);
        });
        var owned = new TypedProvider<OwnedSearch>(ResourceType.TODO, (owner, filter) ->
                new Page<>(List.of(
                        todo("11", "完成数学的作业", "OPEN"),
                        todo("12", "完成英语的作业", "COMPLETED"),
                        todo("13", "完成语文的作业", "OPEN")
                ), null));
        var service = new AgentAnalysisService(beans.getBeanProvider(StructuredModelClient.class),
                new AgentToolCatalog(List.of(owned), null), json);

        var result = service.analyze(actor, "把未完成的作业待办全部调到下周一", Optional.empty());

        assertEquals("CANDIDATES", result.kind());
        assertEquals(2, result.candidates().size());
        assertEquals("11", result.candidates().at("/0/draft/id").asString());
        assertEquals("13", result.candidates().at("/1/draft/id").asString());
    }

    @Test
    void dateSearchMatchesAlsoExpandIntoOneCandidatePerTodo() {
        var calls = new AtomicInteger();
        var beans = new StaticListableBeanFactory();
        beans.addBean("model", (StructuredModelClient) (input, tools) -> {
            calls.incrementAndGet();
            tools.searchByDate("TODO", java.time.LocalDate.parse("2026-12-21"), java.time.LocalDate.parse("2026-12-27"));
            return new Analysis("CANDIDATES", updates("11"), null);
        });
        var owned = new TypedProvider<OwnedSearch>(ResourceType.TODO, (owner, filter) ->
                new Page<>(List.of(todo("11", "完成数学的作业"), todo("12", "完成英语的作业")), null));
        var service = new AgentAnalysisService(beans.getBeanProvider(StructuredModelClient.class),
                new AgentToolCatalog(List.of(owned), null), json);

        var result = service.analyze(actor, "把未完成的作业待办全部调到下周一", Optional.empty());

        assertEquals("CANDIDATES", result.kind());
        assertEquals(2, result.candidates().size());
        assertEquals(1, calls.get());
    }

    @Test
    void confirmationExecutesThePendingSelectionWithoutCallingTheModelAgain() {
        var calls = new AtomicInteger();
        var service = service(false, calls);
        var interaction = UUID.randomUUID();
        var original = "把未完成的作业待办调到下周一";

        var question = service.analyze(actor, interaction, original, Optional.empty(), List.of());
        assertEquals("CLARIFICATION", question.kind());
        assertEquals(1, calls.get());

        var confirmed = service.analyze(actor, interaction, original + "\n补充：确认",
                Optional.empty(), List.of());
        assertEquals("CANDIDATES", confirmed.kind());
        assertEquals(2, confirmed.candidates().size());
        assertEquals("11", confirmed.candidates().at("/0/draft/id").asString());
        assertEquals("12", confirmed.candidates().at("/1/draft/id").asString());
        assertEquals(1, calls.get());
    }

    @Test
    void allAndRecentReferenceRepliesResolveTheSamePendingSelection() {
        for (var reply : List.of("全部选择", "刚刚说的那几个待办")) {
            var calls = new AtomicInteger();
            var service = service(false, calls);
            var interaction = UUID.randomUUID();
            var original = "把未完成的作业待办调到下周一";
            service.analyze(actor, interaction, original, Optional.empty(), List.of());

            var resolved = service.analyze(actor, interaction, original + "\n补充：" + reply,
                    Optional.empty(), List.of());
            assertEquals("CANDIDATES", resolved.kind(), reply);
            assertEquals(2, resolved.candidates().size(), reply);
            assertEquals(1, calls.get(), reply);
        }
    }

    @Test
    void ordinalAndTitleRepliesSelectOnlyOneMatchedTodo() {
        for (var reply : List.of("第1个", "选完成数学的作业")) {
            var calls = new AtomicInteger();
            var service = service(false, calls);
            var interaction = UUID.randomUUID();
            var original = "把未完成的作业待办调到下周一";
            service.analyze(actor, interaction, original, Optional.empty(), List.of());

            var resolved = service.analyze(actor, interaction, original + "\n补充：" + reply,
                    Optional.empty(), List.of());
            assertEquals("CANDIDATES", resolved.kind(), reply);
            assertEquals(1, resolved.candidates().size(), reply);
            assertEquals("11", resolved.candidates().at("/0/draft/id").asString(), reply);
            assertEquals(1, calls.get(), reply);
        }
    }

    @Test
    void cancellingEndsThePendingSelectionWithoutCallingTheModelAgain() {
        var calls = new AtomicInteger();
        var service = service(false, calls);
        var interaction = UUID.randomUUID();
        var original = "把未完成的作业待办调到下周一";
        service.analyze(actor, interaction, original, Optional.empty(), List.of());

        var cancelled = service.analyze(actor, interaction, original + "\n补充：取消",
                Optional.empty(), List.of());
        assertEquals("NO_ACTION", cancelled.kind());
        assertEquals(1, calls.get());
    }

    @Test
    void aNewInstructionIsNotSwallowedByThePendingSelection() {
        var calls = new AtomicInteger();
        var service = service(false, calls);
        var interaction = UUID.randomUUID();
        var original = "把未完成的作业待办调到下周一";
        service.analyze(actor, interaction, original, Optional.empty(), List.of());

        var fresh = service.analyze(actor, interaction,
                original + "\n补充：所有未完成的作业待办都调整到下周一", Optional.empty(), List.of());
        assertEquals("CANDIDATES", fresh.kind());
        assertEquals(2, calls.get());
    }

    /**
     * A model that receives “全部” emits one update per matched TODO. The read tool always returns
     * the same two TODO matches, so the service can prove that every match has a candidate.
     */
    private AgentAnalysisService service(boolean modelExpandsAll) {
        return service(modelExpandsAll, new AtomicInteger());
    }

    private AgentAnalysisService service(boolean modelExpandsAll, AtomicInteger calls) {
        var beans = new StaticListableBeanFactory();
        beans.addBean("model", (StructuredModelClient) (input, tools) -> {
            calls.incrementAndGet();
            tools.searchOwned("作业");
            var ids = modelExpandsAll && (input.prompt().contains("全部") || input.prompt().contains("确认"))
                    ? new String[]{"11", "12"} : new String[]{"11"};
            return new Analysis("CANDIDATES", updates(ids), null);
        });
        var owned = new TypedProvider<OwnedSearch>(ResourceType.TODO, (owner, filter) ->
                new Page<>(List.of(
                        todo("11", "完成数学的作业"),
                        todo("12", "完成英语的作业")
                ), null));
        return new AgentAnalysisService(beans.getBeanProvider(StructuredModelClient.class),
                new AgentToolCatalog(List.of(owned), null), json);
    }

    private static SearchHit todo(String id, String title) {
        return todo(id, title, "OPEN");
    }

    private static SearchHit todo(String id, String title, String status) {
        var todo = new Todo(PosId.parse(id), PosId.parse("1"), title, null, null, "NORMAL",
                null, "NONE", status, status);
        return new SearchHit(new Ref(ResourceType.TODO, PosId.parse(id)), title, null, null, todo);
    }

    private ArrayNode updates(String... ids) {
        var candidates = json.createArrayNode();
        for (var id : ids) {
            var draft = candidates.addObject()
                    .put("clientId", "todo-" + id)
                    .put("action", "TODO_UPDATE")
                    .putObject("draft")
                    .put("id", id)
                    .put("revision", "1");
            draft.putObject("changes").putObject("deadline")
                    .put("type", "DATE").put("date", "2099-12-21");
        }
        return candidates;
    }
}
