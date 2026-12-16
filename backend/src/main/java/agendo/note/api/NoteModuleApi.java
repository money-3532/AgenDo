package agendo.note.api;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;

import java.util.List;

public interface NoteModuleApi {
    void lockActive(SessionActor actor, PosId id);
    boolean isRecycled(SessionActor actor, PosId id);
    List<AttachmentReference> references(SessionActor actor, PosId assetId, int limit, PosId cursor);

    record AttachmentReference(PosId id, PosId revision, boolean inRecycleBin) {}
}
