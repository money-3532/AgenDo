package agendo.relation.api;

import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.SessionActor;

import java.util.List;

public interface RelationModuleApi {
    void recordPurged(SessionActor actor, Ref removed);
    List<Ref> recycledReferences(SessionActor actor, Ref target);
}
