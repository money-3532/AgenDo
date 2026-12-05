package agendo.user.entity;

import agendo.common.contract.PosId;

public record UserAccount(PosId id, String username, String passwordHash, boolean enabled) {}
