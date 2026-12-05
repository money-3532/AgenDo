package agendo.application.recycle;

import agendo.asset.api.AssetModuleApi;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.note.entity.NoteBody;
import agendo.note.service.NoteService;
import agendo.relation.api.RelationModuleApi;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;

import static agendo.common.http.BusinessRequest.*;

@Service
class NoteRecycleHandler implements OwnedRecycle {
    private final NoteService notes;
    private final AssetModuleApi assets;
    private final RelationModuleApi relations;

    NoteRecycleHandler(NoteService notes, AssetModuleApi assets, RelationModuleApi relations) {
        this.notes = notes;
        this.assets = assets;
        this.relations = relations;
    }

    @Override
    public Page<RecycleItem> list(SessionActor actor, ListFilter filter) {
        return notes.recycled(actor, filter.limit(), filter.cursor() == null ? null : id(filter.cursor()));
    }

    boolean matchesRecycled(SessionActor actor, PosId id, PosId revision) {
        return notes.isRecycled(actor, id) && notes.readIncludingRecycled(actor, id).revision().equals(revision);
    }

    @Override
    @Transactional
    public Restored restore(SessionActor actor, RecycleKey key, PosId revision) {
        var id = id(key.itemId());
        var note = notes.readIncludingRecycled(actor, id);
        if (!note.revision().equals(revision)) throw conflict();
        NoteBody.parse(note.body()).attachments().stream().sorted(Comparator.comparing(PosId::toJdbc))
                .forEach(asset -> assets.lockActive(actor, asset));
        return notes.restore(actor, id, revision);
    }

    @Override
    @Transactional
    public PurgeOutcome purge(SessionActor actor, RecycleKey key, PosId revision) {
        var noteId = id(key.itemId());
        var note = notes.readIncludingRecycled(actor, noteId);
        if (!note.revision().equals(revision)) throw conflict();
        NoteBody.parse(note.body()).attachments().stream().sorted(Comparator.comparing(PosId::toJdbc))
                .forEach(asset -> assets.lockActive(actor, asset));
        notes.checkRecycled(actor, noteId, revision);
        relations.recordPurged(actor, new Ref(ResourceType.NOTE, noteId));
        notes.removeRecycled(actor, noteId);
        return new PurgeOutcome(java.util.Optional.empty());
    }
}
