package agendo.todo;

import agendo.todo.api.TodoDraft;
import agendo.todo.api.TodoModuleApi.Failure;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class TodoDraftTest {
    @Test
    void validateBothPrecisionsAndRejectLossyFields() {
        var fields = JsonMapper.builder().build().createObjectNode().put("title", "提交").put("description", "T01.pdf p.1");
        var deadline = fields.putObject("deadline").put("type", "DATE").put("date", "2099-12-03");
        TodoDraft.validate(fields, true);
        deadline.put("time", "14:30");
        assertThrows(Failure.class, () -> TodoDraft.validate(fields, true));
        deadline.put("type", "DATETIME");
        TodoDraft.validate(fields, true);
        for (String name : java.util.List.of("dueDate", "note", "unknown")) {
            var invalid = fields.deepCopy().put(name, "x");
            assertThrows(Failure.class, () -> TodoDraft.validate(invalid, true));
            assertThrows(Failure.class, () -> TodoDraft.validate(invalid, false));
        }
    }
}
