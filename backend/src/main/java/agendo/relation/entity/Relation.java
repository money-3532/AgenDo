package agendo.relation.entity;

import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PosId;

public record Relation(PosId id, Ref left, Ref right) {}
