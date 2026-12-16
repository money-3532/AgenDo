package agendo.operation.governance.service;

import agendo.common.contract.PhasePorts.Action;
import agendo.common.contract.PhasePorts.StepSpec;
import agendo.common.contract.PosId;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

final class OperationTargetReference {
    private OperationTargetReference() {}

    static List<String> fields(Action action) {
        return switch (action) {
            case TODO_UPDATE, TODO_DELETE, TODO_SET_STATE, NOTE_UPDATE, NOTE_DELETE, ASSET_UPDATE,
                 RELATION_DELETE -> List.of("id");
            case CALENDAR_UPDATE, CALENDAR_DELETE -> List.of("id", "seriesId");
            case RELATION_CREATE -> List.of("left", "right");
            default -> List.of();
        };
    }

    static boolean valid(Action action, JsonNode args, Set<String> dependencies) {
        for (String field : fields(action)) {
            var reference = args.path(field);
            if (!reference.isObject() || (!reference.has("fromStep") && !reference.has("output"))) continue;
            if (reference.size() != 2 || !reference.path("fromStep").isString()
                    || !"target".equals(reference.path("output").asString())
                    || !dependencies.contains(reference.path("fromStep").asString())
                    || (usesRevision(action) && args.has("revision"))) return false;
        }
        return true;
    }

    static StepSpec resolve(StepSpec step, Map<String, Target> outputs) {
        ObjectNode args = (ObjectNode) step.args().deepCopy();
        for (String field : fields(step.action())) {
            var reference = args.path(field);
            if (!reference.isObject() || !reference.has("fromStep")) continue;
            var target = outputs.get(reference.path("fromStep").asString());
            if (target == null) throw new IllegalArgumentException("Missing committed target");
            var data = target.data();
            var ref = data.path("target");
            String derivedType = target.action().name().startsWith("CALENDAR_") && data.path("seriesId").isString()
                    ? "CALENDAR_SERIES" : typeOf(target.action());
            String type = ref.path("type").asString(derivedType);
            String idField = type.equals("CALENDAR_SERIES") ? "seriesId" : "id";
            String id = ref.path("id").asString(data.path(idField).asString(null));
            PosId.parse(id);
            if (step.action() == Action.RELATION_CREATE) {
                if (!Set.of("TODO", "CALENDAR_EVENT", "CALENDAR_SERIES", "NOTE", "ASSET").contains(type)) {
                    throw new IllegalArgumentException("Invalid relation endpoint");
                }
                args.putObject(field).put("type", type).put("id", id);
                continue;
            }
            String expectedType = field.equals("seriesId") ? "CALENDAR_SERIES" : typeOf(step.action());
            if (!expectedType.equals(type)) {
                throw new IllegalArgumentException("Committed target type does not match");
            }
            args.put(field, id);
            if (usesRevision(step.action())) {
                args.put("revision", PosId.fromJson(data.path("revision")).decimal());
            }
        }
        return new StepSpec(step.stepId(), step.action(), args, step.dependsOn());
    }

    private static boolean usesRevision(Action action) {
        return action != Action.RELATION_CREATE && action != Action.RELATION_DELETE;
    }

    private static String typeOf(Action action) {
        var prefix = action.name().substring(0, action.name().indexOf('_'));
        return prefix.equals("CALENDAR") ? "CALENDAR_EVENT" : prefix;
    }

    record Target(Action action, JsonNode data) {}
}
