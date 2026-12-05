package agendo.user.entity;

import agendo.common.contract.PhasePorts.SessionActor;

import java.time.Instant;

public record UserSession(SessionActor actor, String username, Instant expiresAt) {}
