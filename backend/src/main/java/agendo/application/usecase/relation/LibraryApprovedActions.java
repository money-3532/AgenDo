package agendo.application.usecase.relation;

import agendo.application.usecase.note.WriteNoteWithAttachments;
import agendo.asset.entity.Asset;
import agendo.asset.service.AssetService;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.note.entity.Note;
import agendo.note.service.NoteService;
import agendo.relation.service.RelationService;
import com.fasterxml.jackson.annotation.JsonCreator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.UUID;

import static agendo.common.http.BusinessRequest.*;

@Configuration(proxyBeanMethods = false)
public class LibraryApprovedActions {
    private final SessionAccess sessions;

    public LibraryApprovedActions(SessionAccess sessions) {
        this.sessions = sessions;
    }

    @Bean
    ActionBinding<CreateNote, Note> approvedNoteCreate(WriteNoteWithAttachments notes) {
        return binding(Action.NOTE_CREATE, CreateNote.class, Note.class,
                (actor, payload) -> notes.create(actor, payload.fields()));
    }

    @Bean
    ActionBinding<Patch, Note> approvedNoteUpdate(WriteNoteWithAttachments notes) {
        return binding(Action.NOTE_UPDATE, Patch.class, Note.class,
                (actor, payload) -> notes.update(actor, required(payload.id()), changes(payload)));
    }

    @Bean
    ActionBinding<Delete, NoteService.Deleted> approvedNoteDelete(NoteService notes) {
        return binding(Action.NOTE_DELETE, Delete.class, NoteService.Deleted.class,
                (actor, payload) -> notes.delete(actor, required(payload.id()), required(payload.revision())));
    }

    @Bean
    ActionBinding<SaveAsset, Asset> approvedAssetSave(AssetService assets) {
        return binding(Action.ASSET_SAVE, SaveAsset.class, Asset.class,
                (actor, payload) -> {
                    if (payload.uploadId() == null) throw invalid();
                    return assets.publishVerifiedStage(actor, payload.uploadId(), payload.displayName(),
                            payload.purpose(), payload.keywords() == null ? List.of() : payload.keywords(),
                            Boolean.TRUE.equals(payload.inLibrary()));
                });
    }

    @Bean
    ActionBinding<Patch, Asset> approvedAssetUpdate(AssetService assets) {
        return binding(Action.ASSET_UPDATE, Patch.class, Asset.class,
                (actor, payload) -> assets.update(actor, required(payload.id()), changes(payload)));
    }

    @Bean
    ActionBinding<CreateRelation, RelationResult> approvedRelationCreate(RelationService relations) {
        return binding(Action.RELATION_CREATE, CreateRelation.class, RelationResult.class, (actor, payload) -> {
            var saved = relations.create(actor, reference(payload.left()), reference(payload.right()));
            var relation = saved.relation();
            return new RelationResult(relation.id(), relation.left(), relation.right(), saved.created());
        });
    }

    @Bean
    ActionBinding<DeleteRelation, RelationResult> approvedRelationDelete(RelationService relations) {
        return binding(Action.RELATION_DELETE, DeleteRelation.class, RelationResult.class, (actor, payload) -> {
            var removed = relations.delete(actor, required(payload.id()));
            return new RelationResult(removed.id(), removed.left(), removed.right(), true);
        });
    }

    private <A,R> ActionBinding<A,R> binding(Action action, Class<A> payload, Class<R> response,
                                             ApprovedAction<A,R> implementation) {
        return new ActionBinding<>(action, payload, response, (actor, command) -> {
            if (!sessions.isAuthorized(actor)) throw new Failure(401, "AUTH_REQUIRED", "会话已失效");
            return implementation.apply(actor, command);
        });
    }

    private static ObjectNode changes(Patch payload) {
        if (!(payload.changes() instanceof ObjectNode changes) || changes.isEmpty() || changes.has("revision")) {
            throw invalid();
        }
        return changes.deepCopy().put("revision", required(payload.revision()).decimal());
    }

    private static PosId required(PosId id) {
        if (id == null) throw invalid();
        return id;
    }

    private static Ref reference(Ref ref) {
        if (ref == null || ref.type() == null || ref.id() == null) throw invalid();
        return ref;
    }

    public record CreateNote(JsonNode fields) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public CreateNote {}
    }

    public record Patch(PosId id, PosId revision, JsonNode changes) {}
    public record Delete(PosId id, PosId revision) {}
    public record SaveAsset(UUID uploadId, String displayName, String purpose, List<String> keywords, Boolean inLibrary) {}
    public record CreateRelation(Ref left, Ref right) {}
    public record RelationResult(PosId id, Ref left, Ref right, boolean changed) {}
    public record DeleteRelation(PosId id) {}
}
