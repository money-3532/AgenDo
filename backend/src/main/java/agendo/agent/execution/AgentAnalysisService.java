package agendo.agent.execution;

import agendo.common.contract.PhasePorts.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Service
public class AgentAnalysisService implements AgentAnalysisApi {
    /**
     * 澄清补充中的“全部”是对多项同类结果的放行，而不是又一条模糊选择。
     * 只在最新一段用户指令里判断，避免用户后来改口“只改第一项”时仍被原请求里的“全部”覆盖。
     */
    private static final Pattern SELECT_ALL = Pattern.compile(
            "(?i)(?:全部|全都|所有|全选|统统|一律|一并|批量|每(?:一)?(?:个|项|条|件)"
                    + "|都(?:要|改|调|移|删|标记|完成|打开|更新|处理|顺延|推|放|挪|调整|变)|\\ball\\b)");
    private static final String FOLLOW_UP = "\n补充：";
    private static final long PENDING_TTL_MILLIS = Duration.ofMinutes(15).toMillis();

    /** 只接受“明确在挑选候选项”的短回复；带新日期或新动作的完整句子重新交给模型分析。 */
    private static final Pattern REPLY_ALL = Pattern.compile(
            "^(?:请|那就|好的?)?(?:帮我)?(?:把)?(?:全部|全都|全选|所有|都|统统|一律|一并|批量"
                    + "|每(?:一)?(?:个|项|条|件)|这些|这几个|那些|那几个|它们"
                    + "|(?:刚才|刚刚)(?:说|列|提到|讲)的(?:那几|这几|那|这)?个?)(?:的)?(?:待办|事项)?"
                    + "(?:都|全部)?(?:要|需要|一起)?(?:选择|选|选中|处理|调整|修改|改|调|移|执行|确认|继续|可以|行|好)?"
                    + "(?:吧|啊|呀|了|的|哦|嗯)?$");
    private static final Pattern REPLY_CONFIRM = Pattern.compile(
            "^(?:请|帮我)?(?:确认(?:全部|所有|这些|这几个|它们)?|确定|好的|好|嗯+|行|可以|继续|执行"
                    + "|是|是的|没问题|对|对的|ok|okay|yes|y)(?:一下)?(?:吧|啊|呀|了|的|哦|嗯)?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern REPLY_ORDINAL = Pattern.compile(
            "^(?:请)?(?:选择|选|要|改)?第?([0-9一二两三四五六七八九十]+)(?:个|项|条)?(?:吧|啊|了|的)?$");
    private static final Pattern REPLY_CANCEL = Pattern.compile(
            "^(?:取消|算了|不用了|不再调整|先不调整|不调了|不处理了|先不处理)(?:吧|了|啊|呀|的|哦)?$");
    private static final Pattern UNFINISHED = Pattern.compile("未完成|没完成|尚未完成|还没完成|未做完|没做完|没有完成");
    private static final Pattern FINISHED = Pattern.compile("已完成|已经完成|做完了|已完成状态");

    private final ObjectProvider<StructuredModelClient> models;
    private final AgentToolCatalog catalog;
    private final JsonMapper json;
    /**
     * 以当前会话 + 交互编号保存待选择的候选模板。用户后续只说“确认”“全部”“第1个”时，
     * 直接用这里已经查到的对象生成候选，不再让模型重新猜 id/revision，也不再重复追问。
     */
    private final Map<String, PendingSelection> pendingSelections = new ConcurrentHashMap<>();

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
        return analyze(actor, null, prompt, source, recentResults);
    }

    @Override
    public Analysis analyze(SessionActor actor, UUID interactionId, String prompt, Optional<ExtractedSource> source,
                            List<ConfirmedResult> recentResults) {
        if (prompt == null || prompt.isBlank() || prompt.codePointCount(0, prompt.length()) > 20_000) {
            throw new IllegalArgumentException("请输入有效的分析内容");
        }
        var instruction = latestInstruction(prompt.strip());
        var pendingKey = pendingKey(actor, interactionId);
        if (pendingKey != null) {
            var pending = pendingSelections.get(pendingKey);
            if (pending != null) {
                pendingSelections.remove(pendingKey, pending);
                if (pending.expiresAt() >= System.currentTimeMillis()) {
                    var resolved = resolvePending(instruction, pending);
                    if (resolved != null) return resolved;
                }
            }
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
                var page = catalog.searchByDate(actor, kind, from, to);
                if (page.items().size() > 1) search.matches.add(page.items());
                return page;
            }
        });
        if (result == null || result.kind() == null) throw new IllegalStateException("模型没有返回分析结果");
        return switch (result.kind()) {
            case "ANSWER", "NO_ACTION", "CLARIFICATION" -> new Analysis(result.kind(), json.createArrayNode(), result.message());
            case "CANDIDATES" -> candidates(result, search, recentResults, model, prompt, source, pendingKey);
            default -> throw new IllegalStateException("模型返回了未知分析类型");
        };
    }

    private Analysis candidates(Analysis result, SearchObservation search, List<ConfirmedResult> recentResults,
                                StructuredModelClient model, String prompt, Optional<ExtractedSource> source,
                                String pendingKey) {
        boolean attempted = false;
        if (search.performed && !search.found && recentResults.isEmpty()) {
            return new Analysis("NO_ACTION", json.createArrayNode(), "没有找到资料");
        }
        var accepted = json.createArrayNode();
        var proposals = result.candidates() != null && result.candidates().isArray()
                ? result.candidates() : json.createArrayNode();
        boolean selectsAll = selectsAll(latestInstruction(prompt));
        for (var candidate : proposals) {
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
                    if (statusMismatch(approved, candidate, search, prompt)) continue;
                    var matched = search.alternatives(approved, candidate.path("draft").path("id").asString());
                    var alternatives = filterAlternatives(approved, matched, prompt);
                    if (!matched.isEmpty() && alternatives.isEmpty()) {
                        return new Analysis("NO_ACTION", json.createArrayNode(), "没有找到符合完成状态筛选的待办。");
                    }
                    if (!alternatives.isEmpty()
                            && !(selectsAll && coversAll(proposals, approved, alternatives))) {
                        var options = prepareOptions(approved, candidate, proposals, alternatives);
                        if (selectsAll && options != null) return candidates(options, batchMessage(options.size()));
                        rememberPending(pendingKey, options);
                        return choice(alternatives);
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
        return accepted.isEmpty() ? new Analysis("NO_ACTION", accepted, "没有可确认的操作")
                : new Analysis("CANDIDATES", accepted, result.message());
    }

    private static List<SearchHit> filterAlternatives(Action action, List<SearchHit> alternatives, String prompt) {
        if (action != Action.TODO_UPDATE && action != Action.TODO_SET_STATE && action != Action.TODO_DELETE) {
            return alternatives;
        }
        var status = todoStatusFilter(prompt);
        if (status == null) return alternatives;
        return alternatives.stream().filter(hit -> hit.details() instanceof Todo todo
                && ("OPEN".equals(todo.status()) == status)).toList();
    }

    private static Boolean todoStatusFilter(String prompt) {
        var latest = latestInstruction(prompt);
        if (UNFINISHED.matcher(latest).find()) return Boolean.TRUE;
        if (FINISHED.matcher(latest).find()) return Boolean.FALSE;
        if (UNFINISHED.matcher(prompt).find()) return Boolean.TRUE;
        if (FINISHED.matcher(prompt).find()) return Boolean.FALSE;
        return null;
    }

    /** 模型自行补齐了全部对象时，也要剔除与“未完成/已完成”筛选不符的候选。 */
    private static boolean statusMismatch(Action action, JsonNode candidate, SearchObservation search, String prompt) {
        if (action != Action.TODO_UPDATE && action != Action.TODO_SET_STATE && action != Action.TODO_DELETE) return false;
        var status = todoStatusFilter(prompt);
        if (status == null) return false;
        var id = candidate.path("draft").path("id").asString("");
        for (var group : search.matches) {
            for (var hit : group) {
                if (hit.ref().type() == ResourceType.TODO && hit.ref().id().decimal().equals(id)
                        && hit.details() instanceof Todo todo) {
                    return "OPEN".equals(todo.status()) != status;
                }
            }
        }
        return false;
    }

    private static String batchMessage(int count) {
        return "已为全部 " + count + " 项待办生成候选操作，请核对名称和修改内容后预览。";
    }

    private Analysis choice(List<SearchHit> alternatives) {
        var message = new StringBuilder("找到 ").append(alternatives.size())
                .append(" 项匹配结果。请选择一项（回复序号或标题），或回复“全部”/“确认”一并处理：");
        int index = 1;
        for (var hit : alternatives) {
            message.append('\n').append(index++).append(". ").append(hit.title());
            if (hit.summary() != null && !hit.summary().isBlank()) {
                message.append("（").append(hit.summary()).append("）");
            }
        }
        return new Analysis("CLARIFICATION", json.createArrayNode(), message.toString());
    }

    /**
     * 把模型提议的修改模板补全到搜索命中的每个待办。
     * 只有 TODO 的截止时间/优先级/提醒修改、状态和删除能可靠套用同一模板，
     * 且模型给出的修改内容必须一致；标题等依赖逐项原文的改法不自动补齐。
     */
    private List<PendingOption> prepareOptions(Action action, JsonNode candidate, JsonNode proposals,
                                               List<SearchHit> alternatives) {
        if (action != Action.TODO_UPDATE && action != Action.TODO_SET_STATE && action != Action.TODO_DELETE) return null;
        if (candidate.has("dependsOn") || !uniformChanges(action, proposals, alternatives)) return null;
        if (action == Action.TODO_UPDATE && !java.util.Set.of("deadline", "priority", "reminder")
                .containsAll(candidate.path("draft").path("changes").propertyNames())) return null;
        var options = new ArrayList<PendingOption>();
        var seen = new HashSet<String>();
        for (var hit : alternatives) {
            if (hit.ref().type() != ResourceType.TODO || !(hit.details() instanceof Todo todo)) return null;
            if (!seen.add(todo.id().decimal())) return null;
            var copy = (ObjectNode) candidate.deepCopy();
            var draft = (ObjectNode) copy.path("draft");
            draft.put("id", todo.id().decimal());
            draft.put("revision", todo.revision().decimal());
            copy.put("clientId", candidate.path("clientId").asString("todo") + "-" + (options.size() + 1));
            try {
                agendo.operation.governance.service.OperationDraftValidation.validate(action, draft);
            } catch (agendo.common.http.BusinessRequest.Failure invalid) {
                return null;
            }
            options.add(new PendingOption(hit.title(), copy));
        }
        return options.size() == alternatives.size() ? List.copyOf(options) : null;
    }

    private void rememberPending(String key, List<PendingOption> options) {
        if (key == null || options == null) return;
        prunePending();
        pendingSelections.put(key, new PendingSelection(options,
                System.currentTimeMillis() + PENDING_TTL_MILLIS));
    }

    private Analysis candidates(List<PendingOption> options, String message) {
        var candidates = json.createArrayNode();
        for (var option : options) candidates.add(option.candidate().deepCopy());
        return new Analysis("CANDIDATES", candidates, message);
    }

    /** 若模型对不同对象给出了不同修改内容，就无法用同一个模板安全补齐，让模型继续处理。 */
    private static boolean uniformChanges(Action action, JsonNode proposals, List<SearchHit> alternatives) {
        var ids = new HashSet<String>();
        for (var hit : alternatives) ids.add(hit.ref().id().decimal());
        var signatures = new HashSet<JsonNode>();
        for (var proposal : proposals) {
            if (!action.name().equals(proposal.path("action").asString(""))) continue;
            var draft = proposal.path("draft");
            if (!ids.contains(draft.path("id").asString(""))) continue;
            if (action == Action.TODO_UPDATE) {
                signatures.add(draft.path("changes"));
                continue;
            }
            var copy = draft.deepCopy();
            if (copy instanceof ObjectNode fields) {
                fields.remove("id");
                fields.remove("revision");
            }
            signatures.add(copy);
        }
        return signatures.size() <= 1;
    }

    private Analysis resolvePending(String instruction, PendingSelection pending) {
        var selected = selectPending(instruction, pending.options());
        if (selected == null) return null;
        if (selected.isEmpty()) return new Analysis("NO_ACTION", json.createArrayNode(), "已取消本次操作。");
        return candidates(selected, selected.size() > 1 ? batchMessage(selected.size()) : null);
    }

    private List<PendingOption> selectPending(String instruction, List<PendingOption> options) {
        var compact = compact(instruction);
        if (REPLY_CANCEL.matcher(compact).matches()) return List.of();
        if (compact.isEmpty()) return null;
        if (REPLY_ALL.matcher(compact).matches() || REPLY_CONFIRM.matcher(compact).matches()) return options;
        var ordinal = REPLY_ORDINAL.matcher(compact);
        if (ordinal.matches()) {
            int index = number(ordinal.group(1));
            return index >= 1 && index <= options.size() ? List.of(options.get(index - 1)) : null;
        }
        var label = compact.replaceFirst("^(?:请)?(?:选择|选|要)", "");
        var matched = new ArrayList<PendingOption>();
        for (var option : options) {
            if (compact(option.title()).equals(label)) matched.add(option);
        }
        return matched.size() == 1 ? matched : null;
    }

    private static String compact(String text) {
        return text.replaceAll("[\\s，,。.!！?？、~～]+", "");
    }

    private static int number(String token) {
        if (token.chars().allMatch(Character::isDigit)) {
            try {
                return Integer.parseInt(token);
            } catch (NumberFormatException tooLarge) {
                return -1;
            }
        }
        int ten = token.indexOf('十');
        if (ten >= 0) {
            int tens = ten == 0 ? 1 : digit(token.charAt(ten - 1));
            int ones = ten == token.length() - 1 ? 0 : digit(token.charAt(ten + 1));
            return tens < 0 || ones < 0 ? -1 : tens * 10 + ones;
        }
        return token.length() == 1 ? digit(token.charAt(0)) : -1;
    }

    private static int digit(char value) {
        return switch (value) {
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }

    private static String pendingKey(SessionActor actor, UUID interactionId) {
        return interactionId == null ? null
                : actor.userId().decimal() + ":" + actor.sessionId() + ":" + interactionId;
    }

    private void prunePending() {
        long now = System.currentTimeMillis();
        pendingSelections.entrySet().removeIf(entry -> entry.getValue().expiresAt() < now);
    }

    /**
     * 用户补充“全部”后，必须确认模型确实为搜索结果中的每个对象都生成了同类候选。
     * 只有一项候选时仍然追问，避免把“全部”悄悄降级为只改榜首。
     */
    private static boolean coversAll(JsonNode proposals, Action action, List<SearchHit> alternatives) {
        var matchedIds = new HashSet<String>();
        for (var hit : alternatives) {
            if (!matchedIds.add(hit.ref().id().decimal())) return false;
        }
        var proposedIds = new HashSet<String>();
        for (var proposal : proposals) {
            if (!action.name().equals(proposal.path("action").asString(""))) continue;
            var id = proposal.path("draft").path("id").asString("");
            if (!id.isEmpty()) proposedIds.add(id);
        }
        return proposedIds.containsAll(matchedIds);
    }

    private static String latestInstruction(String prompt) {
        int boundary = prompt.lastIndexOf(FOLLOW_UP);
        return boundary < 0 ? prompt : prompt.substring(boundary + FOLLOW_UP.length()).strip();
    }

    private static boolean selectsAll(String instruction) {
        var shortReply = compact(instruction);
        return SELECT_ALL.matcher(instruction).find()
                || REPLY_ALL.matcher(shortReply).matches()
                || REPLY_CONFIRM.matcher(shortReply).matches();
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

    private record PendingOption(String title, JsonNode candidate) {}

    private record PendingSelection(List<PendingOption> options, long expiresAt) {}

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
