package agendo.relation.service;

import agendo.asset.service.AssetService;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.note.api.NoteModuleApi;
import agendo.relation.entity.Relation;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static agendo.common.http.BusinessRequest.*;

@Service
public class RelationService implements agendo.relation.api.RelationModuleApi {
    private final JdbcTemplate jdbc;
    private final AssetService assets;
    private final NoteModuleApi notes;
    private final java.util.Map<ResourceType, ReferenceOwner> owners;
    private final java.util.Map<ResourceType, ReferenceSnapshotReader> snapshots;

    public RelationService(JdbcTemplate jdbc, AssetService assets, NoteModuleApi notes,
                           List<TypedProvider<ReferenceOwner>> owners,
                           List<TypedProvider<ReferenceSnapshotReader>> snapshots) {
        this.jdbc = jdbc;
        this.assets = assets;
        this.notes = notes;
        this.owners = TypedProvider.index(owners);
        this.snapshots = TypedProvider.index(snapshots);
    }

    @Transactional
    public Saved create(SessionActor actor, Ref first, Ref second) {
        if (rank(first.type()) == rank(second.type())) throw validation();
        var left = rank(first.type()) < rank(second.type()) ? first : second;
        var right = left == first ? second : first;
        if (rank(left.type()) > 1) throw validation();
        lockEndpoints(actor, left, right);
        var existing = between(actor, left, right);
        if (!existing.isEmpty()) return new Saved(existing.get(0), false);
        jdbc.update("""
                INSERT INTO relation(user_id,left_kind,left_id,right_kind,right_id,created_at)
                VALUES (?,?,?,?,?,UTC_TIMESTAMP(3))
                """, actor.userId().toJdbc(), left.type().name(), left.id().toJdbc(),
                right.type().name(), right.id().toJdbc());
        return new Saved(between(actor, left, right).get(0), true);
    }

    private List<Relation> between(SessionActor actor, Ref left, Ref right) {
        return jdbc.query("""
                SELECT * FROM relation WHERE user_id=? AND left_kind=? AND left_id=? AND right_kind=? AND right_id=?
                """, (row, index) -> read(row), actor.userId().toJdbc(), left.type().name(), left.id().toJdbc(),
                right.type().name(), right.id().toJdbc());
    }

    @Transactional
    public Page<Entry> list(SessionActor actor, Ref target, int limit, String cursor) {
        if (target.type() == ResourceType.NOTE) notes.isRecycled(actor, target.id());
        else if (target.type() == ResourceType.ASSET) assets.isRecycled(actor, target.id());
        else snapshot(actor, target);
        boolean readingMissing = cursor != null && cursor.startsWith("m.");
        var rows = readingMissing ? List.<Relation>of()
                : forEndpoint(actor, target, limit + 1, cursor == null ? null : id(cursor));
        var entries = new java.util.ArrayList<Entry>();
        for (var row : rows.subList(0, Math.min(limit, rows.size()))) {
            boolean recycled = isRecycled(actor, otherEndpoint(target, row));
            entries.add(new Entry(row, recycled ? "IN_RECYCLE_BIN" : "ACTIVE", null));
        }
        if (rows.size() > limit) return new Page<>(entries, rows.get(limit - 1).id().decimal());
        var missingCursor = readingMissing ? id(cursor.substring(2)).toJdbc() : null;
        var remaining = limit - entries.size();
        var missing = jdbc.query("""
                SELECT id,former_target_kind FROM relation_missing WHERE user_id=? AND object_kind=? AND object_id=?
                  AND (? IS NULL OR id>?) ORDER BY id LIMIT ?
                """, (row, index) -> new Missing(PosId.fromJdbc(row.getBigDecimal(1)), kind(row.getString(2))),
                actor.userId().toJdbc(), target.type().name(), target.id().toJdbc(), missingCursor, missingCursor,
                remaining + 1);
        for (var row : missing.subList(0, Math.min(remaining, missing.size()))) {
            entries.add(new Entry(null, null, new Unavailable(row.type(), "PERMANENTLY_DELETED")));
        }
        String next = null;
        if (missing.size() > remaining) {
            next = remaining == 0 ? rows.get(rows.size() - 1).id().decimal()
                    : "m." + missing.get(remaining - 1).id().decimal();
        }
        return new Page<>(entries, next);
    }

    public ReferenceSnapshot snapshot(SessionActor actor, Ref target) {
        var provider = snapshots.get(target.type());
        if (provider == null) throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "关联对象的状态暂不可读");
        return provider.read(actor, target);
    }

    @Override
    public List<Ref> recycledReferences(SessionActor actor, Ref target) {
        var unavailable = new java.util.ArrayList<Ref>();
        PosId cursor = null;
        int pageSize = 100;
        List<Relation> page;
        do {
            page = forEndpoint(actor, target, pageSize, cursor);
            for (var row : page) {
                var other = otherEndpoint(target, row);
                if (isRecycled(actor, other)) unavailable.add(other);
                cursor = row.id();
            }
        } while (page.size() == pageSize);
        return List.copyOf(unavailable);
    }

    private static Ref otherEndpoint(Ref target, Relation relation) {
        return target.equals(relation.left()) ? relation.right() : relation.left();
    }

    private boolean isRecycled(SessionActor actor, Ref target) {
        return switch (target.type()) {
            case NOTE -> notes.isRecycled(actor, target.id());
            case ASSET -> assets.isRecycled(actor, target.id());
            default -> snapshot(actor, target).inRecycleBin();
        };
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void recordPurged(SessionActor actor, Ref removed) {
        for (boolean leftSide : List.of(true, false)) {
            var removedSide = leftSide ? "left" : "right";
            var remaining = leftSide ? "right" : "left";
            var condition = " WHERE user_id=? AND " + removedSide + "_kind=? AND " + removedSide + "_id=?";
            jdbc.update("INSERT INTO relation_missing(user_id,object_kind,object_id,former_target_kind,removed_at)"
                            + " SELECT user_id," + remaining + "_kind," + remaining + "_id,?,UTC_TIMESTAMP(3)"
                            + " FROM relation" + condition,
                    removed.type().name(), actor.userId().toJdbc(), removed.type().name(), removed.id().toJdbc());
            jdbc.update("DELETE FROM relation" + condition,
                    actor.userId().toJdbc(), removed.type().name(), removed.id().toJdbc());
        }
        jdbc.update("DELETE FROM relation_missing WHERE user_id=? AND object_kind=? AND object_id=?",
                actor.userId().toJdbc(), removed.type().name(), removed.id().toJdbc());
    }

    public List<Relation> forEndpoint(SessionActor actor, Ref target, int limit, PosId cursor) {
        var anchor = cursor == null ? null : cursor.toJdbc();
        return jdbc.query("""
                SELECT * FROM relation WHERE user_id=? AND ((left_kind=? AND left_id=?) OR (right_kind=? AND right_id=?))
                  AND (? IS NULL OR id>?) ORDER BY id LIMIT ?
                """, (row, index) -> read(row), actor.userId().toJdbc(), target.type().name(), target.id().toJdbc(),
                target.type().name(), target.id().toJdbc(), anchor, anchor, limit);
    }

    public boolean hasOtherLinks(SessionActor actor, Ref target, Set<PosId> excluded) {
        return forEndpoint(actor, target, excluded.size() + 1, null).stream()
                .anyMatch(link -> !excluded.contains(link.id()));
    }

    @Transactional
    public Relation delete(SessionActor actor, PosId id) {
        var current = ownRelation(actor, id, true).orElseThrow(agendo.common.http.BusinessRequest::missing);
        deleteRow(actor, id);
        return current;
    }

    public boolean canRemoveCreated(SessionActor actor, Relation expected) {
        return ownRelation(actor, expected.id(), false).filter(expected::equals).isPresent();
    }

    @Transactional
    public Relation removeCreated(SessionActor actor, Relation expected) {
        var current = ownRelation(actor, expected.id(), true).filter(expected::equals)
                .orElseThrow(agendo.common.http.BusinessRequest::conflict);
        deleteRow(actor, expected.id());
        return current;
    }

    public boolean canRestoreRemoved(SessionActor actor, Relation expected) {
        try {
            return isActive(actor, expected.left()) && isActive(actor, expected.right())
                    && ownRelation(actor, expected.id(), false).isEmpty()
                    && between(actor, expected.left(), expected.right()).isEmpty();
        } catch (Failure unavailable) {
            if (unavailable.status() == 404) return false;
            throw unavailable;
        } catch (AssetService.Failure unavailable) {
            if (unavailable.status().value() == 404) return false;
            throw unavailable;
        }
    }

    @Transactional
    public Relation restoreRemoved(SessionActor actor, Relation expected) {
        var left = expected.left();
        var right = expected.right();
        lockEndpoints(actor, left, right);
        if (!between(actor, left, right).isEmpty()) throw conflict();
        try {
            jdbc.update("""
                    INSERT INTO relation(id,user_id,left_kind,left_id,right_kind,right_id,created_at)
                    VALUES (?,?,?,?,?,?,UTC_TIMESTAMP(3))
                    """, expected.id().toJdbc(), actor.userId().toJdbc(), left.type().name(), left.id().toJdbc(),
                    right.type().name(), right.id().toJdbc());
        } catch (DuplicateKeyException changed) {
            throw conflict();
        }
        return expected;
    }

    private Optional<Relation> ownRelation(SessionActor actor, PosId id, boolean lock) {
        return jdbc.query("SELECT * FROM relation WHERE user_id=? AND id=?" + (lock ? " FOR UPDATE" : ""),
                (row, index) -> read(row), actor.userId().toJdbc(), id.toJdbc()).stream().findFirst();
    }

    private void deleteRow(SessionActor actor, PosId id) {
        if (jdbc.update("DELETE FROM relation WHERE user_id=? AND id=?", actor.userId().toJdbc(), id.toJdbc()) == 0) {
            throw missing();
        }
    }

    private boolean isActive(SessionActor actor, Ref target) {
        return switch (target.type()) {
            case ASSET -> !assets.isRecycled(actor, target.id());
            case NOTE -> !notes.isRecycled(actor, target.id());
            default -> !snapshot(actor, target).inRecycleBin();
        };
    }

    private void lockEndpoints(SessionActor actor, Ref left, Ref right) {
        if (right.type() == ResourceType.ASSET) {
            lock(actor, right);
            lock(actor, left);
        } else {
            lock(actor, left);
            lock(actor, right);
        }
    }

    private void lock(SessionActor actor, Ref target) {
        switch (target.type()) {
            case ASSET -> assets.lockActive(actor, target.id());
            case NOTE -> notes.lockActive(actor, target.id());
            default -> {
                var owner = owners.get(target.type());
                if (owner == null) throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "关联对象暂不可用");
                owner.lockActive(actor, target);
            }
        }
    }

    private static int rank(ResourceType type) {
        return switch (type) {
            case TODO -> 0;
            case CALENDAR_EVENT, CALENDAR_SERIES -> 1;
            case NOTE -> 2;
            case ASSET -> 3;
        };
    }

    private static Relation read(ResultSet row) throws SQLException {
        return new Relation(PosId.fromJdbc(row.getBigDecimal("id")),
                new Ref(kind(row.getString("left_kind")), PosId.fromJdbc(row.getBigDecimal("left_id"))),
                new Ref(kind(row.getString("right_kind")), PosId.fromJdbc(row.getBigDecimal("right_id"))));
    }

    private static ResourceType kind(String kind) {
        return "CALENDAR".equals(kind) ? ResourceType.CALENDAR_EVENT : ResourceType.valueOf(kind);
    }

    public record Saved(Relation relation, boolean created) {}
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record Entry(Relation relation, String otherEndpointState, Unavailable unavailable) {}
    public record Unavailable(ResourceType type, String reason) {}
    private record Missing(PosId id, ResourceType type) {}
}
