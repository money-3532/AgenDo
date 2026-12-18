package agendo.agent.execution;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class FollowupTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final SessionActor actor = new SessionActor(PosId.parse("1"), UUID.randomUUID());

    private AgentAnalysisService service(StructuredModelClient model) {
        var beans = new StaticListableBeanFactory();
        beans.addBean("model", model);
        var catalog = new AgentToolCatalog(List.of(), null) {
            @Override StructuredModelClient.ReadTools forActor(SessionActor actor) {
                return query -> java.util.stream.IntStream.rangeClosed(1,7).mapToObj(i ->
                        new SearchHit(new Ref(ResourceType.TODO, PosId.parse(""+i)), "科目"+i+"作业", null,null)).toList();
            }
        };
        return new AgentAnalysisService(beans.getBeanProvider(StructuredModelClient.class),catalog,json);
    }

    @Test void batchAndFollowupsPreserveModelOutput() {
        var history = json.createArrayNode();
        for (String text : List.of("把未完成的作业待办全部调到下下周一","全部","全部都要调整","全部选择","确认","5号那条。")) {
            var plan = json.createArrayNode();
            var api = service((input, tools) -> {
                assertEquals(text,input.prompt());
                assertEquals(history,input.history());
                for (var hit : tools.searchOwned("作业")) {
                    var id = hit.ref().id().decimal();
                    var draft = plan.addObject().put("clientId","todo-"+id).put("action","TODO_UPDATE").putObject("draft");
                    draft.put("id",id).put("revision","3").putObject("changes").putObject("deadline")
                            .put("type","DATE").put("date","2026-12-28");
                }
                return new Analysis("CANDIDATES",plan,"已找到七项，请预览。");
            });
            var result = api.analyze(actor,text,Optional.empty(), List.of(),history);
            assertEquals("已找到七项，请预览。",result.message());
            assertEquals(7,result.candidates().size());
            assertEquals(plan,result.candidates());
            history.addObject().put("role","user").put("text",text);
            history.addObject().put("role","assistant").put("text","请选择");
        }
    }

    @Test void answerSurvivesMultipleHits() {
        var api = service((input,tools) -> {
            tools.searchOwned("作业");
            return new Analysis("ANSWER",json.createArrayNode(),"可以查看当前状态。");
        });
        assertEquals("可以查看当前状态。",api.analyze(actor,"你无法操作这几个待办吗",Optional.empty()).message());
    }

    @Test void preservesExistingRelationTarget() {
        var items = json.createArrayNode();
        items.addObject().put("action","TODO_CREATE").put("clientId","a").putObject("draft").put("title","备课");
        items.addObject().put("action","NOTE_CREATE").put("clientId","b").putObject("draft").put("title","讲义")
                .putArray("body").addObject().put("type","PARAGRAPH").putArray("runs").addObject().put("text","内容");
        var link = items.addObject().put("action","RELATION_CREATE").put("clientId","c").putObject("draft");
        link.putObject("left").put("type","TODO").put("id","100");
        link.putObject("right").put("fromStep","b").put("output","target");
        var api = service((input,tools) -> new Analysis("CANDIDATES",items,"关联指定的待办"));
        var result = api.analyze(actor,"建待办备课和备忘录讲义，关联第一个备课", Optional.empty());
        assertEquals("100",result.candidates().at("/2/draft/left/id").asString());
    }

    @Test void attachmentUsesModelPlanAndCurrentUpload() {
        var upload = UUID.randomUUID();
        var source = Optional.of(new ExtractedSource(List.of(),upload));
        var api = service((input,tools) -> {
            var items = json.createArrayNode();
            items.addObject().put("action","ASSET_SAVE").put("clientId","file").putObject("draft").put("inLibrary",false);
            var link = items.addObject().put("action","RELATION_CREATE").put("clientId","link").putObject("draft");
            link.putObject("left").put("type","CALENDAR_EVENT").put("id","8");
            link.putObject("right").put("fromStep","file").put("output","target");
            return new Analysis("CANDIDATES",items,"保存并关联");
        });
        var result = api.analyze(actor,"把这个临时文件关联到概率论复习",source);
        assertEquals("保存并关联",result.message());
        assertEquals(upload.toString(),result.candidates().at("/0/draft/uploadId").asString());
        assertEquals("file",result.candidates().at("/1/dependsOn/0").asString());
    }
}
