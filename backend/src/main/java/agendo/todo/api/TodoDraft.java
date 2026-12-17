package agendo.todo.api;

import agendo.todo.api.TodoModuleApi.Failure;
import agendo.todo.entity.Todo.Deadline;
import tools.jackson.databind.JsonNode;
import java.util.Set;

public final class TodoDraft {
    private TodoDraft() {}
    private static final Set<String> PRIORITIES = Set.of("NORMAL", "URGENT", "IMPORTANT", "DEFERABLE");
    private static final Set<String> FIELDS = Set.of("title", "description", "deadline", "priority", "reminder");

    public static void validate(JsonNode fields, boolean create) {
        if (fields == null || !fields.isObject() || fields.isEmpty() || !FIELDS.containsAll(fields.propertyNames())) {
            throw new Failure(400, "INVALID_REQUEST", "待办内容为空或包含不支持的项目。请提供标题，可附说明、截止时间、优先级和提醒。");
        }
        if (create || fields.has("title")) title(fields.path("title"));
        description(fields.path("description"));
        if (fields.has("priority")) priority(fields.path("priority"));
        Deadline.fromJson(fields.path("deadline"));
    }

    public static String title(JsonNode input) {
        var title = input.isString() ? input.asString().replaceAll("^ +| +$", "") : "";
        if (title.isEmpty() || title.codePointCount(0, title.length()) > 200
                || title.codePoints().anyMatch(Character::isISOControl)) {
            throw new Failure(400, "INVALID_REQUEST", title.isEmpty() ? "缺少待办标题，请用一句话说明要做的事。" :
                    title.codePointCount(0, title.length()) > 200 ? "待办标题超过200字，请把详细内容放进说明。" : "待办标题含换行或控制字符，请改成单行文字。");
        }
        return title;
    }

    public static String description(JsonNode input) {
        if (input.isMissingNode() || input.isNull()) return null;
        var text = input.isString() ? input.asString().strip() : "";
        if (text.isEmpty() || text.codePointCount(0, text.length()) > 4000
                || text.codePoints().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\t' && ch != '\r')) {
            throw new Failure(400, "INVALID_REQUEST", !input.isString() ? "待办说明没有整理成文字，请改为一段文字或省略说明。" :
                    text.isEmpty() ? "待办说明只有空白，没有说明时请省略这一项。" :
                    text.codePointCount(0, text.length()) > 4000 ? "待办说明超过4000字，请缩短说明或拆成多条待办。" :
                    "待办说明含不可见的控制字符，请清除后再试。可以保留换行和制表符。");
        }
        return text;
    }

    public static String priority(JsonNode input) {
        var text = input.asString("");
        if (!input.isString() || !PRIORITIES.contains(text)) {
            throw new Failure(400, "INVALID_REQUEST", "不支持这个优先级，请选择重要、紧急、常规或可延后。");
        }
        return text;
    }

}
