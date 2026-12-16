package agendo.asset.entity;

import java.time.OffsetDateTime;
import java.util.UUID;

public record AssetStage(UUID id, String fileName, String mediaType, long sizeBytes,
                         OffsetDateTime expiresAt, UUID interactionId) {}
