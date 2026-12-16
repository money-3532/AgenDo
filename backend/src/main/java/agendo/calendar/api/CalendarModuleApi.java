package agendo.calendar.api;

import agendo.common.contract.PhasePorts.CalendarOwner;
import agendo.common.contract.PhasePorts.Event;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import tools.jackson.databind.JsonNode;

public interface CalendarModuleApi extends CalendarOwner {
    Event read(SessionActor actor, PosId id);

    Event update(SessionActor actor, PosId id, JsonNode fields);

    Deleted delete(SessionActor actor, PosId id, PosId revision);

    java.util.List<Event> conflicts(SessionActor actor, JsonNode input);

    agendo.common.contract.PhasePorts.Page<Event> occurrences(SessionActor actor, String from, String to,
                                                               String cursor, int limit);

    Event occurrence(SessionActor actor, PosId series, PosId number);

    record Deleted(agendo.common.contract.PhasePorts.Ref target, PosId revision, String recycleItemId,
                   PosId recycleRevision) {}

    final class Failure extends agendo.common.http.BusinessRequest.Failure {
        public Failure(int status, String code, String message) {
            super(status, code, message);
        }
    }
}
