package agendo.application.recycle;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.common.http.BusinessRequest.Failure;
import agendo.calendar.service.CalendarRecycleHandler;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class RecycleService {
    private final NoteRecycleHandler notes;
    private final AssetRecycleHandler assets;
    private final Map<ResourceType, OwnedRecycle> owners;
    private final Map<ResourceType, ReferenceSnapshotReader> snapshots;
    private final CalendarRecycleHandler calendar;

    RecycleService(NoteRecycleHandler notes, AssetRecycleHandler assets, List<TypedProvider<OwnedRecycle>> owners,
                   List<TypedProvider<ReferenceSnapshotReader>> snapshots, CalendarRecycleHandler calendar) {
        this.notes = notes;
        this.assets = assets;
        this.owners = TypedProvider.index(owners);
        this.snapshots = TypedProvider.index(snapshots);
        this.calendar = calendar;
    }

    public Page<RecycleItem> list(SessionActor actor, ResourceType type, int limit, String cursor) {
        return owner(type).list(actor, new ListFilter(List.of(type), limit, cursor));
    }

    public boolean canRestoreOriginal(SessionActor actor, Ref target, PosId revision) {
        try {
            if (target.type() == ResourceType.NOTE) return notes.matchesRecycled(actor, target.id(), revision);
            var reader = snapshots.get(target.type());
            if (reader == null) return false;
            var state = reader.read(actor, target);
            return revision.equals(state.revision())
                    && (target.type() == ResourceType.CALENDAR_SERIES || state.inRecycleBin());
        } catch (Failure unavailable) {
            if (unavailable.status() == 404) return false;
            throw unavailable;
        }
    }

    public Restored restoreOriginal(SessionActor actor, RecycleKey key, PosId recycleRevision, PosId revision) {
        if (key.type() == ResourceType.CALENDAR_SERIES) {
            return calendar.restoreAtRevision(actor, key, recycleRevision, revision);
        }
        return owner(key.type()).restore(actor, key, recycleRevision);
    }

    OwnedRecycle owner(ResourceType type) {
        if (type == ResourceType.NOTE) return notes;
        if (type == ResourceType.ASSET) return assets;
        var owner = owners.get(type);
        if (owner == null) throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "此类回收项暂不可用");
        return owner;
    }
}
