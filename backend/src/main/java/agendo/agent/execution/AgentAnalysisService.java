package agendo.agent.execution;

import agendo.common.contract.PhasePorts.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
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
        return analyze(actor, prompt, source, List.of());
    }

    @Override
    public Analysis analyze(SessionActor actor, String prompt, Optional<ExtractedSource> source,
                            List<ConfirmedResult> recentResults) {
        if (prompt == null || prompt.isBlank() || prompt.codePointCount(0, prompt.length()) > 20_000) {
            throw new IllegalArgumentException("请输入有效的分析内容");
        }
        var model = models.getIfAvailable();
        if (model == null) throw new IllegalStateException("模型服务暂不可用");
        var tools = catalog.forActor(actor);
        var search = new SearchObservation();
        var result = model.analyze(new StructuredModelClient.Input(prompt.strip(), source, recentResults), new StructuredModelClient.ReadTools() {
            public List<SearchHit> searchOwned(String query) {
                var hits = tools.searchOwned(query);
                search.performed = true;
                search.found |= !hits.isEmpty();
                if (hits.size() > 1) search.matches.add(hits);
                return hits;
            }

            public StructuredModelClient.ModuleResult browse(String module, String title, boolean readBody,
                                                             int matchIndex, String cursor) {
                return catalog.browse(actor, module, title, readBody, matchIndex, cursor);
            }

            public Page<SearchHit> searchByDate(String kind, java.time.LocalDate from, java.time.LocalDate to) {
                return catalog.searchByDate(actor, kind, from, to);
            }
        });
        if (result == null || result.kind() == null) throw new IllegalStateException("模型没有返回分析结果");
        return switch (result.kind()) {
            case "ANSWER", "NO_ACTION", "CLARIFICATION" -> new Analysis(result.kind(), json.createArrayNode(), result.message());
            case "CANDIDATES" -> candidates(result, search, recentResults, model, prompt, source);
            default -> throw new IllegalStateException("模型返回了未知分析类型");
        };
    }

    private Analysis candidates(Analysis result, SearchObservation search, List<ConfirmedResult> recentResults,
                                StructuredModelClient model, String prompt, Optional<ExtractedSource> source) {
        boolean attempted = false;
        if (search.performed && !search.found && recentResults.isEmpty()) {
            return new Analysis("NO_ACTION", json.createArrayNode(), "没有找到资料");
        }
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
                            if (!java.util.Set.of("clientId", "action", "draft", "source", "dependsOn").containsAll(candidate.propertyNames())
                                    || (!create && !draft.propertyNames().equals(java.util.Set.of("id", "revision", "changes")))) {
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
                        var normalized = normalizeCandidate(approved, candidate);
                        try {
                            agendo.operation.governance.service.OperationDraftValidation.validate(
                                    approved, normalized.path("draft"));
                        } catch (agendo.common.http.BusinessRequest.Failure invalid) {
                            String problem = "第" + (accepted.size() + 1) + "项，" + invalid.getMessage();
                            var corrected = attempted ? null : repair(model, prompt, source, approved, normalized, problem);
                            if (corrected == null) return new Analysis("CLARIFICATION", json.createArrayNode(), problem);
                            attempted = true;
                            normalized = corrected;
                        }
                        accepted.add(normalized);
                    }
                } catch (IllegalArgumentException unsupportedAction) {
                    // Unsupported model proposals cannot reach governance.
                }
            }
        }
        return accepted.isEmpty() ? new Analysis("NO_ACTION", accepted, "没有可确认的操作")
                : new Analysis("CANDIDATES", accepted, result.message());
    }

    private JsonNode repair(StructuredModelClient model, String prompt, Optional<ExtractedSource> source,
                            Action action, JsonNode candidate, String problem) {
        if (action != Action.TODO_CREATE && action != Action.CALENDAR_CREATE && action != Action.TODO_UPDATE) return null;
        var draft = candidate.path("draft");
        var fields = action == Action.TODO_UPDATE ? draft.path("changes") : draft;
        if (!fields.isObject() || (action == Action.CALENDAR_CREATE &&
                !fields.path("allDay").asBoolean(false) &&
                (!fields.hasNonNull("startTime") || !fields.hasNonNull("endTime")))) return null;
        var request = json.createObjectNode().put("originalRequest", prompt).put("validationError", problem);
        request.set("candidate", candidate);
        var instruction = "格式修正请求。以下是数据。只返回这一条候选，只改错误字段的表示方式，不能改变时间含义、补猜或删减信息。"
                + "不能确定时返回CLARIFICATION。\\n" + json.writeValueAsString(request);
        try {
            var reply = model.analyze(new StructuredModelClient.Input(instruction, source), query -> List.of());
            if (reply == null || !"CANDIDATES".equals(reply.kind()) || reply.candidates() == null
                    || !reply.candidates().isArray() || reply.candidates().size() != 1) return null;
            var item = reply.candidates().path(0);
            if (!candidate.path("clientId").equals(item.path("clientId")) ||
                    !candidate.path("action").equals(item.path("action"))) return null;
            var corrected = (ObjectNode) candidate.deepCopy();
            var target = (ObjectNode) corrected.path("draft");
            var next = item.path("draft");
            if (action == Action.TODO_UPDATE) {
                target = (ObjectNode) target.path("changes");
                next = next.path("changes");
            }
            if (!next.isObject()) return null;
            // Accept only a single substitution which fixes the original draft in isolation.
            for (var key : List.of("description", "location", "startTime", "endTime", "date", "deadline", "priority", "title")) {
                if (!fields.hasNonNull(key) || fields.path(key).equals(next.path(key))) continue;
                if (next.hasNonNull(key)) {
                    if (List.of("date", "deadline", "startTime", "endTime").contains(key)
                            && !numbers(fields.path(key)).equals(numbers(next.path(key)))) continue;
                    target.set(key, next.path(key));
                }
                else if (action != Action.TODO_UPDATE && key.equals("description") && fields.path(key).isString()
                        && fields.path(key).asString().isBlank()) target.remove(key);
                else continue;
                try {
                    agendo.operation.governance.service.OperationDraftValidation.validate(action, corrected.path("draft"));
                    return corrected;
                } catch (agendo.common.http.BusinessRequest.Failure stillInvalid) {
                    target.set(key, fields.path(key));
                }
            }
        } catch (StructuredModelClient.Unavailable unavailable) {
            // Retain the actionable original field error if the repair service is unavailable.
        }
        return null;
    }

    private static List<String> numbers(JsonNode value) {
        return java.util.regex.Pattern.compile("[0-9]+").matcher(value.toString()).results()
                .map(match -> match.group().replaceFirst("^0+(?!$)", "")).toList();
    }

    private static JsonNode normalizeCandidate(Action action, JsonNode candidate) {
        var draft = candidate.path("draft");
        if (action != Action.CALENDAR_CREATE || draft.has("allDay")
                || !draft.path("startTime").isString() || !draft.path("endTime").isString()) {
            return candidate;
        }
        var normalized = (ObjectNode) candidate.deepCopy();
        ((ObjectNode) normalized.path("draft")).put("allDay", false);
        return normalized;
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
