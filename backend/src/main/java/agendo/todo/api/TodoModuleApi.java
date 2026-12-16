package agendo.todo.api;

import agendo.common.contract.PhasePorts.TodoOwner;
import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.ReferenceOwner;
import agendo.common.contract.PhasePorts.ListFilter;
import agendo.common.contract.PhasePorts.Page;
import agendo.common.contract.PhasePorts.RecycleItem;
import agendo.common.contract.PhasePorts.Restored;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;

public interface TodoModuleApi extends TodoOwner, ReferenceOwner {
    Page<RecycleItem> listRecycled(SessionActor actor, ListFilter filter);
    Restored restore(SessionActor actor, PosId id, PosId revision);
    void lockRecycled(SessionActor actor, PosId id, PosId revision);
    void removeRecycled(SessionActor actor, PosId id);

    record Deleted(Ref target, PosId revision, String recycleItemId, PosId recycleRevision) {}
    final class Failure extends agendo.common.http.BusinessRequest.Failure {
        public Failure(int status, String code, String message) {
            super(status, code, message);
        }
    }
}
