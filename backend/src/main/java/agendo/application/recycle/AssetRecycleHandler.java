package agendo.application.recycle;

import agendo.application.usecase.asset.GuardAssetDeletion;
import agendo.asset.service.AssetService;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

import static agendo.common.http.BusinessRequest.id;

@Service
class AssetRecycleHandler implements OwnedRecycle {
    private final AssetService assets;
    private final GuardAssetDeletion guard;

    AssetRecycleHandler(AssetService assets, GuardAssetDeletion guard) {
        this.assets = assets;
        this.guard = guard;
    }

    @Override
    public Page<RecycleItem> list(SessionActor actor, ListFilter filter) {
        return assets.recycled(actor, filter.limit(), filter.cursor() == null ? null : id(filter.cursor()));
    }

    @Transactional
    @Override
    public Restored restore(SessionActor actor, RecycleKey key, PosId revision) {
        var asset = id(key.itemId());
        assets.lockRecycled(actor, asset, revision);
        return new Restored(new Ref(ResourceType.ASSET, asset), assets.restoreRecycled(actor, asset), List.of());
    }

    @Transactional
    @Override
    public PurgeOutcome purge(SessionActor actor, RecycleKey key, PosId revision) {
        var asset = id(key.itemId());
        assets.lockRecycled(actor, asset, revision);
        guard.ensureUnreferenced(actor, asset);
        assets.queuePurge(actor, asset);
        return new PurgeOutcome(Optional.of(new Purging(new Ref(ResourceType.ASSET, asset), "DELETING")));
    }
}
