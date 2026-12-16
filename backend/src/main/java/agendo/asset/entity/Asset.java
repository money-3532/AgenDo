package agendo.asset.entity;

import agendo.common.contract.PosId;
import java.time.OffsetDateTime;
import java.util.List;

public record Asset(PosId id, PosId revision, String fileName, String mediaType, long sizeBytes,
                    String displayName, String purpose, List<String> keywords, boolean inLibrary,
                    OffsetDateTime uploadedAt) {}
