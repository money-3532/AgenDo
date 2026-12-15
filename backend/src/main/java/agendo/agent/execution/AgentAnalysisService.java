package agendo.agent.execution;

import agendo.common.contract.PhasePorts.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
public class AgentAnalysisService implements AgentAnalysisApi {
    private final ObjectProvider<StructuredModelClient> models;
    private final AgentToolCatalog catalog;
    private final JsonMapper json;

    public AgentAnalysisService(ObjectProvider<StructuredModelClient> models, AgentToolCatalog catalog, JsonMapper json) {
        this.models = models;
        this.catalog = catalog;
        this.json = json;
    }

    @Override
    public Analysis analyze(SessionActor actor, String prompt, Optional<ExtractedSource> source) {
        if (prompt == null || prompt.isBlank() || prompt.codePointCount(0, prompt.length()) > 20_000) {
            throw new IllegalArgumentException("请输入有效的分析内容");
        }
        var model = models.getIfAvailable();
        if (model == null) throw new IllegalStateException("模型服务暂不可用");
        var tools = catalog.forActor(actor);
        var search = new SearchObservation();
        var result = model.analyze(new StructuredModelClient.Input(prompt.strip(), source), query -> {
            var hits = tools.searchOwned(query);
            search.performed = true;
            search.found |= !hits.isEmpty();
            if (hits.size() > 1) search.matches.add(hits);
            return hits;
        });
        if (result == null || result.kind() == null) throw new IllegalStateException("模型没有返回分析结果");
        return switch (result.kind()) {
            case "NO_ACTION", "CLARIFICATION" -> new Analysis(result.kind(), json.createArrayNode(), result.message());
            case "CANDIDATES" -> candidates(result, search);
            default -> throw new IllegalStateException("模型返回了未知分析类型");
        };
    }

    private Analysis candidates(Analysis result, SearchObservation search) {
        if (search.performed && !search.found) return new Analysis("NO_ACTION", json.createArrayNode(), "没有找到资料");
        var accepted = json.createArrayNode();
        if (result.candidates() != null && result.candidates().isArray()) {
            for (var candidate : result.candidates()) {
                var action = candidate.path("action");
                try {
                    if (action.isString() && candidate.path("draft").isObject()
                            && candidate.path("clientId").isString()) {
                        var approved = Action.valueOf(action.asString());
                        if (approved == Action.TODO_CREATE || approved == Action.TODO_UPDATE) {
                            var draft = candidate.path("draft");
                            boolean create = approved == Action.TODO_CREATE;
                            try {
                                if (!java.util.Set.of("clientId", "action", "draft", "source").containsAll(candidate.propertyNames())
                                        || (!create && !draft.propertyNames().equals(java.util.Set.of("id", "revision", "changes")))) {
                                    return invalidTodo();
                                }
                                agendo.todo.api.TodoDraft.validate(create ? draft : draft.path("changes"), create);
                            } catch (agendo.todo.api.TodoModuleApi.Failure invalid) {
                                return invalidTodo();
                            }
                        }
                        var alternatives = search.alternatives(approved, candidate.path("draft").path("id").asString());
                        if (!alternatives.isEmpty()) {
                            String choices = alternatives.stream()
                                    .map(hit -> hit.title() + "（" + hit.summary() + "）")
                                    .collect(Collectors.joining("、"));
                            return new Analysis("CLARIFICATION", json.createArrayNode(),
                                    "找到多个匹配资料，请选择：" + choices);
                        }
                        accepted.add(candidate);
                    }
                } catch (IllegalArgumentException unsupportedAction) {
                    // Unsupported model proposals cannot reach governance.
                }
            }
        }
        return accepted.isEmpty() ? new Analysis("NO_ACTION", accepted, "没有可确认的操作")
                : new Analysis("CANDIDATES", accepted, result.message());
    }

    private Analysis invalidTodo() {
        return new Analysis("CLARIFICATION", json.createArrayNode(), "待办信息不完整，请核对标题、截止时间和说明后重新分析。");
    }

    private static final class SearchObservation {
        private boolean performed;
        private boolean found;
        private final List<List<SearchHit>> matches = new ArrayList<>();

        private List<SearchHit> alternatives(Action action, String id) {
            var type = switch (action) {
                case ASSET_UPDATE -> ResourceType.ASSET;
                case NOTE_UPDATE, NOTE_DELETE -> ResourceType.NOTE;
                case TODO_UPDATE, TODO_DELETE, TODO_SET_STATE -> ResourceType.TODO;
                case CALENDAR_UPDATE, CALENDAR_DELETE -> ResourceType.CALENDAR_EVENT;
                default -> null;
            };
            if (type == null || id.isEmpty()) return List.of();
            for (var group : matches) {
                var sameType = group.stream().filter(hit -> hit.ref().type() == type).toList();
                if (sameType.size() > 1 && sameType.stream().anyMatch(hit -> hit.ref().id().decimal().equals(id))) {
                    return sameType;
                }
            }
            return List.of();
        }
    }
}
