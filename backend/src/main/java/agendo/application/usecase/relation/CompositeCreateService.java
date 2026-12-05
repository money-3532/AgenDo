package agendo.application.usecase.relation;

import agendo.asset.service.AssetService;
import agendo.asset.service.AssetService.PreparedFile;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.relation.service.RelationService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static agendo.common.http.BusinessRequest.*;

@Service
public class CompositeCreateService implements TodoCompositeCreate, CalendarCompositeCreate {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AssetService assets;
    private final RelationService relations;
    private final ObjectProvider<TodoOwner> todo;
    private final ObjectProvider<CalendarOwner> calendar;
    private final JsonMapper json = JsonMapper.builder().build();

    public CompositeCreateService(JdbcTemplate jdbc, TransactionTemplate transactions, AssetService assets,
                                  RelationService relations, ObjectProvider<TodoOwner> todo,
                                  ObjectProvider<CalendarOwner> calendar) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.assets = assets;
        this.relations = relations;
        this.todo = todo;
        this.calendar = calendar;
    }

    @Override
    public Todo create(SessionActor actor, CreateTodoRequest command, Optional<UUID> key) {
        var owner = todo.getIfAvailable();
        if (owner == null) throw unavailable();
        return create(actor, command.fields(), key, ResourceType.TODO, Todo.class, Todo::id,
                fields -> owner.create(actor, new CreateTodoRequest(fields)));
    }

    @Override
    public Event create(SessionActor actor, CreateEventRequest command, Optional<UUID> key) {
        var owner = calendar.getIfAvailable();
        if (owner == null) throw unavailable();
        return create(actor, command.fields(), key, ResourceType.CALENDAR_EVENT, Event.class, Event::id,
                fields -> owner.create(actor, new CreateEventRequest(fields)));
    }

    private <T> T create(SessionActor actor, JsonNode command, Optional<UUID> key, ResourceType type, Class<T> result,
                         Function<T, PosId> identity, Function<JsonNode,T> createOwner) {
        if (!(command instanceof ObjectNode object)) throw invalid();
        var links = readLinks(command.path("links"));
        var uploads = array(command.path("newAssets"));
        if (!uploads.isEmpty() && key.isEmpty()) throw invalid();
        if (uploads.size() + links.stream().filter(link -> link.type() == ResourceType.ASSET).count() > 20) {
            throw validation();
        }
        var fingerprint = digest(json.writeValueAsBytes(canonical(command)));
        var prior = replay(actor, key, type, fingerprint, result);
        if (prior.isPresent()) return prior.get();
        var prepared = new ArrayList<PreparedFile>();
        var uploadIds = new HashSet<UUID>();
        try {
            for (var upload : uploads) {
                var id = uuid(upload.path("uploadId"));
                if (!uploadIds.add(id)) throw validation();
                var terms = new ArrayList<String>();
                array(upload.path("keywords")).forEach(term -> terms.add(text(term, 32)));
                prepared.add(assets.prepare(actor, id, optional(upload.path("displayName"), 255),
                        optional(upload.path("purpose"), 500), terms, upload.path("inLibrary").asBoolean()));
            }
        } catch (RuntimeException failure) {
            prepared.forEach(assets::discard);
            throw failure;
        }
        return transactions.execute(status -> {
            var replayed = new java.util.concurrent.atomic.AtomicBoolean();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int completion) {
                    if (completion == STATUS_ROLLED_BACK || completion == STATUS_COMMITTED && replayed.get()) {
                        prepared.forEach(assets::discard);
                    }
                }
            });
            jdbc.queryForObject("SELECT id FROM user_account WHERE id=? FOR UPDATE", java.math.BigDecimal.class,
                    actor.userId().toJdbc());
            var committed = replay(actor, key, type, fingerprint, result);
            if (committed.isPresent()) {
                replayed.set(true);
                return committed.get();
            }
            links.stream().filter(link -> link.type() == ResourceType.ASSET)
                    .map(Ref::id).sorted(java.util.Comparator.comparing(PosId::toJdbc))
                    .forEach(id -> assets.lockActive(actor, id));
            var targets = new ArrayList<>(links);
            for (var file : prepared) targets.add(new Ref(ResourceType.ASSET, assets.publish(actor, file).id()));
            var fields = object.deepCopy();
            fields.remove(List.of("links", "newAssets"));
            T saved = createOwner.apply(fields);
            var ownerType = saved instanceof Event event && event.seriesId() != null
                    ? ResourceType.CALENDAR_SERIES : type;
            var ownerId = ownerType == ResourceType.CALENDAR_SERIES && saved instanceof Event event
                    ? event.seriesId() : identity.apply(saved);
            var source = new Ref(ownerType, ownerId);
            for (var target : targets) relations.create(actor, source, target);
            key.ifPresent(requestId -> jdbc.update("""
                    INSERT INTO composite_creation_result(user_id,operation_kind,request_id,fingerprint,response,expires_at)
                    VALUES (?,?,?,?,?,UTC_TIMESTAMP(3)+INTERVAL 24 HOUR) AS incoming
                    ON DUPLICATE KEY UPDATE fingerprint=incoming.fingerprint,response=incoming.response,
                        expires_at=incoming.expires_at
                    """, actor.userId().toJdbc(), type.name(), requestId.toString(), fingerprint,
                    json.writeValueAsString(saved)));
            return saved;
        });
    }

    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var result = json.createObjectNode();
            node.propertyNames().stream().sorted().forEach(name -> result.set(name, canonical(node.path(name))));
            return result;
        }
        if (node.isArray()) {
            var result = json.createArrayNode();
            node.forEach(value -> result.add(canonical(value)));
            return result;
        }
        return node;
    }

    private <T> Optional<T> replay(SessionActor actor, Optional<UUID> key, ResourceType type, byte[] fingerprint,
                                   Class<T> result) {
        if (key.isEmpty()) return Optional.empty();
        return jdbc.query("""
                SELECT fingerprint,response FROM composite_creation_result WHERE user_id=? AND operation_kind=?
                  AND request_id=? AND expires_at>UTC_TIMESTAMP(3)
                """, (row, index) -> {
            if (!MessageDigest.isEqual(fingerprint, row.getBytes(1))) {
                throw new Failure(409, "IDEMPOTENCY_CONFLICT", "保存内容已变化，请重新发起");
            }
            return json.readValue(row.getString(2), result);
        }, actor.userId().toJdbc(), type.name(), key.get().toString()).stream().findFirst();
    }

    private static List<Ref> readLinks(JsonNode node) {
        var refs = new ArrayList<Ref>();
        for (var link : array(node)) {
            try {
                refs.add(new Ref(ResourceType.valueOf(link.path("type").asString()), id(link.path("id"))));
            } catch (IllegalArgumentException invalidType) {
                throw invalid();
            }
        }
        if (new HashSet<>(refs).size() != refs.size()) throw validation();
        return refs;
    }

    private static List<JsonNode> array(JsonNode node) {
        if (node.isMissingNode()) return List.of();
        if (!node.isArray() || node.size() > 20) throw validation();
        var result = new ArrayList<JsonNode>();
        node.forEach(result::add);
        return result;
    }

    private static UUID uuid(JsonNode node) {
        try {
            var value = UUID.fromString(node.asString());
            if (!value.toString().equals(node.asString())) throw invalid();
            return value;
        } catch (IllegalArgumentException invalidId) {
            throw invalid();
        }
    }

    private static String optional(JsonNode node, int max) {
        return node.isMissingNode() || node.isNull() ? null : text(node, max);
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static Failure unavailable() {
        return new Failure(503, "DEPENDENCY_UNAVAILABLE", "事项服务暂不可用");
    }
}
