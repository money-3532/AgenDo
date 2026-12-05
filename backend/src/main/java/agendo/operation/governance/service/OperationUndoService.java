package agendo.operation.governance.service;

import agendo.application.usecase.asset.GuardAssetDeletion;
import agendo.application.usecase.execution.ExecutionReceiptService;
import agendo.application.usecase.execution.OperationEditEvidence;
import agendo.asset.service.AssetService;
import agendo.application.recycle.RecycleService;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.common.http.BusinessRequest.Failure;
import agendo.operation.governance.service.OperationPlanService.Problem;
import agendo.relation.entity.Relation;
import agendo.relation.service.RelationService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class OperationUndoService {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(OperationUndoService.class);
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final OperationRecoveryService recovery;
    private final GuardAssetDeletion assets;
    private final RecycleService recycle;
    private final RelationService relations;
    private final OperationEditEvidence edits;
    private final ExecutionReceiptService receipts;
    private final TransactionTemplate transactions;
    private final Map<Action, ActionBinding<?, ?>> approvedActions = new java.util.EnumMap<>(Action.class);

    public OperationUndoService(JdbcTemplate jdbc, JsonMapper json, OperationRecoveryService recovery,
                                List<ActionBinding<?, ?>> actions, GuardAssetDeletion assets, RecycleService recycle,
                                RelationService relations, OperationEditEvidence edits, ExecutionReceiptService receipts,
                                PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.json = json;
        this.recovery = recovery;
        this.assets = assets;
        this.recycle = recycle;
        this.relations = relations;
        this.edits = edits;
        this.receipts = receipts;
        this.transactions = new TransactionTemplate(manager);
        for (var binding : actions) approvedActions.put(binding.action(), binding);
    }

    public boolean available(SessionActor actor, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM operation WHERE id=UUID_TO_BIN(?) AND user_id=? AND shortcut_closed_at IS NULL
                  AND id=(SELECT operation_id FROM execution_receipt WHERE user_id=? AND direction='FORWARD'
                  AND change_seq IS NOT NULL GROUP BY operation_id ORDER BY MIN(change_seq) DESC LIMIT 1))
                """, Boolean.class, id.toString(), actor.userId().toJdbc(), actor.userId().toJdbc()));
    }

    @Transactional
    public Map<String, Object> preview(SessionActor actor, UUID id, JsonNode body) {
        lockAccount(actor);
        var plan = recovery.locked(actor, id, body);
        requireEligible(actor, id, plan.phase());
        var current = batch(id);
        if (current.number() == 4_294_967_295L) throw conflict();
        var proposals = proposals(actor, id, plan.version());
        byte[] fingerprint = digest(json.writeValueAsString(proposals.steps()));
        var revision = plan.revision().toJdbc().add(BigDecimal.ONE).toPlainString();
        long next = current.number() + 1;
        jdbc.update("""
                UPDATE operation SET undo_batch=?,undo_fingerprint=?,undo_confirmation_revision=NULL,revision=revision+1
                WHERE id=UUID_TO_BIN(?)
                """, next, fingerprint, id.toString());
        return Map.of("undoBatchId", Long.toString(next), "fingerprint", HexFormat.of().formatHex(fingerprint),
                "revision", revision, "steps", proposals.steps().stream().map(step -> Map.of("stepId", step.stepId(),
                        "target", Map.of("type", step.type().name(), "id", step.target()),
                        "summary", step.summary())).toList(),
                "conflicts", proposals.conflicts());
    }

    public Map<String, Object> confirm(SessionActor actor, UUID id, JsonNode body) {
        var revision = OperationPlanService.readRevision(body);
        var number = body.path("undoBatchId");
        var supplied = body.path("fingerprint");
        if (!body.isObject() || body.size() != 3 || !number.isString() || !number.asString().matches("[1-9][0-9]{0,9}")
                || !supplied.isString() || !supplied.asString().matches("[0-9a-f]{64}")) {
            throw new Problem(400, "INVALID_REQUEST", "请检查撤销确认内容");
        }
        byte[] fingerprint = HexFormat.of().parseHex(supplied.asString());
        var prepared = transactions.execute(status -> prepareConfirmation(actor, id, revision, number.asString(), fingerprint));
        Set<String> blocked = new HashSet<>();
        Map<Ref, String> revisionsAfterReversal = new HashMap<>();
        for (var step : prepared.steps()) {
            if (blocked.contains(step.stepId())) continue;
            try {
                var output = transactions.execute(status -> applyConfirmedReversal(actor, id, prepared, step, revisionsAfterReversal));
                if (step.edit() != null) {
                    JsonNode value = json.valueToTree(output);
                    revisionsAfterReversal.put(step.edit().target(), PosId.fromJson(value.path("revision")).decimal());
                }
            } catch (Problem | DataAccessException | Failure | AssetService.Failure failure) {
                markBlocked(step.stepId(), blocked, prepared.dependencies());
                LOG.warn("Undo step {} in operation {} did not settle", step.stepId(), id, failure);
            }
        }
        if (prepared.canClose() && blocked.isEmpty()) {
            transactions.executeWithoutResult(status -> {
                lockAccount(actor);
                jdbc.update("""
                        UPDATE operation SET shortcut_closed_at=UTC_TIMESTAMP(3)
                        WHERE id=UUID_TO_BIN(?) AND undo_batch=? AND undo_fingerprint=? AND shortcut_closed_at IS NULL
                        """, id.toString(), prepared.batch(), prepared.fingerprint());
            });
        }
        return prepared.accepted();
    }

    private Prepared prepareConfirmation(SessionActor actor, UUID id, PosId revision, String number, byte[] fingerprint) {
        lockAccount(actor);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM operation WHERE id=UUID_TO_BIN(?) AND user_id=?)",
                Boolean.class, id.toString(), actor.userId().toJdbc()))) {
            throw new Problem(404, "RESOURCE_NOT_FOUND", "找不到此计划");
        }
        var current = batch(id);
        if (!Long.toString(current.number()).equals(number) || !Arrays.equals(current.fingerprint(), fingerprint)) {
            throw conflict();
        }
        var accepted = Map.<String, Object>of("operationId", id, "revision", revision.toJdbc().add(BigDecimal.ONE)
                .toPlainString(), "phase", "FINISHED");
        if (revision.toJdbc().equals(current.confirmedRevision())) {
            return new Prepared(current.number(), fingerprint, revision, 0, List.of(), Map.of(), false, accepted);
        }
        var plan = recovery.locked(actor, id, json.createObjectNode().put("revision", revision.decimal()));
        requireEligible(actor, id, plan.phase());
        var proposals = proposals(actor, id, plan.version());
        if (proposals.steps().isEmpty() || !Arrays.equals(fingerprint, digest(json.writeValueAsString(proposals.steps())))) {
            throw conflict();
        }
        var planSnapshot = jdbc.queryForObject("""
                SELECT snapshot FROM operation_plan WHERE operation_id=UUID_TO_BIN(?) AND version=?
                """, String.class, id.toString(), plan.version());
        Map<String, List<String>> dependencies = new HashMap<>();
        for (var step : json.readTree(planSnapshot).path("steps")) {
            var upstream = new ArrayList<String>();
            for (var dependency : step.path("dependsOn")) upstream.add(dependency.asString());
            dependencies.put(step.path("stepId").asString(), upstream);
        }
        jdbc.update("""
                UPDATE operation SET undo_confirmation_revision=?,revision=revision+1 WHERE id=UUID_TO_BIN(?)
                """, revision.toJdbc(), id.toString());
        return new Prepared(current.number(), fingerprint, revision, plan.version(), proposals.steps(), dependencies,
                proposals.conflicts().isEmpty(), accepted);
    }

    private Object applyConfirmedReversal(SessionActor actor, UUID id, Prepared prepared, Instruction step,
                                            Map<Ref, String> revisionsAfterReversal) {
        lockAccount(actor);
        if (!receipts.sessionCanContinue(actor)) {
            throw new Problem(401, "AUTH_REQUIRED", "会话已撤销，请重新确认");
        }
        var current = batch(id);
        if (current.number() != prepared.batch() || !Arrays.equals(current.fingerprint(), prepared.fingerprint())
                || !prepared.confirmationRevision().toJdbc().equals(current.confirmedRevision())
                || !available(actor, id)) throw conflict();

        var payload = json.createObjectNode();
        if (step.type() == ResourceType.CALENDAR_SERIES && step.restore() == null && step.relationship() == null) {
            payload.put("seriesId", step.target()).put("occurrenceNo", "1").put("scope", "ENTIRE_SERIES");
        } else {
            payload.put("id", step.target());
        }
        if (step.revision() != null) {
            String expected = step.edit() == null ? step.revision()
                    : revisionsAfterReversal.getOrDefault(step.edit().target(), step.revision());
            payload.put("revision", expected);
        }
        if (step.restore() != null) {
            payload.put("recycleItemId", step.restore().itemId()).put("recycleRevision", step.restore().revision());
        }
        if (step.relationship() != null) payload.set("relationship", json.valueToTree(step.relationship()));
        if (step.edit() != null) {
            if (step.edit().action() == Action.TODO_SET_STATE) {
                payload.set("action", step.edit().fields().path("action"));
            } else {
                payload.set("changes", step.edit().fields());
            }
        }
        var output = reverse(actor, step, payload);
        byte[] instruction = digest(step.stepId());
        jdbc.update("""
                INSERT INTO execution_receipt(user_id,operation_id,plan_version,step_no,direction,confirmation_batch,
                  reverse_instruction,parameter_fingerprint,committed_at,result_data)
                VALUES(?,UUID_TO_BIN(?),?,?,'REVERSE',?,?,?,UTC_TIMESTAMP(3),?)
                """, actor.userId().toJdbc(), id.toString(), prepared.version(), step.number(), current.number(),
                instruction, digest(payload.toString()), json.writeValueAsString(output));
        return output;
    }

    private static void markBlocked(String stepId, Set<String> blocked, Map<String, List<String>> dependencies) {
        if (blocked.add(stepId)) {
            for (String prerequisite : dependencies.getOrDefault(stepId, List.of())) {
                markBlocked(prerequisite, blocked, dependencies);
            }
        }
    }

    private Proposals proposals(SessionActor actor, UUID id, long version) {
        var rows = jdbc.query("""
                SELECT f.step_no,f.result_data, p.snapshot,
                  (SELECT r.result_data FROM execution_receipt r WHERE r.operation_id=f.operation_id
                    AND r.plan_version=f.plan_version AND r.step_no=f.step_no AND r.direction='REVERSE'
                    AND r.committed_at IS NOT NULL ORDER BY r.confirmation_batch DESC LIMIT 1) AS reverse_data
                FROM execution_receipt f JOIN operation_plan p ON p.operation_id=f.operation_id AND p.version=f.plan_version
                WHERE f.user_id=? AND f.operation_id=UUID_TO_BIN(?) AND f.plan_version=? AND f.direction='FORWARD'
                  AND f.change_seq IS NOT NULL
                ORDER BY f.change_seq DESC
                """, (row, index) -> new Candidate(row.getInt("step_no"), json.readTree(row.getString("result_data")),
                json.readTree(row.getString("snapshot")).path("steps").get(row.getInt("step_no") - 1),
                row.getString("reverse_data") == null ? null : json.readTree(row.getString("reverse_data"))),
                actor.userId().toJdbc(), id.toString(), version);
        var steps = new ArrayList<Instruction>();
        var conflicts = new ArrayList<Map<String, String>>();
        Set<PosId> plannedUnlinks = new HashSet<>();
        Map<Ref, EditChain> editChains = new HashMap<>();
        for (var row : rows) {
            if (row.reversed() != null) continue;
            String stepId = row.source().path("stepId").asString();
            String target = row.output().path("id").asString(null);
            String revision = row.output().path("revision").asString(null);
            String route = row.source().path("action").asString();
            if (row.output().path("originalEdit").isObject() && revision != null) {
                var edit = json.treeToValue(row.output().path("originalEdit"), OperationEditEvidence.Edit.class);
                var ref = edit.target();
                var chain = editChains.computeIfAbsent(ref, targetRef -> safeEditChain(actor, targetRef, rows));
                if (chain != null) {
                    String expected = row.number() == chain.nextStep() ? chain.revision() : revision;
                    steps.add(new Instruction(row.number(), stepId, ref.id().decimal(), expected, ref.type(),
                            null, null, null, edit));
                } else {
                    conflicts.add(Map.of("stepId", stepId, "reason", "事项已被编辑或新增引用"));
                }
                continue;
            }
            if ("RELATION_CREATE".equals(route) || "RELATION_DELETE".equals(route)) {
                var instruction = relationInstruction(actor, row, stepId, target, "RELATION_DELETE".equals(route));
                if (instruction != null) {
                    steps.add(instruction);
                    if (!instruction.relationship().restore()) {
                        plannedUnlinks.add(instruction.relationship().relation().id());
                    }
                } else {
                    conflicts.add(Map.of("stepId", stepId, "reason", "关联已变化或缺少原提交记录"));
                }
                continue;
            }
            if (List.of("TODO_DELETE", "CALENDAR_DELETE", "NOTE_DELETE").contains(route)) {
                var restoration = restoreInstruction(actor, row, rows, stepId, revision);
                if (restoration != null) steps.add(restoration);
                else conflicts.add(Map.of("stepId", stepId, "reason", "回收项已变化或同一计划修改过该对象"));
                continue;
            }
            var type = switch (route) {
                case "TODO_CREATE" -> ResourceType.TODO;
                case "CALENDAR_CREATE" -> row.output().path("seriesId").isString()
                        ? ResourceType.CALENDAR_SERIES : ResourceType.CALENDAR_EVENT;
                case "NOTE_CREATE" -> ResourceType.NOTE;
                case "ASSET_SAVE" -> ResourceType.ASSET;
                default -> null;
            };
            if (type == ResourceType.CALENDAR_SERIES) target = row.output().path("seriesId").asString();
            if (type == null || target == null || revision == null
                    || (type != ResourceType.ASSET && !approvedActions.containsKey(deleteAction(type)))) {
                conflicts.add(Map.of("stepId", stepId, "reason", "该操作没有可用的安全撤销方式"));
                continue;
            }
            if (safeToRecycle(actor, type, target, revision, plannedUnlinks)) {
                steps.add(new Instruction(row.number(), stepId, target, revision, type,
                        type == ResourceType.ASSET ? null : deleteAction(type), null, null, null));
            } else {
                conflicts.add(Map.of("stepId", stepId, "reason", "事项已被编辑、删除或新增引用"));
            }
        }
        return new Proposals(steps, conflicts);
    }

    private EditChain safeEditChain(SessionActor actor, Ref target, List<Candidate> rows) {
        BigDecimal later = null;
        String restoredRevision = null;
        EditChain next = null;
        for (var row : rows) {
            if (!sameTarget(row, target)) continue;
            var original = row.output().path("originalEdit");
            var resultRevision = row.output().path("revision");
            if (!original.isObject() || !resultRevision.isString()) return null;
            var edit = json.treeToValue(original, OperationEditEvidence.Edit.class);
            if (!approvedActions.containsKey(edit.action())) return null;
            var current = PosId.fromJson(resultRevision).toJdbc();
            if (later != null && !current.add(BigDecimal.ONE).equals(later)) return null;
            if (row.reversed() != null) {
                if (next != null || !row.reversed().path("revision").isString()) return null;
                restoredRevision = row.reversed().path("revision").asString();
            } else if (next == null) {
                var expected = restoredRevision == null ? resultRevision.asString() : restoredRevision;
                if (!edits.canRestore(actor, edit, expected)) return null;
                next = new EditChain(row.number(), expected);
            } else if (!edits.referencesStillSafe(actor, edit)) {
                return null;
            }
            later = current;
        }
        return next;
    }

    private Instruction relationInstruction(SessionActor actor, Candidate row, String stepId, String id, boolean restore) {
        var output = row.output();
        if (!output.path("changed").asBoolean(false) || id == null
                || !output.path("left").isObject() || !output.path("right").isObject()) return null;
        var relation = new Relation(PosId.parse(id), json.treeToValue(output.path("left"), Ref.class),
                json.treeToValue(output.path("right"), Ref.class));
        boolean safe = restore ? relations.canRestoreRemoved(actor, relation) : relations.canRemoveCreated(actor, relation);
        if (!safe) return null;
        return new Instruction(row.number(), stepId, relation.left().id().decimal(), null,
                relation.left().type(), null, null, new Relationship(restore, relation), null);
    }

    private Instruction restoreInstruction(SessionActor actor, Candidate row, List<Candidate> rows,
                                           String stepId, String revision) {
        var output = row.output();
        var target = output.path("target");
        if (!target.isObject() || revision == null || !output.path("recycleItemId").isString()
                || !output.path("recycleRevision").isString()) return null;

        var ref = json.treeToValue(target, Ref.class);
        if (rows.stream().anyMatch(other -> other != row && sameTarget(other, ref))) return null;
        if (!recycle.canRestoreOriginal(actor, ref, PosId.parse(revision))) return null;
        return new Instruction(row.number(), stepId, ref.id().decimal(), revision, ref.type(), null,
                new Restoration(output.path("recycleItemId").asString(), output.path("recycleRevision").asString()),
                null, null);
    }

    private static boolean sameTarget(Candidate candidate, Ref ref) {
        var result = candidate.output();
        if (result.path("target").isObject()) {
            return ref.type().name().equals(result.path("target").path("type").asString())
                    && ref.id().decimal().equals(result.path("target").path("id").asString());
        }
        String actionPrefix = switch (ref.type()) {
            case CALENDAR_EVENT, CALENDAR_SERIES -> "CALENDAR_";
            default -> ref.type().name() + "_";
        };
        String field = ref.type() == ResourceType.CALENDAR_SERIES ? "seriesId" : "id";
        return candidate.source().path("action").asString().startsWith(actionPrefix)
                && ref.id().decimal().equals(result.path(field).asString());
    }

    private boolean safeToRecycle(SessionActor actor, ResourceType type, String target, String revision,
                                  Set<PosId> plannedUnlinks) {
        var id = PosId.parse(target);
        if (type == ResourceType.ASSET) {
            return assets.canRecycle(actor, id, PosId.parse(revision), plannedUnlinks);
        }
        if (relations.hasOtherLinks(actor, new Ref(type, id), plannedUnlinks)) return false;
        String check = switch (type) {
            case TODO -> """
                SELECT EXISTS(SELECT 1 FROM todo WHERE user_id=? AND id=? AND revision=? AND deleted_at IS NULL)
                """;
            case CALENDAR_EVENT -> """
                SELECT EXISTS(SELECT 1 FROM calendar_event WHERE user_id=? AND id=? AND revision=?
                    AND series_id IS NULL AND deleted_at IS NULL)
                """;
            case CALENDAR_SERIES -> """
                SELECT EXISTS(SELECT 1 FROM calendar_event WHERE user_id=? AND anchor_key=? AND revision=?
                    AND segment_state<>'PURGED')
                """;
            case NOTE -> """
                SELECT EXISTS(SELECT 1 FROM note WHERE user_id=? AND id=? AND revision=? AND deleted_at IS NULL)
                """;
            default -> throw new IllegalStateException("Unsupported reverse target");
        };
        return Boolean.TRUE.equals(jdbc.queryForObject(check, Boolean.class, actor.userId().toJdbc(), target, revision));
    }

    private static Action deleteAction(ResourceType type) {
        return switch (type) {
            case TODO -> Action.TODO_DELETE;
            case CALENDAR_EVENT, CALENDAR_SERIES -> Action.CALENDAR_DELETE;
            case NOTE -> Action.NOTE_DELETE;
            default -> throw new IllegalStateException("Unsupported reverse target");
        };
    }

    private Object reverse(SessionActor actor, Instruction step, JsonNode payload) {
        try {
            if (step.edit() != null) {
                var output = reverse(approvedActions.get(step.edit().action()), actor, payload);
                if (!edits.referencesStillSafe(actor, step.edit())) throw conflict();
                return output;
            }
            if (step.relationship() != null) {
                var relationship = step.relationship();
                return relationship.restore() ? relations.restoreRemoved(actor, relationship.relation())
                        : relations.removeCreated(actor, relationship.relation());
            }
            if (step.restore() != null) {
                return recycle.restoreOriginal(actor, new RecycleKey(step.type(), step.restore().itemId()),
                        PosId.parse(step.restore().revision()), PosId.parse(step.revision()));
            }
            if (step.type() == ResourceType.ASSET) {
                return assets.recycle(actor, PosId.parse(step.target()), PosId.parse(step.revision()));
            }
            var output = reverse(approvedActions.get(step.deleteAction()), actor, payload);
            if (relations.hasOtherLinks(actor, new Ref(step.type(), PosId.parse(step.target())), Set.of())) {
                throw conflict();
            }
            return output;
        } catch (Failure changed) {
            if (changed.status() == 404 || changed.status() == 409) throw conflict();
            throw changed;
        } catch (AssetService.Failure changed) {
            if (changed.status().value() == 404 || changed.status().value() == 409) throw conflict();
            throw changed;
        }
    }

    private void requireEligible(SessionActor actor, UUID id, String phase) {
        if (!"FINISHED".equals(phase)) throw new Problem(409, "RESULT_PENDING", "请先停止计划并核实在途结果");
        if (!available(actor, id)) throw conflict();
    }

    private Batch batch(UUID id) {
        return jdbc.queryForObject("""
                SELECT undo_batch,undo_fingerprint,undo_confirmation_revision FROM operation WHERE id=UUID_TO_BIN(?) FOR UPDATE
                """, (row, index) -> new Batch(row.getLong("undo_batch"), row.getBytes("undo_fingerprint"),
                row.getBigDecimal("undo_confirmation_revision")), id.toString());
    }

    private void lockAccount(SessionActor actor) {
        jdbc.queryForObject("SELECT id FROM user_account WHERE id=? FOR UPDATE", BigDecimal.class, actor.userId().toJdbc());
    }

    private <A, R> R reverse(ActionBinding<A, R> binding, SessionActor actor, JsonNode payload) {
        return binding.handler().apply(actor, json.treeToValue(payload, binding.payloadType()));
    }

    private static Problem conflict() {
        return new Problem(409, "UNDO_CONFLICT", "撤销范围已变化，请重新预览");
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Candidate(int number, JsonNode output, JsonNode source, JsonNode reversed) {}
    private record EditChain(int nextStep, String revision) {}
    private record Instruction(int number, String stepId, String target, String revision,
                               ResourceType type, Action deleteAction,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Restoration restore,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Relationship relationship,
                               @JsonInclude(JsonInclude.Include.NON_NULL) OperationEditEvidence.Edit edit) {
        String summary() {
            if (edit != null) return edit.action() == Action.TODO_SET_STATE ? "恢复原待办状态" : "恢复原字段";
            if (relationship != null) return relationship.restore() ? "恢复关联" : "解除关联";
            return restore == null ? "移入回收箱" : "从回收箱恢复";
        }
    }
    private record Restoration(String itemId, String revision) {}
    private record Relationship(boolean restore, Relation relation) {}
    private record Proposals(List<Instruction> steps, List<Map<String, String>> conflicts) {}
    private record Batch(long number, byte[] fingerprint, BigDecimal confirmedRevision) {}
    private record Prepared(long batch, byte[] fingerprint, PosId confirmationRevision, long version,
                            List<Instruction> steps, Map<String, List<String>> dependencies, boolean canClose,
                            Map<String, Object> accepted) {}
}
