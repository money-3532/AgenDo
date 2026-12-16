package agendo.todo.service;

import agendo.common.contract.PhasePorts.CreateTodoRequest;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.Todo;
import agendo.common.contract.PosId;
import agendo.todo.api.TodoModuleApi.Deleted;
import agendo.todo.api.TodoModuleApi.Failure;
import agendo.user.api.UserModuleApi;
import com.fasterxml.jackson.annotation.JsonCreator;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Component
public class TodoApprovedActions {
    private final TodoService todos;
    private final UserModuleApi users;

    public TodoApprovedActions(TodoService todos, UserModuleApi users) {
        this.todos = todos;
        this.users = users;
    }

    public Todo create(SessionActor actor, Create command) {
        authorize(actor);
        var fields = command.fields();
        agendo.todo.api.TodoDraft.validate(fields, true);
        return todos.create(actor, new CreateTodoRequest(fields));
    }

    public Todo update(SessionActor actor, Update command) {
        authorize(actor);
        if (!(command.changes() instanceof ObjectNode changes) || changes.isEmpty() || changes.has("revision")) {
            throw invalid();
        }
        agendo.todo.api.TodoDraft.validate(changes, false);
        var fields = changes.deepCopy().put("revision", required(command.revision()).decimal());
        return todos.update(actor, required(command.id()), fields);
    }

    public Deleted delete(SessionActor actor, Delete command) {
        authorize(actor);
        return todos.delete(actor, required(command.id()), required(command.revision()));
    }

    public Todo state(SessionActor actor, SetState command) {
        authorize(actor);
        var fields = JsonNodeFactory.instance.objectNode().put("revision", required(command.revision()).decimal())
                .put("action", command.action());
        return todos.state(actor, required(command.id()), fields);
    }

    private void authorize(SessionActor actor) {
        if (!users.isAuthorized(actor)) throw new Failure(401, "AUTH_REQUIRED", "会话已失效");
    }

    private static PosId required(PosId value) {
        if (value == null) throw invalid();
        return value;
    }

    private static Failure invalid() {
        return new Failure(400, "INVALID_REQUEST", "待办动作参数无效");
    }

    public record Create(JsonNode fields) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public Create {}
    }

    public record Update(PosId id, PosId revision, JsonNode changes) {}
    public record Delete(PosId id, PosId revision) {}
    public record SetState(PosId id, PosId revision, String action) {}
}
