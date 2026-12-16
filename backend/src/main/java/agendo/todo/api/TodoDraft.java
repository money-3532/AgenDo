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
            throw new Failure(400, "INVALID_REQUEST", "请检查待办字段，截止时间使用 deadline，说明使用 description");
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
            throw new Failure(400, "INVALID_REQUEST", "请输入有效待办标题");
        }
        return title;
    }

    public static String description(JsonNode input) {
        if (input.isMissingNode() || input.isNull()) return null;
        var text = input.isString() ? input.asString().strip() : "";
        if (text.isEmpty() || text.codePointCount(0, text.length()) > 4000
                || text.codePoints().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\t' && ch != '\r')) {
            throw new Failure(400, "INVALID_REQUEST", "请输入有效待办描述");
        }
        return text;
    }

    public static String priority(JsonNode input) {
        var text = input.asString("");
        if (!input.isString() || !PRIORITIES.contains(text)) {
            throw new Failure(400, "INVALID_REQUEST", "待办优先级无效");
        }
        return text;
    }

}
