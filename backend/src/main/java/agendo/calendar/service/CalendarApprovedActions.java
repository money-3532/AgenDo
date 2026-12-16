package agendo.calendar.service;

import agendo.calendar.api.CalendarModuleApi.Deleted;
import agendo.calendar.api.CalendarModuleApi.Failure;
import agendo.calendar.entity.CalendarEvent;
import agendo.common.contract.PhasePorts.CreateEventRequest;
import agendo.common.contract.PhasePorts.Event;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import agendo.user.api.UserModuleApi;
import com.fasterxml.jackson.annotation.JsonCreator;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Component
public class CalendarApprovedActions {
    private final CalendarService calendar;
    private final CalendarScopeService scope;
    private final UserModuleApi users;

    public CalendarApprovedActions(CalendarService calendar, CalendarScopeService scope, UserModuleApi users) {
        this.calendar = calendar;
        this.scope = scope;
        this.users = users;
    }

    public Event create(SessionActor actor, Create command) {
        authorize(actor);
        var fields = command.fields();
        if (!fields.isObject() || fields.has("links") || fields.has("newAssets")) throw invalid();
        return calendar.create(actor, new CreateEventRequest(fields));
    }

    public Event update(SessionActor actor, Update command) {
        authorize(actor);
        if (!(command.changes() instanceof ObjectNode changes) || changes.isEmpty()
                || changes.has("revision") || command.revision() == null) throw invalid();
        if (ordinary(command.id(), command.seriesId(), command.occurrenceNo(), command.scope())) {
            return calendar.update(actor, command.id(), changes.deepCopy().put("revision", command.revision().decimal()));
        }
        var input = JsonNodeFactory.instance.objectNode().put("revision", command.revision().decimal())
                .put("scope", command.scope());
        input.set("changes", changes);
        scope.edit(actor, command.seriesId(), command.occurrenceNo(), input);
        return calendar.occurrence(actor, command.seriesId(), command.occurrenceNo());
    }

    public Deleted delete(SessionActor actor, Delete command) {
        authorize(actor);
        if (command.revision() == null) throw invalid();
        return ordinary(command.id(), command.seriesId(), command.occurrenceNo(), command.scope())
                ? calendar.delete(actor, command.id(), command.revision())
                : scope.delete(actor, command.seriesId(), command.occurrenceNo(), command.revision(), command.scope());
    }

    private static boolean ordinary(PosId id, PosId series, PosId number, String scope) {
        if (id != null && series == null && number == null && scope == null) return true;
        if (id == null && series != null && number != null && scope != null) return false;
        throw invalid();
    }

    private void authorize(SessionActor actor) {
        if (!users.isAuthorized(actor)) throw new Failure(401, "AUTH_REQUIRED", "会话已失效");
    }

    private static Failure invalid() {
        return CalendarEvent.invalid("日程动作参数无效");
    }

    public record Create(JsonNode fields) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public Create {}
    }

    public record Update(PosId id, PosId seriesId, PosId occurrenceNo, PosId revision,
                         String scope, JsonNode changes) {}

    public record Delete(PosId id, PosId seriesId, PosId occurrenceNo, PosId revision, String scope) {}
}
