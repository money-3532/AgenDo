package agendo.operation.governance.service;

import agendo.application.usecase.asset.GuardAssetDeletion;
import agendo.application.usecase.execution.ExecutionReceiptService;
import agendo.application.usecase.execution.OperationEditEvidence;
import agendo.asset.service.AssetService;
import agendo.calendar.service.CalendarSeriesUndo;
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
import java.util.LinkedHashMap;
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
                SELECT EXISTS(SELECT 1 FROM operation o WHERE id=UUID_TO_BIN(?) AND user_id=? AND shortcut_closed_at IS NULL
                  AND (NOT undo_can_close OR EXISTS(
                    SELECT 1 FROM operation_undo_step s LEFT JOIN execution_receipt r
                      ON r.operation_id=s.operation_id AND r.plan_version=s.plan_version AND r.step_no=s.step_no
                      AND r.direction='REVERSE' AND r.confirmation_batch=s.undo_batch AND r.committed_at IS NOT NULL
                    WHERE s.operation_id=o.id AND s.undo_batch=o.undo_batch AND r.id IS NULL))
                  AND id=(SELECT operation_id FROM execution_receipt WHERE user_id=? AND direction='FORWARD'
                  AND change_seq IS NOT NULL GROUP BY operation_id ORDER BY MIN(change_seq) DESC LIMIT 1))
                """, Boolean.class, id.toString(), actor.userId().toJdbc(), actor.userId().toJdbc()));
    }

    public List<UndoBatchResult> results(UUID id, long version) {
        var batches = new LinkedHashMap<String, List<UndoStepResult>>();
        jdbc.query("""
                SELECT s.undo_batch,s.state,s.reason_code,r.id AS committed_id,
                  JSON_UNQUOTE(JSON_EXTRACT(p.snapshot, CONCAT('$.steps[',s.step_no-1,'].stepId'))) AS step_id
                FROM operation_undo_step s JOIN operation_plan p ON p.operation_id=s.operation_id AND p.version=s.plan_version
                LEFT JOIN execution_receipt r ON r.operation_id=s.operation_id AND r.plan_version=s.plan_version
                  AND r.step_no=s.step_no AND r.direction='REVERSE' AND r.confirmation_batch=s.undo_batch
                  AND r.committed_at IS NOT NULL
                WHERE s.operation_id=UUID_TO_BIN(?) AND s.plan_version=? ORDER BY s.undo_batch,s.execution_order
                """, row -> {
            String state = row.getString("state");
            String stepId = row.getString("step_id");
            var step = row.getObject("committed_id") == null
                    ? new UndoStepResult(stepId, state, "PENDING".equals(state) ? "UNKNOWN" : "NOT_COMMITTED",
                            row.getString("reason_code"))
                    : new UndoStepResult(stepId, "SUCCEEDED", "COMMITTED", null);
            batches.computeIfAbsent(row.getString("undo_batch"), key -> new ArrayList<>()).add(step);
        }, id.toString(), version);
        return batches.entrySet().stream().map(batch -> new UndoBatchResult(batch.getKey(), batch.getValue())).toList();
    }

    @Transactional
    public Map<String, Object> preview(SessionActor actor, UUID id, JsonNode body) {
        lockAccount(actor);
        var selection = readSelection(body, "revision");
        var plan = recovery.locked(actor, id, json.createObjectNode().set("revision", body.path("revision")));
        requireEligible(actor, id, plan.phase());
        if (results(id, plan.version()).stream().flatMap(batch -> batch.steps().stream())
                .anyMatch(step -> "PENDING".equals(step.status()))) {
            throw new Problem(409, "RESULT_PENDING", "请等待已确认的撤销步骤结束");
        }
        var current = batch(id);
        if (current.number() == 4_294_967_295L) throw conflict();
        var proposals = proposals(actor, id, plan.version(), selection);
        byte[] fingerprint = undoFingerprint(proposals, selection);
        var revision = plan.revision().toJdbc().add(BigDecimal.ONE).toPlainString();
        long next = current.number() + 1;
        jdbc.update("""
                UPDATE operation SET undo_batch=?,undo_fingerprint=?,undo_confirmation_revision=NULL,
                    undo_can_close=FALSE,revision=revision+1
                WHERE id=UUID_TO_BIN(?)
                """, next, fingerprint, id.toString());
        return Map.of("undoBatchId", Long.toString(next), "fingerprint", HexFormat.of().formatHex(fingerprint),
                "revision", revision, "steps", proposals.steps().stream().map(Instruction::publicView).toList(),
                "conflicts", proposals.conflicts());
    }

    public Map<String, Object> confirm(SessionActor actor, UUID id, JsonNode body) {
        var selection = readSelection(body, "revision", "undoBatchId", "fingerprint");
        var revision = OperationPlanService.readRevision(body);
        var number = body.path("undoBatchId");
        var supplied = body.path("fingerprint");
        if (!number.isString() || !number.asString().matches("[1-9][0-9]{0,9}")
                || !supplied.isString() || !supplied.asString().matches("[0-9a-f]{64}")) {
            throw new Problem(400, "INVALID_REQUEST", "请检查撤销确认内容");
        }
        byte[] fingerprint = HexFormat.of().parseHex(supplied.asString());
        var prepared = transactions.execute(status -> prepareConfirmation(actor, id, revision, number.asString(), fingerprint, selection));
        Set<String> blocked = new HashSet<>();
        Set<Ref> blockedTargets = new HashSet<>();
        Map<Ref, String> revisionsAfterReversal = new HashMap<>();
        for (var step : prepared.steps()) {
            var target = step.targetRef();
            if (blocked.contains(step.stepId()) || blockedTargets.contains(target)) {
                if (target != null) blockedTargets.add(target);
                markBlocked(step.stepId(), blocked, prepared.dependencies());
                recordUncommitted(id, prepared, step, "SKIPPED", "DEPENDENCY_NOT_REVERSED");
                continue;
            }
            try {
                var output = transactions.execute(status -> applyConfirmedReversal(actor, id, prepared, step, revisionsAfterReversal));
                if (step.edit() != null || step.restore() != null) {
                    JsonNode value = json.valueToTree(output);
                    revisionsAfterReversal.put(target, PosId.fromJson(value.path("revision")).decimal());
                }
            } catch (Problem | DataAccessException | Failure | AssetService.Failure failure) {
                if (target != null) blockedTargets.add(target);
                markBlocked(step.stepId(), blocked, prepared.dependencies());
                recordUncommitted(id, prepared, step, "FAILED",
                        failure instanceof DataAccessException ? "REVERSE_WRITE_FAILED" : "UNDO_CONFLICT");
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

    private byte[] undoFingerprint(Proposals proposals, Set<String> selection) {
        return digest(json.writeValueAsString(selection.isEmpty() ? proposals.steps()
                : List.of(selection.stream().sorted().toList(), proposals.steps())));
    }

    private static Set<String> readSelection(JsonNode body, String... required) {
        var fields = new HashSet<>(List.of(required));
        fields.add("stepIds");
        if (!body.isObject() || !fields.containsAll(body.propertyNames())) {
            throw new Problem(400, "INVALID_REQUEST", "请检查撤销范围");
        }
        var raw = body.path("stepIds");
        if (raw.isMissingNode()) return Set.of();
        if (!raw.isArray() || raw.isEmpty() || raw.size() > 50) {
            throw new Problem(400, "INVALID_REQUEST", "请选择有效的撤销步骤");
        }
        var selection = new HashSet<String>();
        for (var step : raw) {
            if (!step.isString() || !selection.add(step.asString())) {
                throw new Problem(400, "INVALID_REQUEST", "请选择有效且不重复的撤销步骤");
            }
        }
        return selection;
    }

    private Prepared prepareConfirmation(SessionActor actor, UUID id, PosId revision, String number,
                                         byte[] fingerprint, Set<String> selection) {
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
        var proposals = proposals(actor, id, plan.version(), selection);
        if (proposals.steps().isEmpty() || (!selection.isEmpty() && !proposals.conflicts().isEmpty())
                || !Arrays.equals(fingerprint, undoFingerprint(proposals, selection))) {
            throw conflict();
        }
        var dependencies = dependencies(id, plan.version());
        boolean canClose = proposals.coversAll() && proposals.conflicts().isEmpty();
        jdbc.update("""
                UPDATE operation SET undo_confirmation_revision=?,undo_can_close=?,revision=revision+1 WHERE id=UUID_TO_BIN(?)
                """, revision.toJdbc(), canClose, id.toString());
        int order = 0;
        for (var step : proposals.steps()) {
            jdbc.update("""
                    INSERT INTO operation_undo_step(operation_id,plan_version,undo_batch,step_no,execution_order)
                    VALUES(UUID_TO_BIN(?),?,?,?,?)
                    """, id.toString(), plan.version(), current.number(), step.number(), ++order);
        }
        return new Prepared(current.number(), fingerprint, revision, plan.version(), proposals.steps(), dependencies,
                canClose, accepted);
    }

    private void recordUncommitted(UUID id, Prepared prepared, Instruction step, String state, String reason) {
        jdbc.update("""
                UPDATE operation_undo_step SET state=?,reason_code=?
                WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND undo_batch=? AND step_no=? AND state='PENDING'
                """, state, reason, id.toString(), prepared.version(), prepared.batch(), step.number());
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
            String expected = revisionsAfterReversal.getOrDefault(step.targetRef(), step.revision());
            payload.put("revision", expected);
        }
        if (step.restore() != null) {
            payload.put("recycleItemId", step.restore().itemId()).put("recycleRevision", step.restore().revision());
        }
        if (step.relationship() != null) payload.set("relationship", json.valueToTree(step.relationship()));
        if (step.seriesScope() != null) {
            payload.set("occurrenceRanges", json.valueToTree(step.seriesScope().occurrenceRanges()));
        } else if (step.edit() != null) {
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

    private Map<String, List<String>> dependencies(UUID id, long version) {
        var snapshot = jdbc.queryForObject("""
                SELECT snapshot FROM operation_plan WHERE operation_id=UUID_TO_BIN(?) AND version=?
                """, String.class, id.toString(), version);
        Map<String, List<String>> dependencies = new HashMap<>();
        for (var step : json.readTree(snapshot).path("steps")) {
            var upstream = new ArrayList<String>();
            for (var dependency : step.path("dependsOn")) upstream.add(dependency.asString());
            dependencies.put(step.path("stepId").asString(), upstream);
        }
        return dependencies;
    }

    private Proposals proposals(SessionActor actor, UUID id, long version, Set<String> selection) {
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
        Map<Ref, RevisionChain> chains = new HashMap<>();
        Set<Ref> seriesWithRetainedHistory = new HashSet<>();
        var unselected = rows.stream()
                .filter(row -> row.reversed() == null && !selection.contains(row.stepId())).toList();
        var blocked = new HashSet<String>();
        if (!selection.isEmpty()) {
            var graph = dependencies(id, version);
            for (var row : unselected) markBlocked(row.stepId(), blocked, graph);
            for (String stepId : selection) {
                if (rows.stream().noneMatch(row -> row.reversed() == null && row.stepId().equals(stepId))) {
                    conflicts.add(Map.of("stepId", stepId, "reason", "步骤未成功提交或已撤销"));
                }
            }
        }
        for (var row : rows) {
            if (row.reversed() != null) {
                if (!row.reversed().path("retainedOccurrenceRanges").isEmpty()) {
                    seriesWithRetainedHistory.add(new Ref(ResourceType.CALENDAR_SERIES,
                            PosId.fromJson(row.output().path("seriesId"))));
                }
                continue;
            }
            String stepId = row.stepId();
            if (!selection.isEmpty() && !selection.contains(stepId)) continue;
            if (blocked.contains(stepId)) {
                conflicts.add(Map.of("stepId", stepId, "reason", "有未选中的已完成步骤依赖此步骤，请一并选择后再预览"));
                continue;
            }
            String target = row.output().path("id").asString(null);
            String revision = row.output().path("revision").asString(null);
            String route = row.source().path("action").asString();
            if (row.output().path("originalEdit").isObject() && revision != null) {
                var edit = json.treeToValue(row.output().path("originalEdit"), OperationEditEvidence.Edit.class);
                var ref = edit.target();
                var chain = chain(actor, ref, rows, plannedUnlinks, chains);
                var seriesScope = chain == null ? null : edits.seriesScope(edit);
                if (seriesScope != null && !seriesScope.retainedOccurrenceRanges().isEmpty()) {
                    seriesWithRetainedHistory.add(ref);
                }
                if (seriesScope != null && seriesScope.occurrenceRanges().isEmpty()) {
                    conflicts.add(Map.of("stepId", stepId, "reason", "此次日程变更已无可安全恢复的未来实例"));
                } else if (chain != null) {
                    String expected = row.number() == chain.nextStep() ? chain.revision() : revision;
                    steps.add(new Instruction(row.number(), stepId, ref.id().decimal(), expected, ref.type(),
                            null, null, null, edit, seriesScope));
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
                var restoration = restoreInstruction(actor, row, rows, stepId, revision, plannedUnlinks, chains);
                if (restoration != null) steps.add(restoration);
                else conflicts.add(Map.of("stepId", stepId, "reason", "回收项或事项已变化"));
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
            var ref = new Ref(type, PosId.parse(target));
            var chain = chain(actor, ref, rows, plannedUnlinks, chains);
            if (seriesWithRetainedHistory.contains(ref)) {
                conflicts.add(Map.of("stepId", stepId, "reason", "重复日程有已保留的历史，不能整组移入回收箱"));
            } else if (chain != null && (type == ResourceType.ASSET || !relations.hasOtherLinks(actor, ref, plannedUnlinks))) {
                String expected = row.number() == chain.nextStep() ? chain.revision() : revision;
                steps.add(new Instruction(row.number(), stepId, target, expected, type,
                        type == ResourceType.ASSET ? null : deleteAction(type), null, null, null, null));
            } else {
                conflicts.add(Map.of("stepId", stepId, "reason", "事项已被编辑、删除或新增引用"));
            }
        }
        if (!selection.isEmpty()) {
            steps.removeIf(step -> {
                var target = step.targetRef();
                if (target == null) return false;
                for (var row : rows) {
                    if (row.number() == step.number()) break;
                    if (row.reversed() == null && !selection.contains(row.stepId()) && sameTarget(row, target)) {
                        conflicts.add(Map.of("stepId", step.stepId(), "reason", "同一事项还有未选中的后续变更，请先撤销后续步骤"));
                        return true;
                    }
                }
                return false;
            });
        }
        return new Proposals(steps, conflicts, selection.isEmpty() || unselected.isEmpty());
    }

    private RevisionChain chain(SessionActor actor, Ref target, List<Candidate> rows, Set<PosId> plannedUnlinks,
                                Map<Ref, RevisionChain> chains) {
        if (!chains.containsKey(target)) {
            chains.put(target, safeRevisionChain(actor, target, rows, plannedUnlinks));
        }
        return chains.get(target);
    }

    private RevisionChain safeRevisionChain(SessionActor actor, Ref target, List<Candidate> rows,
                                            Set<PosId> plannedUnlinks) {
        BigDecimal later = null;
        String restoredRevision = null;
        RevisionChain next = null;
        for (var row : rows) {
            if (!sameTarget(row, target)) continue;
            var original = row.output().path("originalEdit");
            var resultRevision = row.output().path("revision");
            if (!resultRevision.isString()) return null;
            var edit = original.isObject() ? json.treeToValue(original, OperationEditEvidence.Edit.class) : null;
            var action = Action.valueOf(row.source().path("action").asString());
            boolean deletion = isDeletion(action);
            boolean creation = isCreation(action);
            if (edit != null && !approvedActions.containsKey(edit.action())) return null;
            if (edit == null && !deletion && !creation) return null;
            var current = PosId.fromJson(resultRevision).toJdbc();
            if (later != null && !current.add(BigDecimal.ONE).equals(later)) return null;
            if (row.reversed() != null) {
                if (next != null || !row.reversed().path("revision").isString()) return null;
                restoredRevision = row.reversed().path("revision").asString();
            } else if (next == null) {
                var expected = restoredRevision == null ? resultRevision.asString() : restoredRevision;
                boolean safe = edit != null ? edits.canRestore(actor, edit, expected)
                        : deletion ? recycle.canRestoreOriginal(actor, target, PosId.parse(expected))
                        : safeToRecycle(actor, target.type(), target.id().decimal(), expected, plannedUnlinks);
                if (!safe) return null;
                next = new RevisionChain(row.number(), expected);
            } else if (edit != null && !edits.referencesStillSafe(actor, edit)) {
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
                relation.left().type(), null, null, new Relationship(restore, relation), null, null);
    }

    private Instruction restoreInstruction(SessionActor actor, Candidate row, List<Candidate> rows,
                                           String stepId, String revision, Set<PosId> plannedUnlinks,
                                           Map<Ref, RevisionChain> chains) {
        var output = row.output();
        var target = output.path("target");
        if (!target.isObject() || revision == null || !output.path("recycleItemId").isString()
                || !output.path("recycleRevision").isString()) return null;

        var ref = json.treeToValue(target, Ref.class);
        var chain = chain(actor, ref, rows, plannedUnlinks, chains);
        if (chain == null) return null;
        String expected = row.number() == chain.nextStep() ? chain.revision() : revision;
        return new Instruction(row.number(), stepId, ref.id().decimal(), expected, ref.type(), null,
                new Restoration(output.path("recycleItemId").asString(), output.path("recycleRevision").asString()),
                null, null, null);
    }

    private static boolean isDeletion(Action action) {
        return action == Action.TODO_DELETE || action == Action.CALENDAR_DELETE || action == Action.NOTE_DELETE;
    }

    private static boolean isCreation(Action action) {
        return action == Action.TODO_CREATE || action == Action.CALENDAR_CREATE || action == Action.NOTE_CREATE
                || action == Action.ASSET_SAVE;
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
                var output = step.seriesScope() == null ? reverse(approvedActions.get(step.edit().action()), actor, payload)
                        : edits.restoreSeries(actor, step.edit(), PosId.fromJson(payload.path("revision")), step.seriesScope());
                if (!edits.referencesStillSafe(actor, step.edit())) throw conflict();
                return output;
            }
            if (step.relationship() != null) {
                var relationship = step.relationship();
                return relationship.restore() ? relations.restoreRemoved(actor, relationship.relation())
                        : relations.removeCreated(actor, relationship.relation());
            }
            if (step.restore() != null) {
                var expected = PosId.fromJson(payload.path("revision"));
                if (!recycle.canRestoreOriginal(actor, step.targetRef(), expected)) throw conflict();
                return recycle.restoreOriginal(actor, new RecycleKey(step.type(), step.restore().itemId()),
                        PosId.parse(step.restore().revision()), expected);
            }
            if (step.type() == ResourceType.ASSET) {
                return assets.recycle(actor, PosId.parse(step.target()), PosId.fromJson(payload.path("revision")));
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

    private record Candidate(int number, JsonNode output, JsonNode source, JsonNode reversed) {
        String stepId() {
            return source.path("stepId").asString();
        }
    }
    public record UndoBatchResult(String undoBatchId, List<UndoStepResult> steps) {}
    public record UndoStepResult(String stepId, String status, String evidence,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) String reason) {}
    private record RevisionChain(int nextStep, String revision) {}
    private record Instruction(int number, String stepId, String target, String revision,
                               ResourceType type, Action deleteAction,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Restoration restore,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Relationship relationship,
                               @JsonInclude(JsonInclude.Include.NON_NULL) OperationEditEvidence.Edit edit,
                               @JsonInclude(JsonInclude.Include.NON_NULL) CalendarSeriesUndo.UndoScope seriesScope) {
        Ref targetRef() {
            return relationship == null ? new Ref(type, PosId.parse(target)) : null;
        }
        String summary() {
            if (seriesScope != null) return "恢复尚未发生的重复日程";
            if (edit != null) return edit.action() == Action.TODO_SET_STATE ? "恢复原待办状态" : "恢复原字段";
            if (relationship != null) return relationship.restore() ? "恢复关联" : "解除关联";
            return restore == null ? "移入回收箱" : "从回收箱恢复";
        }

        Map<String, Object> publicView() {
            var result = new LinkedHashMap<String, Object>();
            result.put("stepId", stepId);
            result.put("target", Map.of("type", type.name(), "id", target));
            result.put("summary", summary());
            if (seriesScope != null) {
                result.put("occurrenceRanges", seriesScope.occurrenceRanges());
                result.put("retainedOccurrenceRanges", seriesScope.retainedOccurrenceRanges());
            }
            return result;
        }
    }
    private record Restoration(String itemId, String revision) {}
    private record Relationship(boolean restore, Relation relation) {}
    private record Proposals(List<Instruction> steps, List<Map<String, String>> conflicts, boolean coversAll) {}
    private record Batch(long number, byte[] fingerprint, BigDecimal confirmedRevision) {}
    private record Prepared(long batch, byte[] fingerprint, PosId confirmationRevision, long version,
                            List<Instruction> steps, Map<String, List<String>> dependencies, boolean canClose,
                            Map<String, Object> accepted) {}
}
