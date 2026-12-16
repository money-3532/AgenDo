package agendo.application.usecase.execution;

import agendo.asset.service.AssetService;
import agendo.calendar.service.CalendarService;
import agendo.calendar.service.CalendarSeriesUndo;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.common.http.BusinessRequest.Failure;
import agendo.note.service.NoteService;
import agendo.relation.service.RelationService;
import agendo.todo.service.TodoService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Component
public class OperationEditEvidence {
    private static final DateTimeFormatter EVENT_TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final TodoService todos;
    private final CalendarService calendar;
    private final CalendarSeriesUndo calendarUndo;
    private final NoteService notes;
    private final AssetService assets;
    private final RelationService relations;
    private final JsonMapper json;

    public OperationEditEvidence(TodoService todos, CalendarService calendar, CalendarSeriesUndo calendarUndo, NoteService notes,
                                 AssetService assets, RelationService relations, JsonMapper json) {
        this.todos = todos;
        this.calendar = calendar;
        this.calendarUndo = calendarUndo;
        this.notes = notes;
        this.assets = assets;
        this.relations = relations;
        this.json = json;
    }

    PendingEdit beforeEdit(SessionActor actor, StepSpec step) {
        var args = step.args();
        if (step.action() == Action.CALENDAR_UPDATE && args.path("seriesId").isString()
                && args.path("occurrenceNo").isString() && args.path("scope").isString()
                && args.path("revision").isString() && !args.hasNonNull("id")) {
            var series = PosId.fromJson(args.path("seriesId"));
            var before = calendarUndo.beforeEdit(actor, series, PosId.fromJson(args.path("occurrenceNo")),
                    args.path("scope").asString(), PosId.fromJson(args.path("revision")));
            return new PendingEdit(new Ref(ResourceType.CALENDAR_SERIES, series), step.action(), null, before);
        }
        var type = switch (step.action()) {
            case TODO_UPDATE, TODO_SET_STATE -> ResourceType.TODO;
            case CALENDAR_UPDATE -> ResourceType.CALENDAR_EVENT;
            case NOTE_UPDATE -> ResourceType.NOTE;
            case ASSET_UPDATE -> ResourceType.ASSET;
            default -> null;
        };
        if (type == null || !step.args().path("id").isString()) return null;

        var ref = new Ref(type, PosId.parse(step.args().path("id").asString()));
        var before = snapshot(actor, ref);
        if (step.action() == Action.TODO_SET_STATE) {
            String action = switch (before.path("status").asString()) {
                case "OPEN" -> "REOPEN";
                case "COMPLETED" -> "COMPLETE";
                case "CANCELED" -> "CANCEL";
                default -> throw new IllegalStateException("Unrecognized Todo status");
            };
            return new PendingEdit(ref, step.action(), json.createObjectNode().put("action", action), null);
        }
        var changes = json.createObjectNode();
        for (String field : step.args().path("changes").propertyNames()) {
            if (before.has(field)) changes.set(field, before.get(field));
            else changes.putNull(field);
        }
        return new PendingEdit(ref, step.action(), changes, null);
    }

    Edit committed(SessionActor actor, PendingEdit edit) {
        var refs = references(actor, edit.target());
        var recurrence = edit.series() == null ? null : calendarUndo.afterEdit(actor, edit.target().id(), edit.series());
        return new Edit(edit.target(), edit.action(), edit.fields(), refs.relations(), refs.attachments(), recurrence);
    }

    public boolean canRestore(SessionActor actor, Edit edit, String revision) {
        try {
            if (edit.series() != null) {
                var state = calendar.referenceSnapshot(actor, edit.target());
                return !state.inRecycleBin() && revision.equals(state.revision().decimal()) && referencesStillSafe(actor, edit);
            }
            return revision.equals(snapshot(actor, edit.target()).path("revision").asString())
                    && referencesStillSafe(actor, edit);
        } catch (Failure unavailable) {
            if (unavailable.status() == 404) return false;
            throw unavailable;
        } catch (AssetService.Failure unavailable) {
            if (unavailable.status().value() == 404) return false;
            throw unavailable;
        }
    }

    public CalendarSeriesUndo.UndoScope seriesScope(Edit edit) {
        return edit.series() == null ? null : calendarUndo.preview(edit.target().id(), edit.series());
    }

    public Object restoreSeries(SessionActor actor, Edit edit, PosId expected, CalendarSeriesUndo.UndoScope scope) {
        var revision = calendarUndo.restore(actor, edit.target().id(), expected, edit.series(), scope);
        return Map.of("revision", revision, "occurrenceRanges", scope.occurrenceRanges(),
                "retainedOccurrenceRanges", scope.retainedOccurrenceRanges());
    }

    public boolean referencesStillSafe(SessionActor actor, Edit edit) {
        var current = references(actor, edit.target());
        return new HashSet<>(edit.relations()).containsAll(current.relations())
                && new HashSet<>(edit.attachments()).containsAll(current.attachments());
    }

    private JsonNode snapshot(SessionActor actor, Ref ref) {
        return switch (ref.type()) {
            case TODO -> json.valueToTree(todos.read(actor, ref.id()));
            case NOTE -> json.valueToTree(notes.read(actor, ref.id()));
            case ASSET -> json.valueToTree(assets.details(actor, ref.id()));
            case CALENDAR_EVENT -> {
                var event = calendar.read(actor, ref.id());
                ObjectNode fields = json.valueToTree(event);
                if (event.startTime() != null) fields.put("startTime", event.startTime().format(EVENT_TIME));
                if (event.endTime() != null) fields.put("endTime", event.endTime().format(EVENT_TIME));
                yield fields;
            }
            default -> throw new IllegalArgumentException("Unsupported edit target");
        };
    }

    private References references(SessionActor actor, Ref target) {
        var links = relations.forEndpoint(actor, target, Integer.MAX_VALUE, null).stream()
                .map(link -> link.id().decimal()).toList();
        List<String> attachments = target.type() == ResourceType.ASSET
                ? notes.references(actor, target.id(), Integer.MAX_VALUE, null).stream()
                        .map(link -> link.id().decimal()).toList()
                : List.of();
        return new References(links, attachments);
    }

    record PendingEdit(Ref target, Action action, JsonNode fields, CalendarSeriesUndo.Snapshot series) {}
    private record References(List<String> relations, List<String> attachments) {}
    public record Edit(Ref target, Action action, JsonNode fields, List<String> relations, List<String> attachments,
                       @JsonInclude(JsonInclude.Include.NON_NULL) CalendarSeriesUndo.Edit series) {}
}
