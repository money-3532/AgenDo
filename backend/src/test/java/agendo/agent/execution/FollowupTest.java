package agendo.agent.execution;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class FollowupTest {
    private final JsonMapper json = JsonMapper.builder().build();

    private SearchHit todo(String id, String date) {
        var ref = new Ref(ResourceType.TODO, PosId.parse(id));
        var deadline = json.createObjectNode().put("date", date);
        var item = new Todo(ref.id(), PosId.parse("1"), "交周报", null, deadline, "NORMAL", null, "CLOSED", "OPEN", "OPEN");
        return new SearchHit(ref, item.title(), null, null, item);
    }

    @Test
    void onlyAcceptsUniqueDateAndMatchingId() {
        var first = todo("1", "2027-03-05");
        var pair = List.of(first, todo("2", "2027-03-12"));
        assertTrue(AgentAnalysisService.matchesSelection(pair, "2", "删12号那条。"));
        assertTrue(AgentAnalysisService.matchesSelection(pair, "1", "5号那条。"));
        assertFalse(AgentAnalysisService.matchesSelection(pair, "1", "删12号那条。"));
        assertFalse(AgentAnalysisService.matchesSelection(List.of(first, todo("3", "2027-04-05")), "1", "5号那条。"));
    }

    @Test
    void pairsNewObjectsInsteadOfOldNamesakes() {
        var steps = json.createArrayNode();
        steps.addObject().put("action","NOTE_CREATE").put("clientId","n").putObject("draft").put("title","讲义");
        steps.addObject().put("action","TODO_CREATE").put("clientId","t").putObject("draft").put("title","备课");
        var link = json.createObjectNode();
        link.putObject("draft").putObject("left").put("id","100");
        AgentAnalysisService.bindNewPair("建备忘录讲义和待办备课，关联已有待办",steps,link);
        assertEquals("100",link.at("/draft/left/id").asString());
        AgentAnalysisService.bindNewPair("建备忘录讲义和待办备课并关联",steps,link);
        assertEquals("n",link.at("/draft/left/fromStep").asString());
        assertEquals("t",link.at("/draft/right/fromStep").asString());
    }

    @Test
    void attachmentKeepsRelationOnDirectRequestAndSaveConfirmation() {
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("model", (StructuredModelClient) (input, tools) -> fail("附件目标明确时应直接生成计划"));
        var catalog = new AgentToolCatalog(List.of(), null) {
            @Override StructuredModelClient.ReadTools forActor(SessionActor actor) {
                return title -> List.of(new SearchHit(new Ref(ResourceType.CALENDAR_EVENT, PosId.parse("8")),
                        "概率论复习", null, null, null));
            }
        };
        var service = new AgentAnalysisService(beans.getBeanProvider(StructuredModelClient.class), catalog, json);
        var source = java.util.Optional.of(new ExtractedSource(List.of(), java.util.UUID.randomUUID()));
        var actor = new SessionActor(PosId.parse("1"), java.util.UUID.randomUUID());
        String request = "把这个临时文件关联到概率论复习";
        var history = json.createArrayNode();
        history.addObject().put("role","user").put("text", request);
        history.addObject().put("role","assistant").put("text","请确认保存到资料库吗？");
        for (boolean confirmed : List.of(false, true)) {
            var items = service.analyze(actor, confirmed ? "确认" : request, source, List.of(),
                    confirmed ? history : null).candidates();
            assertEquals(2, items.size());
            assertEquals(confirmed, items.at("/0/draft/inLibrary").asBoolean());
            assertEquals("8", items.at("/1/draft/left/id").asString());
            assertEquals("file", items.at("/1/dependsOn/0").asString());
        }
    }

    @Test
    void carriesPendingRequestOnly() {
        var history = json.createArrayNode();
        history.addObject().put("role", "user").put("text", "买纸，14点开会");
        history.addObject().put("role", "assistant").put("text", "请补充会议时长");
        assertTrue(AgentAnalysisService.contextualRequest("开一小时。", history).contains("买纸，14点开会"));
        assertEquals("查日程", AgentAnalysisService.contextualRequest("查日程", history));
        assertEquals("开一小时。", AgentAnalysisService.contextualRequest("开一小时。", null));
    }
}
