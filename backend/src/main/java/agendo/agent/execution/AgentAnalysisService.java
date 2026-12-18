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
        return analyze(actor, prompt, source, recentResults, null);
    }

    @Override
    public Analysis analyze(SessionActor actor, String prompt, Optional<ExtractedSource> source,
                            List<ConfirmedResult> recentResults, JsonNode history) {
        if (prompt == null || prompt.isBlank() || prompt.codePointCount(0, prompt.length()) > 20_000) {
            throw new IllegalArgumentException("请输入有效的分析内容");
        }
        var model = models.getIfAvailable();
        if (model == null) throw new IllegalStateException("模型服务暂不可用");
        var tools = catalog.forActor(actor);
        var search = new SearchObservation();
        var reader = new StructuredModelClient.ReadTools() {
            public List<SearchHit> mentionedTodos() {
                return catalog.mentionedTodos(actor, prompt, history);
            }
            public List<SearchHit> searchOwned(String query) {
                var hits = tools.searchOwned(query);
                search.matches.add(hits);
                return hits;
            }

            public StructuredModelClient.ModuleResult browse(String module, String title, boolean readBody,
                                                             int matchIndex, String cursor) {
                return catalog.browse(actor, module, title, readBody, matchIndex, cursor);
            }

            public Page<SearchHit> searchByDate(String kind, java.time.LocalDate from, java.time.LocalDate to) {
                var page = catalog.searchByDate(actor, kind, from, to);
                search.byDate.addAll(page.items());
                return page;
            }
        };
        var result = model.analyze(new StructuredModelClient.Input(prompt, source, recentResults, history), reader);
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
                        String targetId = candidate.path("draft").path("id").asString("");
                        if ((approved == Action.CALENDAR_UPDATE || approved == Action.CALENDAR_DELETE)
                                && search.isSeries(targetId)) {
                            return new Analysis("CLARIFICATION", json.createArrayNode(),
                                    "这是重复日程，请确认要处理哪一天，以及仅本次、本次及以后还是整个系列。");
                        }
                        var normalized = normalizeCandidate(approved, candidate);
                        if (approved == Action.ASSET_SAVE) {
                            var upload = source.map(ExtractedSource::uploadId);
                            if (upload.isEmpty()) {
                                return new Analysis("CLARIFICATION", json.createArrayNode(), "请先添加要保存的文件。");
                            }
                            var file = (ObjectNode) normalized.path("draft");
                            file.put("uploadId", upload.get().toString());
                            if (!file.has("inLibrary")) file.put("inLibrary", false);
                        }
                        try {
                            agendo.operation.governance.service.OperationDraftValidation.validate(
                                    approved, normalized.path("draft"));
                        } catch (agendo.common.http.BusinessRequest.Failure invalid) {
                            if (approved == Action.ASSET_UPDATE && !candidate.path("draft").has("revision")) {
                                var choices = search.alternatives(approved, targetId);
                                if (!choices.isEmpty()) return new Analysis("CLARIFICATION", json.createArrayNode(),
                                        "请指定资料：" + choices.stream().map(h -> h.title() + "（" + choiceLabel(h) + "）").collect(Collectors.joining("、")));
                            }
                            String problem = "第" + (accepted.size() + 1) + "项，" + invalid.getMessage();
                            var corrected = attempted ? null : repair(model, prompt, source, approved, normalized, problem);
                            if (corrected == null) return new Analysis("CLARIFICATION", json.createArrayNode(), problem);
                            attempted = true;
                            normalized = corrected;
                        }
                        accepted.add(normalized);
                    }
                } catch (IllegalArgumentException unsupportedAction) {
                    return new Analysis("NO_ACTION", json.createArrayNode(), "计划包含不支持的操作，未提交。");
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

    private JsonNode normalizeCandidate(Action action, JsonNode candidate) {
        var draft = candidate.path("draft");
        var normalized = (ObjectNode) candidate.deepCopy();
        var fields = (ObjectNode) normalized.path("draft");
        if (action == Action.RELATION_CREATE && (!normalized.has("dependsOn")
                || normalized.path("dependsOn").isArray())) {
            var dependencies = normalized.withArray("dependsOn");
            for (String side : List.of("left", "right")) {
                var step = fields.path(side).path("fromStep");
                if (step.isString() && dependencies.valueStream().noneMatch(step::equals)) {
                    dependencies.add(step);
                }
            }
        }
        if (action == Action.TODO_SET_STATE && !fields.has("action")) {
            String key = fields.has("state") ? "state" : "status";
            String command = switch (fields.path(key).asString("")) {
                case "COMPLETED", "COMPLETE" -> "COMPLETE";
                case "OPEN", "REOPEN" -> "REOPEN";
                case "CANCELED", "CANCEL" -> "CANCEL";
                default -> null;
            };
            if (command != null) {
                fields.remove(key);
                fields.put("action", command);
            }
        }
        if (action == Action.CALENDAR_CREATE && !draft.has("allDay")
                && draft.path("startTime").isString() && draft.path("endTime").isString()) {
            fields.put("allDay", false);
        }
        if ((action == Action.NOTE_UPDATE || action == Action.TODO_UPDATE)
                && fields.path("changes") instanceof ObjectNode changes) fields = changes;
        if ((action == Action.TODO_CREATE || action == Action.TODO_UPDATE)
                && "HIGH".equals(fields.path("priority").asString(""))) {
            fields.put("priority", "IMPORTANT");
        }
        if (action == Action.NOTE_CREATE || action == Action.NOTE_UPDATE) {
            if (!fields.has("body") && fields.path("content").isString()) {
                fields.set("body", fields.remove("content"));
            }
            if (fields.path("body").isString()) {
                String text = fields.path("body").asString();
                if (text.stripLeading().startsWith("[") && text.contains("\"PARAGRAPH\"")) {
                    try {
                        var paragraphs = json.readTree(text);
                        if (paragraphs.isArray() && !paragraphs.isEmpty()
                                && paragraphs.valueStream().allMatch(p -> "PARAGRAPH".equals(p.path("type").asString("")))) {
                            agendo.note.entity.NoteBody.parse(paragraphs);
                            fields.set("body", paragraphs);
                            return normalized;
                        }
                    } catch (tools.jackson.core.JacksonException | agendo.common.http.BusinessRequest.Failure invalid) {
                        // Preserve literal text when it isn't a valid paragraph list.
                    }
                }
                fields.putArray("body").addObject().put("type", "PARAGRAPH")
                        .putArray("runs").addObject().put("text", text);
            }
        }
        return normalized;
    }

    private static String choiceLabel(SearchHit hit) {
        if (hit.details() instanceof Todo todo && todo.deadline() != null && todo.deadline().hasNonNull("date"))
            return todo.deadline().path("date").asString();
        if (hit.details() instanceof Event event) return event.date().toString();
        return hit.summary() == null ? "未注明日期" : hit.summary();
    }

    private Analysis invalidTodo() {
        return new Analysis("CLARIFICATION", json.createArrayNode(), "待办信息不完整，请核对标题、截止时间和说明后重新分析。");
    }

    private static final class SearchObservation {
        private final List<List<SearchHit>> matches = new ArrayList<>();
        private final List<SearchHit> byDate = new ArrayList<>();

        private boolean isSeries(String id) {
            return !id.isEmpty() && java.util.stream.Stream.concat(
                    matches.stream().flatMap(List::stream), byDate.stream())
                    .anyMatch(hit -> hit.ref().type() == ResourceType.CALENDAR_SERIES
                            && hit.ref().id().decimal().equals(id));
        }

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
