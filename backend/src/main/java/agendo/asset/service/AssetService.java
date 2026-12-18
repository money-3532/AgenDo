package agendo.asset.service;

import agendo.asset.entity.Asset;
import agendo.asset.entity.AssetStage;
import agendo.asset.storage.AssetStore;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.SessionAccess;
import agendo.common.contract.PhasePorts.StagedAssetReader;
import agendo.common.contract.PhasePorts.SavedAssetReader;
import agendo.common.contract.PhasePorts.StagedInput;
import agendo.common.contract.PosId;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

@Service
public class AssetService implements StagedAssetReader, SavedAssetReader, agendo.asset.api.AssetModuleApi {
    public static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
    private static final long MAX_STAGED_BYTES = 50L * 1024 * 1024;
    private static final ZoneOffset BUSINESS_OFFSET = ZoneOffset.ofHours(8);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final AssetStore store;
    private final Clock clock;
    private final SessionAccess sessions;
    private final JsonMapper json = JsonMapper.builder().build();

    public AssetService(JdbcTemplate jdbc, TransactionTemplate transaction, AssetStore store, SessionAccess sessions,
                        org.springframework.beans.factory.ObjectProvider<Clock> clocks) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.store = store;
        this.sessions = sessions;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    public AssetStage stage(SessionActor actor, String name, UUID interactionId, byte[] bytes) {
        if (bytes.length > MAX_FILE_BYTES) {
            throw new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_TOO_LARGE");
        }
        if (bytes.length == 0 || name == null || name.isBlank()
                || name.codePointCount(0, name.length()) > 255 || name.equals(".") || name.equals("..")
                || name.codePoints().anyMatch(ch -> ch == '/' || ch == '\\' || Character.isISOControl(ch))) {
            throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        String mediaType = mediaType(name, bytes);
        UUID id = UUID.randomUUID();
        Instant now = now();
        Instant expires = now.plus(24, ChronoUnit.HOURS);
        String key = id.toString();
        transaction.executeWithoutResult(status -> {
            lockActor(actor);
            long stagedBytes = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(file_size), 0) FROM asset_stage WHERE session_id = ? AND expires_at > ?
                      AND status IN ('READY','UPLOADING')
                    """, Long.class, binary(actor.sessionId()), utc(now));
            if (stagedBytes + bytes.length > MAX_STAGED_BYTES) {
                throw new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "UPLOAD_LIMIT_REACHED");
            }
            jdbc.update("""
                    INSERT INTO asset_stage(id,user_id,interaction_id,object_key,status,expires_at,
                        session_id,original_filename,mime_type,file_size)
                    VALUES (?,?,?,?,'UPLOADING',?,?,?,?,?)
                    """, binary(id), actor.userId().toJdbc(), interactionId == null ? null : binary(interactionId),
                    key, utc(expires), binary(actor.sessionId()), name, mediaType, bytes.length);
        });
        try {
            writeReadable(id, bytes);
        } catch (Failure failure) {
            jdbc.update("UPDATE asset_stage SET status='CLEANING' WHERE id=?", binary(id));
            throw failure;
        }
        jdbc.update("UPDATE asset_stage SET status='READY' WHERE id=? AND status='UPLOADING'", binary(id));
        return new AssetStage(id, name, mediaType, bytes.length, expires.atOffset(BUSINESS_OFFSET), interactionId);
    }

    public void release(SessionActor actor, UUID uploadId) {
        int changed = jdbc.update("""
                UPDATE asset_stage SET status='CLEANING' WHERE id=? AND user_id=? AND session_id=?
                 AND status='READY' AND expires_at>?
                """, binary(uploadId), actor.userId().toJdbc(), binary(actor.sessionId()), utc(now()));
        if (changed == 0) throw notFound();
        removeStage(uploadId);
    }

    @Override
    public StagedInput open(SessionActor actor, UUID interactionId, UUID uploadId) {
        if (!sessions.isAuthorized(actor) || interactionId == null) throw new NoSuchElementException();
        var staged = jdbc.query("""
                SELECT original_filename,mime_type,file_size FROM asset_stage
                WHERE id=? AND user_id=? AND session_id=? AND interaction_id=? AND status='READY' AND expires_at>?
                """, (row, index) -> new Staged(row.getString(1), row.getString(2), row.getLong(3)),
                binary(uploadId), actor.userId().toJdbc(), binary(actor.sessionId()), binary(interactionId), utc(now()))
                .stream().findFirst().orElseThrow();
        try {
            return new StagedInput(staged.mediaType(), staged.size(), store.open(uploadId));
        } catch (IOException inaccessible) {
            throw new IllegalStateException("Unable to read staged input", inaccessible);
        }
    }

    @Override
    public StagedInput openSaved(SessionActor actor, PosId id) {
        if (!sessions.isAuthorized(actor)) throw new NoSuchElementException();
        try {
            var content = content(actor, id);
            return new StagedInput(content.mediaType(), content.bytes().length,
                    new ByteArrayInputStream(content.bytes()));
        } catch (Failure unavailable) {
            if (unavailable.status() == HttpStatus.NOT_FOUND) throw new NoSuchElementException();
            throw new IllegalStateException("Unable to read saved input", unavailable);
        }
    }

    private void removeStage(UUID id) {
        try {
            store.remove(id);
            jdbc.update("DELETE FROM asset_stage WHERE id=? AND status='CLEANING'", binary(id));
        } catch (IOException failedRemoval) {
            // Keep the cleanup record so the background pass can retry the object removal.
            org.slf4j.LoggerFactory.getLogger(AssetService.class).warn("Could not remove staged object {}", id,
                    failedRemoval);
        }
    }

    void cleanTemporaryFiles() {
        var cutoff = utc(now());
        var ids = jdbc.queryForList("""
                SELECT BIN_TO_UUID(id) FROM asset_stage WHERE session_id IS NOT NULL
                  AND (status='CLEANING' OR expires_at<=?) ORDER BY expires_at,id LIMIT 100
                """, String.class, cutoff);
        for (String value : ids) {
            UUID id = UUID.fromString(value);
            int claimed = jdbc.update("""
                    UPDATE asset_stage SET status='CLEANING' WHERE id=? AND expires_at<=?
                    """, binary(id), cutoff);
            if (claimed > 0 || Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM asset_stage WHERE id=? AND status='CLEANING')
                    """, Boolean.class, binary(id)))) {
                removeStage(id);
            }
        }
    }

    public Saved save(SessionActor actor, UUID uploadId, UUID requestKey, String displayName,
                      String purpose, List<String> keywords, boolean inLibrary) {
        displayName = displayName == null ? null : field(displayName, 255);
        purpose = purpose == null ? null : field(purpose, 500);
        keywords = keywords(keywords);
        return saveValidated(actor, uploadId, requestKey, displayName, purpose, keywords, inLibrary);
    }

    private Saved saveValidated(SessionActor actor, UUID uploadId, UUID requestKey, String displayName,
                                String purpose, List<String> keywords, boolean inLibrary) {
        Instant now = now();
        byte[] fingerprint = digest(json.writeValueAsBytes(Arrays.asList(uploadId, displayName, purpose, keywords, inLibrary)));
        var replay = replay(actor, requestKey, fingerprint, now);
        if (replay != null) {
            return replay;
        }
        var stage = jdbc.query("""
                SELECT original_filename,mime_type,file_size FROM asset_stage
                 WHERE id=? AND user_id=? AND session_id=? AND status='READY' AND expires_at>?
                """, (row, index) -> new Staged(row.getString(1), row.getString(2), row.getLong(3)),
                binary(uploadId), actor.userId().toJdbc(), binary(actor.sessionId()), utc(now))
                .stream().findFirst().orElse(null);
        if (stage == null) {
            replay = replay(actor, requestKey, fingerprint, now);
            if (replay != null) {
                return replay;
            }
            boolean belongsToOther = !jdbc.query("""
                    SELECT id FROM asset_stage WHERE id=? AND (user_id<>? OR session_id<>?)
                    """, (row, index) -> row.getBytes(1), binary(uploadId), actor.userId().toJdbc(),
                    binary(actor.sessionId())).isEmpty();
            throw belongsToOther ? notFound() : new Failure(HttpStatus.CONFLICT, "UPLOAD_EXPIRED");
        }
        UUID object = UUID.randomUUID();
        writeReadable(object, read(uploadId));
        return transaction.execute(status -> {
            lockActor(actor);
            var committed = replay(actor, requestKey, fingerprint, now);
            if (committed != null) {
                return committed;
            }
            int claimed = jdbc.update("""
                    UPDATE asset_stage SET status='CLEANING'
                     WHERE id=? AND user_id=? AND session_id=? AND status='READY' AND expires_at>?
                    """, binary(uploadId), actor.userId().toJdbc(), binary(actor.sessionId()), utc(now));
            if (claimed == 0) {
                throw new Failure(HttpStatus.CONFLICT, "UPLOAD_EXPIRED");
            }
            jdbc.update("""
                    INSERT INTO asset(user_id,object_key,original_filename,name,purpose,keywords,
                        is_library_member,mime_type,file_size,status,uploaded_at)
                    VALUES (?,?,?,?,?,?,?,?,?,'ACTIVE',?)
                    """, actor.userId().toJdbc(), object.toString(), stage.name(),
                    displayName == null ? stage.name() : displayName, purpose, json.writeValueAsString(keywords),
                    inLibrary, stage.mediaType(), stage.size(), utc(now));
            var asset = jdbc.queryForObject("SELECT * FROM asset WHERE object_key=?",
                    (row, index) -> asset(row), object.toString());
            jdbc.update("""
                    INSERT INTO asset_save_result(user_id,request_key,fingerprint,asset_id,expires_at)
                    VALUES (?,?,?,?,?) AS incoming ON DUPLICATE KEY UPDATE fingerprint=incoming.fingerprint,
                        asset_id=incoming.asset_id,expires_at=incoming.expires_at
                    """, actor.userId().toJdbc(), binary(requestKey), fingerprint,
                    asset.id().toJdbc(), utc(now.plus(24, ChronoUnit.HOURS)));
            return new Saved(asset, true);
        });
    }

    public PreparedFile prepare(SessionActor actor, UUID uploadId, String name, String purpose,
                                List<String> terms, boolean inLibrary) {
        var stage = jdbc.query("""
                SELECT original_filename,mime_type,file_size FROM asset_stage
                WHERE id=? AND user_id=? AND session_id=? AND status='READY' AND expires_at>?
                """, (row, index) -> new Staged(row.getString(1), row.getString(2), row.getLong(3)), binary(uploadId),
                actor.userId().toJdbc(), binary(actor.sessionId()), utc(now())).stream().findFirst()
                .orElseThrow(() -> new Failure(HttpStatus.CONFLICT, "UPLOAD_EXPIRED"));
        var displayName = name == null ? stage.name() : field(name, 255);
        var usage = purpose == null ? null : field(purpose, 500);
        var normalized = keywords(terms);
        var objectKey = UUID.randomUUID();
        writeReadable(objectKey, read(uploadId));
        return new PreparedFile(uploadId, objectKey, stage.name(), stage.mediaType(), stage.size(),
                displayName, usage, normalized, inLibrary);
    }

    public Asset publish(SessionActor actor, PreparedFile file) {
        var now = utc(now());
        int claimed = jdbc.update("""
                UPDATE asset_stage SET status='CLEANING'
                WHERE id=? AND user_id=? AND session_id=? AND status='READY' AND expires_at>?
                """, binary(file.uploadId()), actor.userId().toJdbc(), binary(actor.sessionId()), now);
        if (claimed == 0) throw new Failure(HttpStatus.CONFLICT, "UPLOAD_EXPIRED");
        return insertPrepared(actor, file, now);
    }

    @org.springframework.transaction.annotation.Transactional
    public Asset publishVerifiedStage(SessionActor actor, UUID uploadId, String name, String purpose,
                                      List<String> terms, boolean inLibrary) {
        lockActor(actor);
        var expiry = utc(now());
        var stage = jdbc.query("""
                SELECT original_filename,mime_type,file_size FROM asset_stage
                WHERE id=? AND user_id=? AND session_id=? AND status='READY' AND expires_at>? FOR UPDATE
                """, (row, index) -> new Staged(row.getString(1), row.getString(2), row.getLong(3)), binary(uploadId),
                actor.userId().toJdbc(), binary(actor.sessionId()), expiry).stream().findFirst()
                .orElseThrow(() -> agendo.common.http.BusinessRequest.missing());
        var file = new PreparedFile(uploadId, uploadId, stage.name(), stage.mediaType(), stage.size(),
                name == null ? stage.name() : field(name, 255), purpose == null ? null : field(purpose, 500),
                keywords(terms), inLibrary);
        var asset = insertPrepared(actor, file, expiry);
        jdbc.update("DELETE FROM asset_stage WHERE id=? AND session_id=?", binary(uploadId), binary(actor.sessionId()));
        return asset;
    }

    private Asset insertPrepared(SessionActor actor, PreparedFile file, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO asset(user_id,object_key,original_filename,name,purpose,keywords,is_library_member,
                    mime_type,file_size,status,uploaded_at) VALUES (?,?,?,?,?,?,?,?,?,'ACTIVE',?)
                """, actor.userId().toJdbc(), file.objectKey().toString(), file.originalName(), file.displayName(),
                file.purpose(), json.writeValueAsString(file.keywords()), file.inLibrary(), file.mediaType(),
                file.size(), now);
        return jdbc.queryForObject("SELECT * FROM asset WHERE object_key=?",
                (row, index) -> asset(row), file.objectKey().toString());
    }

    public void discard(PreparedFile file) {
        try {
            store.remove(file.objectKey());
        } catch (IOException failedRemoval) {
            org.slf4j.LoggerFactory.getLogger(AssetService.class).warn("Could not remove uncommitted file {}",
                    file.objectKey(), failedRemoval);
        }
    }

    public record PreparedFile(UUID uploadId, UUID objectKey, String originalName, String mediaType, long size,
                               String displayName, String purpose, List<String> keywords, boolean inLibrary) {}

    public List<Asset> list(SessionActor actor, boolean library, int size, String cursor, String q, String keyword) {
        java.math.BigDecimal lastId = null;
        if (cursor != null) {
            try {
                lastId = PosId.parse(cursor).toJdbc();
            } catch (IllegalArgumentException invalid) {
                throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            }
        }
        return jdbc.query("""
                SELECT a.* FROM asset a LEFT JOIN asset p ON p.id=? AND p.user_id=a.user_id
                 WHERE a.user_id=? AND a.status='ACTIVE' AND (?=FALSE OR a.is_library_member=TRUE)
                 AND (? IS NULL OR (a.uploaded_at,a.id)<(p.uploaded_at,p.id))
                 AND (? IS NULL OR LOCATE(?,a.name)>0 OR LOCATE(?,a.original_filename)>0
                      OR LOCATE(?,a.purpose)>0 OR EXISTS (
                     SELECT 1 FROM JSON_TABLE(a.keywords,'$[*]' COLUMNS (term VARCHAR(128) PATH '$')) k
                      WHERE LOCATE(?,k.term)>0))
                 AND (? IS NULL OR JSON_CONTAINS(a.keywords,JSON_QUOTE(?)))
                 ORDER BY a.uploaded_at DESC,a.id DESC LIMIT ?
                """, (row, index) -> asset(row), lastId, actor.userId().toJdbc(), library, lastId,
                q, q, q, q, q, keyword, keyword, size);
    }

    public Asset details(SessionActor actor, PosId id) {
        return select(actor, id, false);
    }

    public PosId recycleActive(SessionActor actor, PosId id, PosId revision) {
        var asset = select(actor, id, true);
        if (!asset.revision().equals(revision)) throw agendo.common.http.BusinessRequest.conflict();
        jdbc.update("""
                UPDATE asset SET status='IN_RECYCLE_BIN',deleted_at=UTC_TIMESTAMP(3),revision=revision+1
                WHERE user_id=? AND id=?
                """, actor.userId().toJdbc(), id.toJdbc());
        return jdbc.queryForObject("SELECT revision FROM asset WHERE user_id=? AND id=?",
                (row, index) -> PosId.fromJdbc(row.getBigDecimal(1)), actor.userId().toJdbc(), id.toJdbc());
    }

    public agendo.common.contract.PhasePorts.Page<agendo.common.contract.PhasePorts.RecycleItem> recycled(
            SessionActor actor, int limit, PosId cursor) {
        var anchor = cursor == null ? null : cursor.toJdbc();
        var rows = jdbc.query("""
                SELECT a.id,a.revision,a.name,a.deleted_at FROM asset a
                LEFT JOIN asset p ON p.id=? AND p.user_id=a.user_id
                WHERE a.user_id=? AND a.status='IN_RECYCLE_BIN' AND (? IS NULL OR (a.deleted_at,a.id)<(p.deleted_at,p.id))
                ORDER BY a.deleted_at DESC,a.id DESC LIMIT ?
                """, (row, index) -> {
            var id = PosId.fromJdbc(row.getBigDecimal(1));
            var target = new agendo.common.contract.PhasePorts.Ref(
                    agendo.common.contract.PhasePorts.ResourceType.ASSET, id);
            return new agendo.common.contract.PhasePorts.RecycleItem(id.decimal(), target,
                    PosId.fromJdbc(row.getBigDecimal(2)), row.getString(3),
                    row.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC), null, null);
        }, anchor, actor.userId().toJdbc(), anchor, limit + 1);
        return new agendo.common.contract.PhasePorts.Page<>(rows.subList(0, Math.min(limit, rows.size())),
                rows.size() > limit ? rows.get(limit - 1).id() : null);
    }

    public void lockRecycled(SessionActor actor, PosId id, PosId revision) {
        var current = jdbc.query("""
                SELECT status,revision FROM asset WHERE user_id=? AND id=? FOR UPDATE
                """, (row, index) -> new RecycleState(row.getString(1), PosId.fromJdbc(row.getBigDecimal(2))),
                actor.userId().toJdbc(), id.toJdbc()).stream().findFirst()
                .orElseThrow(agendo.common.http.BusinessRequest::missing);
        if ("DELETING".equals(current.status())) {
            throw new agendo.common.http.BusinessRequest.Failure(409, "INVALID_TRANSITION", "文件正在永久清理");
        }
        if (!"IN_RECYCLE_BIN".equals(current.status())) throw agendo.common.http.BusinessRequest.missing();
        if (!revision.equals(current.revision())) throw agendo.common.http.BusinessRequest.conflict();
    }

    public PosId restoreRecycled(SessionActor actor, PosId id) {
        jdbc.update("""
                UPDATE asset SET status='ACTIVE',deleted_at=NULL,revision=revision+1
                WHERE user_id=? AND id=? AND status='IN_RECYCLE_BIN'
                """, actor.userId().toJdbc(), id.toJdbc());
        return details(actor, id).revision();
    }

    public void queuePurge(SessionActor actor, PosId id) {
        jdbc.update("""
                UPDATE asset SET status='DELETING',revision=revision+1
                WHERE user_id=? AND id=? AND status='IN_RECYCLE_BIN'
                """, actor.userId().toJdbc(), id.toJdbc());
    }

    private record RecycleState(String status, PosId revision) {}

    public boolean isRecycled(SessionActor actor, PosId id) {
        return jdbc.query("SELECT status='IN_RECYCLE_BIN' FROM asset WHERE user_id=? AND id=? AND status<>'DELETING'",
                (row, index) -> row.getBoolean(1), actor.userId().toJdbc(), id.toJdbc())
                .stream().findFirst().orElseThrow(agendo.common.http.BusinessRequest::missing);
    }

    @Override
    public void lockActive(SessionActor actor, PosId id) {
        var found = jdbc.query("""
                SELECT id FROM asset WHERE user_id=? AND id=? AND status='ACTIVE' FOR UPDATE
                """, (row, index) -> row.getBigDecimal(1), actor.userId().toJdbc(), id.toJdbc());
        if (found.isEmpty()) throw agendo.common.http.BusinessRequest.missing();
    }

    private Asset select(SessionActor actor, PosId id, boolean lock) {
        return jdbc.query("SELECT * FROM asset WHERE user_id=? AND id=? AND status='ACTIVE'"
                        + (lock ? " FOR UPDATE" : ""),
                (row, index) -> asset(row), actor.userId().toJdbc(), id.toJdbc())
                .stream().findFirst().orElseThrow(AssetService::notFound);
    }

    public Asset update(SessionActor actor, PosId id, tools.jackson.databind.JsonNode patch) {
        if (!patch.isObject() || !patch.path("revision").isString()) {
            throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        return transaction.execute(status -> {
            var old = select(actor, id, true);
            if (!old.revision().decimal().equals(patch.path("revision").asString())) {
                throw new Failure(HttpStatus.CONFLICT, "REVISION_CONFLICT");
            }
            String name = patch.has("displayName") ? field(patch.path("displayName"), 255) : old.displayName();
            var purposeField = patch.path("purpose");
            String purpose = purposeField.isMissingNode() ? old.purpose()
                    : purposeField.isNull() ? null : field(purposeField, 500);
            var terms = patch.path("keywords");
            List<String> tags = old.keywords();
            if (!terms.isMissingNode()) {
                if (!terms.isArray()) throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
                var values = new java.util.ArrayList<String>();
                terms.forEach(term -> values.add(field(term, 32)));
                tags = keywords(values);
            }
            var libraryField = patch.path("inLibrary");
            if (!libraryField.isMissingNode() && !libraryField.isBoolean()) {
                throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            }
            boolean library = libraryField.isMissingNode() ? old.inLibrary() : libraryField.asBoolean();
            if (name.equals(old.displayName()) && java.util.Objects.equals(purpose, old.purpose())
                    && tags.equals(old.keywords()) && library == old.inLibrary()) return old;
            jdbc.update("""
                    UPDATE asset SET name=?,purpose=?,keywords=?,is_library_member=?,revision=revision+1
                    WHERE user_id=? AND id=?
                    """, name, purpose, json.writeValueAsString(tags), library, actor.userId().toJdbc(), id.toJdbc());
            return details(actor, id);
        });
    }

    private static List<String> keywords(List<String> values) {
        var normalized = values.stream().map(value -> field(value, 32)).toList();
        if (normalized.size() > 12 || new java.util.HashSet<>(normalized).size() != normalized.size()) {
            throw new Failure(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED");
        }
        return normalized;
    }

    private static String field(tools.jackson.databind.JsonNode value, int maximum) {
        if (!value.isString()) throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        return field(value.asString(), maximum);
    }

    private static String field(String value, int maximum) {
        if (value == null) throw new Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        String trimmed = value.replaceAll("^ +| +$", "");
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > maximum
                || trimmed.codePoints().anyMatch(Character::isISOControl)) {
            throw new Failure(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED");
        }
        return trimmed;
    }

    public Content content(SessionActor actor, PosId id) {
        var resource = jdbc.query("""
                SELECT object_key,original_filename,mime_type FROM asset WHERE id=? AND user_id=? AND status='ACTIVE'
                """, (row, index) -> new Stored(UUID.fromString(row.getString(1)), row.getString(2), row.getString(3)),
                id.toJdbc(), actor.userId().toJdbc()).stream().findFirst().orElseThrow(AssetService::notFound);
        return new Content(resource.name(), resource.mediaType(), read(resource.key()));
    }

    private Saved replay(SessionActor actor, UUID requestKey, byte[] fingerprint, Instant now) {
        return jdbc.query("""
                SELECT a.*, r.fingerprint FROM asset_save_result r JOIN asset a ON a.id=r.asset_id
                WHERE r.user_id=? AND r.request_key=? AND r.expires_at>?
                """, (row, index) -> {
            if (!MessageDigest.isEqual(fingerprint, row.getBytes("fingerprint"))) {
                throw new Failure(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
            }
            return new Saved(asset(row), false);
        }, actor.userId().toJdbc(), binary(requestKey), utc(now)).stream().findFirst().orElse(null);
    }

    private Asset asset(ResultSet row) throws SQLException {
        return new Asset(PosId.fromJdbc(row.getBigDecimal("id")), PosId.fromJdbc(row.getBigDecimal("revision")),
                row.getString("original_filename"), row.getString("mime_type"), row.getLong("file_size"),
                row.getString("name"), row.getString("purpose"),
                json.readerForListOf(String.class).readValue(row.getString("keywords")),
                row.getBoolean("is_library_member"), row.getObject("uploaded_at", LocalDateTime.class)
                        .atOffset(ZoneOffset.UTC).withOffsetSameInstant(BUSINESS_OFFSET));
    }

    private void lockActor(SessionActor actor) {
        jdbc.queryForObject("SELECT id FROM user_account WHERE id=? FOR UPDATE",
                java.math.BigDecimal.class, actor.userId().toJdbc());
    }

    private void writeReadable(UUID key, byte[] bytes) {
        try {
            store.store(key, bytes);
            if (!Arrays.equals(bytes, read(key))) {
                throw new IOException("Stored bytes differ");
            }
        } catch (IOException | Failure failure) {
            try {
                store.remove(key);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw new Failure(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE");
        }
    }

    private byte[] read(UUID key) {
        try (var input = store.open(key)) {
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new Failure(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE");
        }
    }

    private static String mediaType(String name, byte[] bytes) {
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
        if ("docx".equals(extension)) {
            if (bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K' || bytes[2] != 3 || bytes[3] != 4) {
                throw new Failure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE");
            }
            try (var document = new org.apache.poi.xwpf.usermodel.XWPFDocument(new ByteArrayInputStream(bytes))) {
                if (!DOCX.concat(".main+xml").equals(document.getPackagePart().getContentType())) {
                    throw new Failure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE");
                }
                checkWordBody(document.getBodyElements(), new WordBudget(), 0);
                return DOCX;
            } catch (IOException | org.apache.poi.ooxml.POIXMLException invalid) {
                throw new Failure(HttpStatus.UNPROCESSABLE_ENTITY, "PARSE_FAILED");
            }
        }
        if ("pdf".equals(extension)) {
            if (!new String(bytes, 0, Math.min(5, bytes.length), StandardCharsets.US_ASCII).equals("%PDF-")) {
                throw new Failure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE");
            }
            try (var pdf = org.apache.pdfbox.Loader.loadPDF(bytes)) {
                if (pdf.isEncrypted() || pdf.getNumberOfPages() == 0) {
                    throw new Failure(HttpStatus.UNPROCESSABLE_ENTITY, "PARSE_FAILED");
                }
                if (pdf.getNumberOfPages() > 30) {
                    throw new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_TOO_LARGE");
                }
                return "application/pdf";
            } catch (IOException invalid) {
                throw new Failure(HttpStatus.UNPROCESSABLE_ENTITY, "PARSE_FAILED");
            }
        }
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (readers.hasNext()) {
                var reader = readers.next();
                try {
                    String format = reader.getFormatName().toLowerCase(java.util.Locale.ROOT);
                    if (format.equals("png") && extension.equals("png")
                            || format.equals("jpeg") && (extension.equals("jpeg") || extension.equals("jpg"))) {
                        reader.setInput(input);
                        int width = reader.getWidth(0);
                        int height = reader.getHeight(0);
                        if (width >= 8000 || height >= 8000 || (long) width * height > 12_000_000) {
                            throw new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_TOO_LARGE");
                        }
                        reader.read(0);
                        return "image/" + format;
                    }
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException invalid) {
            throw new Failure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE");
        }
        throw new Failure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE");
    }

    private static void checkWordBody(List<org.apache.poi.xwpf.usermodel.IBodyElement> body,
                                      WordBudget budget, int depth) {
        if (depth > 20) throw new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_TOO_LARGE");
        for (var element : body) {
            if (element instanceof org.apache.poi.xwpf.usermodel.XWPFParagraph paragraph) {
                budget.add(1, paragraph.getText());
            } else if (element instanceof org.apache.poi.xwpf.usermodel.XWPFTable table) {
                var rows = table.getRows();
                if (rows.size() > 200) throw new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_TOO_LARGE");
                for (var row : rows) {
                    var cells = row.getTableCells();
                    if (cells.size() > 20) throw new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_TOO_LARGE");
                    budget.add(1, "");
                    for (var cell : cells) checkWordBody(cell.getBodyElements(), budget, depth + 1);
                }
            }
        }
    }

    private static final class WordBudget {
        private int elements;
        private int characters;

        private void add(int count, String text) {
            elements += count;
            characters += text.codePointCount(0, text.length());
            if (elements > 2000 || characters > 50000) {
                throw new Failure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_TOO_LARGE");
            }
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static byte[] binary(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    private static byte[] digest(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Failure notFound() {
        return new Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
    }

    public record FailureResponse(String code, String message, UUID requestId) {}
    public record Saved(Asset asset, boolean created) {}
    public record Content(String name, String mediaType, byte[] bytes) {}
    private record Staged(String name, String mediaType, long size) {}
    private record Stored(UUID key, String name, String mediaType) {}

    public static final class Failure extends RuntimeException {
        private final HttpStatus status;
        private final String code;

        public Failure(HttpStatus status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }

        public HttpStatus status() { return status; }
        public String code() { return code; }
    }
}
