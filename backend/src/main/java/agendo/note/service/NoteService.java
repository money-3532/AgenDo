package agendo.note.service;

import agendo.common.contract.PhasePorts.Page;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.RecycleItem;
import agendo.common.contract.PhasePorts.Restored;
import agendo.common.contract.PhasePorts.OwnedSearch;
import agendo.common.contract.PhasePorts.SearchFilter;
import agendo.common.contract.PhasePorts.SearchHit;
import agendo.common.contract.PosId;
import agendo.note.entity.Note;
import agendo.note.entity.NoteBody;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;

import static agendo.common.http.BusinessRequest.*;

@Service
public class NoteService implements OwnedSearch, agendo.note.api.NoteModuleApi {
    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public NoteService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Note create(SessionActor actor, JsonNode command, NoteBody body) {
        NoteBody.keys(command, Set.of("title", "body"));
        var title = text(command.path("title"), 200);
        jdbc.update("""
                INSERT INTO note(user_id,title,content,content_text,attachment_ids,created_at,updated_at)
                VALUES (?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, actor.userId().toJdbc(), title, json.writeValueAsString(body.json()), body.text(),
                json.writeValueAsString(body.attachments()));
        var id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", java.math.BigDecimal.class);
        return read(actor, PosId.fromJdbc(id));
    }

    public Note read(SessionActor actor, PosId id) {
        return active(actor, id, false);
    }

    public void lockActive(SessionActor actor, PosId id) {
        active(actor, id, true);
    }

    @Transactional
    public Note update(SessionActor actor, PosId noteId, JsonNode command, NoteBody body) {
        NoteBody.keys(command, Set.of("revision", "title", "body"));
        if (command.size() < 2) throw invalid();
        var revision = id(command.path("revision"));
        var previous = active(actor, noteId, true);
        if (!previous.revision().equals(revision)) throw conflict();
        var title = command.has("title") ? text(command.path("title"), 200) : previous.title();
        if (previous.title().equals(title) && previous.body().equals(body.json())) return previous;
        jdbc.update("""
                UPDATE note SET title=?,content=?,content_text=?,attachment_ids=?,updated_at=UTC_TIMESTAMP(3),
                    revision=revision+1 WHERE user_id=? AND id=?
                """, title, json.writeValueAsString(body.json()), body.text(), json.writeValueAsString(body.attachments()),
                actor.userId().toJdbc(), noteId.toJdbc());
        return read(actor, noteId);
    }

    public Page<Note> list(SessionActor actor, String q, int limit, String cursor) {
        String term = q == null ? null : text(q, 200);
        var anchor = cursor == null ? null : id(cursor).toJdbc();
        var rows = jdbc.query("""
                SELECT n.id,n.revision,n.title,n.content FROM note n
                LEFT JOIN note p ON p.user_id=n.user_id AND p.id=?
                WHERE n.user_id=? AND n.deleted_at IS NULL
                  AND (? IS NULL OR LOCATE(?,n.title)>0 OR LOCATE(?,n.content_text)>0)
                  AND (? IS NULL OR (n.updated_at,n.id)<(p.updated_at,p.id))
                ORDER BY n.updated_at DESC,n.id DESC LIMIT ?
                """, (row, index) -> note(row), anchor, actor.userId().toJdbc(), term, term, term, anchor, limit + 1);
        return new Page<>(rows.subList(0, Math.min(limit, rows.size())),
                rows.size() > limit ? rows.get(limit - 1).id().decimal() : null);
    }

    @Override
    public Page<SearchHit> search(SessionActor actor, SearchFilter filter) {
        var notes = list(actor, filter.q(), filter.limit(), filter.cursor());
        return new Page<>(notes.items().stream().map(note -> {
            var text = NoteBody.parse(note.body()).text();
            int end = text.offsetByCodePoints(0, Math.min(160, text.codePointCount(0, text.length())));
            return new SearchHit(target(note.id()), note.title(), text.isBlank() ? null : text.substring(0, end), null);
        }).toList(), notes.nextCursor());
    }

    @Transactional
    public Deleted delete(SessionActor actor, PosId noteId, PosId revision) {
        var previous = active(actor, noteId, true);
        if (!previous.revision().equals(revision)) throw conflict();
        jdbc.update("""
                UPDATE note SET deleted_at=UTC_TIMESTAMP(3),revision=revision+1 WHERE user_id=? AND id=?
                """, actor.userId().toJdbc(), noteId.toJdbc());
        var deleted = owned(actor, noteId, false, true);
        return new Deleted(target(noteId), deleted.revision(), noteId, deleted.revision());
    }

    public Note readIncludingRecycled(SessionActor actor, PosId noteId) {
        return owned(actor, noteId, false, true);
    }

    public Page<RecycleItem> recycled(SessionActor actor, int limit, PosId cursor) {
        var anchor = cursor == null ? null : cursor.toJdbc();
        var rows = jdbc.query("""
                SELECT n.id,n.revision,n.title,n.deleted_at FROM note n
                LEFT JOIN note p ON p.id=? AND p.user_id=n.user_id
                WHERE n.user_id=? AND n.deleted_at IS NOT NULL AND (? IS NULL OR (n.deleted_at,n.id)<(p.deleted_at,p.id))
                ORDER BY n.deleted_at DESC,n.id DESC LIMIT ?
                """, (row, index) -> {
            var itemId = PosId.fromJdbc(row.getBigDecimal("id"));
            var time = row.getObject("deleted_at", java.time.LocalDateTime.class);
            return new RecycleItem(itemId.decimal(), target(itemId), PosId.fromJdbc(row.getBigDecimal("revision")),
                    row.getString("title"), time.toInstant(java.time.ZoneOffset.UTC), null, null);
        }, anchor, actor.userId().toJdbc(), anchor, limit + 1);
        return new Page<>(rows.subList(0, Math.min(limit, rows.size())), rows.size() > limit ? rows.get(limit - 1).id() : null);
    }

    public Restored restore(SessionActor actor, PosId id, PosId revision) {
        checkRecycled(actor, id, revision);
        jdbc.update("""
                UPDATE note SET deleted_at=NULL,updated_at=UTC_TIMESTAMP(3),revision=revision+1 WHERE user_id=? AND id=?
                """, actor.userId().toJdbc(), id.toJdbc());
        return new Restored(target(id), read(actor, id).revision(), java.util.List.of());
    }

    public void checkRecycled(SessionActor actor, PosId id, PosId revision) {
        var found = jdbc.query("""
                SELECT revision FROM note WHERE user_id=? AND id=? AND deleted_at IS NOT NULL FOR UPDATE
                """, (row, index) -> PosId.fromJdbc(row.getBigDecimal(1)), actor.userId().toJdbc(), id.toJdbc());
        if (found.isEmpty()) throw missing();
        if (!found.get(0).equals(revision)) throw conflict();
    }

    public void removeRecycled(SessionActor actor, PosId id) {
        jdbc.update("DELETE FROM note WHERE user_id=? AND id=? AND deleted_at IS NOT NULL",
                actor.userId().toJdbc(), id.toJdbc());
    }

    public boolean isRecycled(SessionActor actor, PosId id) {
        return jdbc.query("SELECT deleted_at IS NOT NULL FROM note WHERE user_id=? AND id=?",
                (row, index) -> row.getBoolean(1), actor.userId().toJdbc(), id.toJdbc())
                .stream().findFirst().orElseThrow(agendo.common.http.BusinessRequest::missing);
    }

    public java.util.List<AttachmentReference> references(SessionActor actor, PosId assetId, int limit, PosId cursor) {
        var anchor = cursor == null ? null : cursor.toJdbc();
        return jdbc.query("""
                SELECT id,revision,deleted_at IS NOT NULL FROM note
                WHERE user_id=? AND JSON_CONTAINS(attachment_ids,JSON_QUOTE(?))
                  AND (? IS NULL OR id>?) ORDER BY id LIMIT ?
                """, (row, index) -> new AttachmentReference(PosId.fromJdbc(row.getBigDecimal(1)),
                PosId.fromJdbc(row.getBigDecimal(2)), row.getBoolean(3)),
                actor.userId().toJdbc(), assetId.decimal(), anchor, anchor, limit);
    }

    @Transactional
    public Detached detach(SessionActor actor, PosId noteId, PosId assetId, PosId revision) {
        var previous = owned(actor, noteId, true, true);
        if (!previous.revision().equals(revision)) throw conflict();
        var nodes = json.createArrayNode();
        for (var item : previous.body()) {
            if (!"ATTACHMENT".equals(item.path("type").asString())
                    || !assetId.decimal().equals(item.path("assetId").asString())) nodes.add(item);
        }
        if (nodes.size() == previous.body().size()) return new Detached(target(noteId), revision, false);
        var body = NoteBody.parse(nodes);
        jdbc.update("""
                UPDATE note SET content=?,content_text=?,attachment_ids=?,updated_at=UTC_TIMESTAMP(3),
                  revision=revision+1 WHERE user_id=? AND id=?
                """, json.writeValueAsString(nodes), body.text(), json.writeValueAsString(body.attachments()),
                actor.userId().toJdbc(), noteId.toJdbc());
        return new Detached(target(noteId), owned(actor, noteId, false, true).revision(), true);
    }

    private static agendo.common.contract.PhasePorts.Ref target(PosId id) {
        return new agendo.common.contract.PhasePorts.Ref(agendo.common.contract.PhasePorts.ResourceType.NOTE, id);
    }

    public record Deleted(agendo.common.contract.PhasePorts.Ref target, PosId revision,
                          PosId recycleItemId, PosId recycleRevision) {}
    public record Detached(agendo.common.contract.PhasePorts.Ref target, PosId revision, boolean changed) {}

    private Note active(SessionActor actor, PosId id, boolean lock) {
        return owned(actor, id, lock, false);
    }

    private Note owned(SessionActor actor, PosId id, boolean lock, boolean includeRecycled) {
        return jdbc.query("""
                        SELECT id,revision,title,content FROM note WHERE user_id=? AND id=?
                        """ + (includeRecycled ? "" : " AND deleted_at IS NULL") + (lock ? " FOR UPDATE" : ""),
                (row, index) -> note(row), actor.userId().toJdbc(), id.toJdbc())
                .stream().findFirst().orElseThrow(agendo.common.http.BusinessRequest::missing);
    }

    private Note note(ResultSet row) throws SQLException {
        var body = row.getString("content");
        return new Note(PosId.fromJdbc(row.getBigDecimal("id")), PosId.fromJdbc(row.getBigDecimal("revision")),
                row.getString("title"), body == null ? json.createArrayNode() : json.readTree(body));
    }

}
