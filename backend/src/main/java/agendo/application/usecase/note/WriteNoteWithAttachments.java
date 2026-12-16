package agendo.application.usecase.note;

import agendo.asset.api.AssetModuleApi;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import agendo.note.entity.Note;
import agendo.note.entity.NoteBody;
import agendo.note.service.NoteService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.Comparator;
import java.util.stream.Stream;

import static agendo.common.http.BusinessRequest.*;

@Service
public class WriteNoteWithAttachments {
    private final AssetModuleApi assets;
    private final NoteService notes;

    public WriteNoteWithAttachments(AssetModuleApi assets, NoteService notes) {
        this.assets = assets;
        this.notes = notes;
    }

    @Transactional
    public Note create(SessionActor actor, JsonNode command) {
        var body = NoteBody.parse(command.path("body"));
        lock(actor, Stream.of(body.attachments()));
        return notes.create(actor, command, body);
    }

    @Transactional
    public Note update(SessionActor actor, PosId noteId, JsonNode command) {
        var revision = id(command.path("revision"));
        var existing = notes.read(actor, noteId);
        if (!existing.revision().equals(revision)) throw conflict();
        var oldBody = NoteBody.parse(existing.body());
        var newBody = command.has("body") ? NoteBody.parse(command.path("body")) : oldBody;
        lock(actor, Stream.of(oldBody.attachments(), newBody.attachments()));
        return notes.update(actor, noteId, command, newBody);
    }

    private void lock(SessionActor actor, Stream<java.util.List<PosId>> groups) {
        groups.flatMap(Collection::stream).distinct()
                .sorted(Comparator.comparing(PosId::toJdbc)).forEach(id -> assets.lockActive(actor, id));
    }

    @Transactional
    public NoteService.Detached detach(SessionActor actor, PosId noteId, PosId assetId, PosId revision) {
        var note = notes.readIncludingRecycled(actor, noteId);
        if (!note.revision().equals(revision)) throw conflict();
        if (NoteBody.parse(note.body()).attachments().contains(assetId)) assets.lockActive(actor, assetId);
        return notes.detach(actor, noteId, assetId, revision);
    }
}
