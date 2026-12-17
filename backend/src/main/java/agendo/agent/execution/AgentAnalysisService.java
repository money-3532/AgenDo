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
        if (source.map(ExtractedSource::uploadId).isPresent()) {
            var attachment = attachmentPlan(prompt.strip(), history, tools);
            if (attachment != null) {
                if (!"CANDIDATES".equals(attachment.kind())) return attachment;
                return candidates(attachment, new SearchObservation(), recentResults, model, prompt, source);
            }
        }
        var search = new SearchObservation();
        String request = contextualRequest(prompt.strip(), history);
        var reader = new StructuredModelClient.ReadTools() {
            public List<SearchHit> mentionedTodos() {
                var hits = catalog.mentionedTodos(actor, request);
                search.found |= !hits.isEmpty();
                search.matches.addAll(hits.stream().collect(Collectors.groupingBy(SearchHit::title)).values());
                return hits;
            }
            public List<SearchHit> searchOwned(String query) {
                var hits = tools.searchOwned(query);
                search.performed = true;
                search.found |= !hits.isEmpty();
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
        var result = model.analyze(new StructuredModelClient.Input(request, source, recentResults, history), reader);
        if (result == null || result.kind() == null) throw new IllegalStateException("模型没有返回分析结果");
        return switch (result.kind()) {
            case "ANSWER", "NO_ACTION", "CLARIFICATION" -> new Analysis(result.kind(), json.createArrayNode(), result.message());
            case "CANDIDATES" -> candidates(result, search, recentResults, model, prompt, source);
            default -> throw new IllegalStateException("模型返回了未知分析类型");
        };
    }

    private Analysis attachmentPlan(String prompt, JsonNode history, StructuredModelClient.ReadTools tools) {
        boolean library = false;
        if (prompt.matches("(?:可以|好的?|确认|同意|是的?|可以先保存|保存|确认保存|保存到资料库)[。！]?")
                && history != null && history.size() >= 2) {
            var question = history.path(history.size()-1);
            var prior = history.path(history.size()-2);
            String text = question.path("text").asString("");
            if ("assistant".equals(question.path("role").asString("")) && !question.has("detail")
                    && text.contains("保存") && text.matches("(?s).*(是否|确认|[？?]).*")
                    && "user".equals(prior.path("role").asString(""))) {
                prompt = prior.path("text").asString("");
                library = text.contains("资料库");
            }
        }
        var match = java.util.regex.Pattern.compile(
                "(?:请)?(?:帮我)?(?:把|将)?(?:这个|这份|该|刚上传的)?(?:临时)?(?:文件|附件|文档)(?:关联到|挂到|附到|绑定到|关联至)(日程|待办)?[「《“]?([^，。！？；、,;!?\\n」》”]{1,100})[」》”]?[。！]?")
                .matcher(prompt);
        if (!match.matches()) return null;
        String title = match.group(2).strip();
        if (title.isBlank()) return null;
        var type = match.group(1);
        var hits = tools.searchOwned(title).stream().filter(h -> title.equals(h.title()))
                .filter(h -> (h.ref().type() == ResourceType.CALENDAR_EVENT && !"待办".equals(type))
                        || (h.ref().type() == ResourceType.TODO && !"日程".equals(type))).toList();
        var items = json.createArrayNode();
        if (hits.size() != 1) return new Analysis("CLARIFICATION", items, hits.isEmpty()
                ? "请确认要关联的日程或待办的完整标题。" : "有多个同名事项，请补充日期或时间。");
        var ref = hits.get(0).ref();
        items.addObject().put("clientId","file").put("action","ASSET_SAVE").putObject("draft").put("inLibrary",library);
        var link = items.addObject().put("clientId","link").put("action","RELATION_CREATE").putObject("draft");
        link.putObject("left").put("type",ref.type().name()).put("id",ref.id().decimal());
        link.putObject("right").put("fromStep","file").put("output","target");
        return new Analysis("CANDIDATES", items, (library ? "将文件保存到资料库" : "仅保存为附件")
                + "并关联到「" + title + "」，请核对两项操作。");
    }

    private Analysis candidates(Analysis result, SearchObservation search, List<ConfirmedResult> recentResults,
                                StructuredModelClient model, String prompt, Optional<ExtractedSource> source) {
        boolean attempted = false;
        if (search.performed && !search.found && recentResults.isEmpty() && source.isEmpty()) {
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
                        String targetId = candidate.path("draft").path("id").asString("");
                        if ((approved == Action.CALENDAR_UPDATE || approved == Action.CALENDAR_DELETE)
                                && search.isSeries(targetId)) {
                            return new Analysis("CLARIFICATION", json.createArrayNode(),
                                    "这是重复日程，请确认要处理哪一天，以及仅本次、本次及以后还是整个系列。");
                        }
                        var alternatives = search.alternatives(approved, targetId);
                        if (!alternatives.isEmpty() && !matchesSelection(alternatives, targetId, prompt)) {
                            String choices = alternatives.stream()
                                    .map(hit -> hit.title() + "（" + choiceLabel(hit) + "）")
                                    .collect(Collectors.joining("、"));
                            return new Analysis("CLARIFICATION", json.createArrayNode(),
                                    "找到多个匹配资料，请选择：" + choices);
                        }
                        var normalized = normalizeCandidate(approved, candidate);
                        if (approved == Action.RELATION_CREATE) bindNewPair(prompt, accepted, (ObjectNode) normalized);
                        if (approved == Action.ASSET_SAVE) {
                            var upload = source.map(ExtractedSource::uploadId);
                            if (upload.isEmpty()) {
                                return new Analysis("CLARIFICATION", json.createArrayNode(), "请先添加要保存的文件。");
                            }
                            var file = (ObjectNode) normalized.path("draft");
                            file.put("uploadId", upload.get().toString());
                            if (!file.has("inLibrary")) file.put("inLibrary", true);
                        }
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

    static void bindNewPair(String prompt, JsonNode steps, ObjectNode relation) {
        if (steps.size() != 2 || !prompt.contains("关联") || !prompt.contains("待办")
                || !prompt.contains("备忘录") || prompt.matches("(?s).*(已有|原来|之前|旧的|现有|刚才|上次|以前).*")) return;
        var actions = steps.valueStream().map(s -> s.path("action").asString("")).collect(Collectors.toSet());
        if (!actions.equals(java.util.Set.of("NOTE_CREATE", "TODO_CREATE"))) return;
        for (var step : steps) {
            String title = step.path("draft").path("title").asString("");
            if (title.isBlank() || !prompt.contains(title)) return;
        }
        var draft = relation.putObject("draft");
        var dependencies = relation.putArray("dependsOn");
        for (int i = 0; i < 2; i++) {
            String key = steps.path(i).path("clientId").asString();
            draft.putObject(i == 0 ? "left" : "right").put("fromStep", key).put("output", "target");
            dependencies.add(key);
        }
    }

    static String contextualRequest(String prompt, JsonNode history) {
        if (history == null || history.size() < 2 || !prompt.matches(
                "(?:开|持续|时长)?[一二三四五六七八九十半0-9.]+(?:小时|分钟)[。！]?|(?:删掉?|修改|选)?[0-9年月]+[号日]的?那条[。！]?")) return prompt;
        var question = history.path(history.size() - 1);
        var original = history.path(history.size() - 2);
        if (!"assistant".equals(question.path("role").asString("")) || question.has("detail")
                || !"user".equals(original.path("role").asString(""))
                || !question.path("text").asString("").matches("(?s).*(请|哪|补充|[？?]).*")) return prompt;
        return "上一轮待补充的请求：" + original.path("text").asString("") + "\n本轮补充：" + prompt
                + "\n合并为完整计划，保留所有步骤。按原事项名称重新搜索，以查到的日期区分同名项，"
                + "不能按今天推算用户所选月份。已给出开始时间和时长时计算结束时间。";
    }

    private static String choiceLabel(SearchHit hit) {
        if (hit.details() instanceof Todo todo && todo.deadline() != null && todo.deadline().hasNonNull("date"))
            return todo.deadline().path("date").asString();
        if (hit.details() instanceof Event event) return event.date().toString();
        return hit.summary() == null ? "未注明日期" : hit.summary();
    }

    static boolean matchesSelection(List<SearchHit> hits, String id, String prompt) {
        var date = java.util.regex.Pattern.compile("(?:(\\d{4})年)?(?:(\\d{1,2})月)?(\\d{1,2})[日号](?:的)?那条[。！]?")
                .matcher(prompt.strip().replaceFirst("^(删掉?|修改|选)", ""));
        if (!date.matches()) return false;
        var selected = hits.stream().filter(hit -> hit.details() instanceof Todo || hit.details() instanceof Event)
                .filter(hit -> choiceLabel(hit).matches("\\d{4}-\\d{2}-\\d{2}"))
                .filter(hit -> {
                    var day = java.time.LocalDate.parse(choiceLabel(hit));
                    return day.getDayOfMonth() == Integer.parseInt(date.group(3))
                            && (date.group(2) == null || day.getMonthValue() == Integer.parseInt(date.group(2)))
                            && (date.group(1) == null || day.getYear() == Integer.parseInt(date.group(1)));
                }).toList();
        return selected.size() == 1 && selected.get(0).ref().id().decimal().equals(id);
    }

    private Analysis invalidTodo() {
        return new Analysis("CLARIFICATION", json.createArrayNode(), "待办信息不完整，请核对标题、截止时间和说明后重新分析。");
    }

    private static final class SearchObservation {
        private boolean performed;
        private boolean found;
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
