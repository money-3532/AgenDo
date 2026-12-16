package agendo.application.usecase.asset;

import agendo.asset.service.AssetService;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.note.api.NoteModuleApi;
import agendo.relation.service.RelationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Set;

import static agendo.common.http.BusinessRequest.*;

@Service
public class GuardAssetDeletion {
    private final AssetService assets;
    private final NoteModuleApi notes;
    private final RelationService relations;

    public GuardAssetDeletion(AssetService assets, NoteModuleApi notes, RelationService relations) {
        this.assets = assets;
        this.notes = notes;
        this.relations = relations;
    }

    @Transactional
    public Deleted recycle(SessionActor actor, PosId assetId, PosId revision) {
        assets.lockActive(actor, assetId);
        if (!assets.details(actor, assetId).revision().equals(revision)) throw conflict();
        ensureUnreferenced(actor, assetId);
        var updated = assets.recycleActive(actor, assetId, revision);
        return new Deleted(target(assetId), updated, assetId, updated);
    }

    public boolean canRecycle(SessionActor actor, PosId assetId, PosId revision, Set<PosId> plannedUnlinks) {
        try {
            return assets.details(actor, assetId).revision().equals(revision)
                    && notes.references(actor, assetId, 1, null).isEmpty()
                    && !relations.hasOtherLinks(actor, target(assetId), plannedUnlinks);
        } catch (AssetService.Failure missing) {
            if ("RESOURCE_NOT_FOUND".equals(missing.code())) return false;
            throw missing;
        }
    }

    public void ensureUnreferenced(SessionActor actor, PosId assetId) {
        if (!unreferenced(actor, assetId)) {
            throw new Failure(409, "ASSET_IN_USE", "请先解除文件引用");
        }
    }

    private boolean unreferenced(SessionActor actor, PosId assetId) {
        return notes.references(actor, assetId, 1, null).isEmpty()
                && !relations.hasOtherLinks(actor, target(assetId), Set.of());
    }

    public Page<Map<String, Object>> references(SessionActor actor, PosId assetId, int limit, String cursor) {
        assets.isRecycled(actor, assetId);
        boolean readingNotes = cursor != null && cursor.startsWith("n.");
        var links = readingNotes ? java.util.List.<agendo.relation.entity.Relation>of()
                : relations.forEndpoint(actor, target(assetId), limit + 1, cursor == null ? null : id(cursor));
        var items = new java.util.ArrayList<Map<String, Object>>();
        for (var link : links.subList(0, Math.min(links.size(), limit))) {
            var source = link.left();
            var state = relations.snapshot(actor, source);
            items.add(Map.of("kind", "RELATION", "ref", source, "inRecycleBin", state.inRecycleBin(),
                    "revision", state.revision(), "relationId", link.id()));
        }
        if (links.size() > limit) return new Page<>(items, links.get(limit - 1).id().decimal());
        int remaining = limit - items.size();
        var rows = notes.references(actor, assetId, remaining + 1, readingNotes ? id(cursor.substring(2)) : null);
        for (var row : rows.subList(0, Math.min(rows.size(), remaining))) {
            items.add(Map.of("kind", "NOTE_ATTACHMENT", "ref", new Ref(ResourceType.NOTE, row.id()),
                    "inRecycleBin", row.inRecycleBin(), "revision", row.revision()));
        }
        String next = null;
        if (rows.size() > remaining) next = remaining == 0 ? links.get(links.size() - 1).id().decimal()
                : "n." + rows.get(remaining - 1).id().decimal();
        return new Page<>(items, next);
    }

    private static Ref target(PosId assetId) {
        return new Ref(ResourceType.ASSET, assetId);
    }

    public record Deleted(Ref target, PosId revision, PosId recycleItemId, PosId recycleRevision) {}
}
