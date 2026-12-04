package agendo.note.entity;

import agendo.common.contract.PosId;
import tools.jackson.databind.JsonNode;

public record Note(PosId id, PosId revision, String title, JsonNode body) {}
