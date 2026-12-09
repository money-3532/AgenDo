package agendo.calendar.entity;

import agendo.common.contract.PosId;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

public record CalendarOccurrenceOverride(PosId series, long number, JsonNode fields,
                                         JsonNode historicalSnapshot, boolean hidden) {
    public CalendarEvent apply(CalendarEvent scheduled) {
        var result = historicalSnapshot == null ? fields : historicalSnapshot;
        if (result == null) return scheduled;
        var patch = (ObjectNode) result.deepCopy();
        patch.remove("recurrence");
        return CalendarEvent.parse(patch, scheduled);
    }
}
