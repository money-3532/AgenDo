package agendo.user.api;

import agendo.common.contract.PhasePorts.SessionAccess;
import agendo.common.contract.PosId;

public interface UserModuleApi extends SessionAccess {
    boolean lockEnabledAccount(PosId userId);
}
