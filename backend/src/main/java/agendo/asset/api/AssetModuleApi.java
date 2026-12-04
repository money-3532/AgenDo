package agendo.asset.api;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;

public interface AssetModuleApi {
    void lockActive(SessionActor actor, PosId assetId);
}
