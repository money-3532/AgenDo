package agendo.application.usecase.execution;

import agendo.common.contract.PhasePorts.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class ExecutionReceiptService implements ConfirmedStepExecutor {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final OperationEditEvidence edits;
    private final Map<Action, ActionBinding<?, ?>> bindings = new EnumMap<>(Action.class);

    public ExecutionReceiptService(JdbcTemplate jdbc, JsonMapper json, List<ActionBinding<?, ?>> configuredActions,
                                   OperationEditEvidence edits) {
        this.jdbc = jdbc;
        this.json = json;
        this.edits = edits;
        for (var binding : configuredActions) {
            if (bindings.putIfAbsent(binding.action(), binding) != null) {
                throw new IllegalStateException("Duplicate approved action: " + binding.action());
            }
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reserve(SessionActor actor, ExecutionIdentity identity, int stepNo, StepSpec step) {
        jdbc.update("""
                INSERT INTO execution_receipt(user_id,operation_id,plan_version,step_no,direction,
                    allowed_generation,parameter_fingerprint)
                VALUES(?,UUID_TO_BIN(?),?,?,'FORWARD',?,?)
                ON DUPLICATE KEY UPDATE allowed_generation=IF(committed_at IS NULL,?,allowed_generation)
                """, actor.userId().toJdbc(), identity.operationId().toString(), identity.planVersion(), stepNo,
                identity.generation(), fingerprint(step), identity.generation());
    }

    @Override
    @Transactional
    public StepExecution execute(SessionActor actor, ExecutionIdentity identity, StepSpec step) {
        boolean enabled = lockAccount(actor);
        var entry = receipt(actor, identity, true);
        if (entry.isEmpty()) {
            return result(ReceiptStatus.UNKNOWN, null);
        }
        var receipt = entry.get();
        if (!MessageDigest.isEqual(receipt.fingerprint(), fingerprint(step))) {
            throw new IllegalArgumentException("Execution parameters differ from the reserved action");
        }
        if (receipt.output() != null) {
            return result(ReceiptStatus.COMMITTED, receipt.output());
        }
        if (!enabled || !sessionCanContinue(actor) || !Long.valueOf(identity.generation()).equals(receipt.generation())) {
            return result(ReceiptStatus.NOT_COMMITTED, null);
        }
        var binding = bindings.get(step.action());
        if (binding == null) {
            return result(ReceiptStatus.NOT_COMMITTED, null);
        }
        var previous = edits.beforeEdit(actor, step);
        JsonNode output = apply(binding, actor, step.args());
        if (output instanceof ObjectNode record && !record.has("changed")
                && step.args().path("revision").isString() && record.path("revision").isString()) {
            record.put("changed", !record.path("revision").equals(step.args().path("revision")));
        }
        boolean changed = output.path("changed").asBoolean(true);
        if (changed && previous != null && output instanceof ObjectNode record) {
            record.set("originalEdit", json.valueToTree(edits.committed(actor, previous)));
        }
        Object changeSequence = changed ? jdbc.queryForObject("""
                SELECT COALESCE(MAX(change_seq),0)+1 FROM execution_receipt WHERE user_id=?
                """, java.math.BigDecimal.class, actor.userId().toJdbc()) : null;
        jdbc.update("""
                UPDATE execution_receipt SET committed_at=UTC_TIMESTAMP(3), result_data=?, change_seq=?
                WHERE id=?
                """, json.writeValueAsString(output), changeSequence, receipt.id());
        return result(ReceiptStatus.COMMITTED, output);
    }

    @Override
    @Transactional
    public StepExecution verify(SessionActor actor, ExecutionIdentity identity, boolean reconcile) {
        if (reconcile) {
            lockAccount(actor);
        }
        var entry = receipt(actor, identity, reconcile);
        if (entry.isEmpty()) {
            return result(ReceiptStatus.UNKNOWN, null);
        }
        var receipt = entry.get();
        if (receipt.output() != null) {
            return result(ReceiptStatus.COMMITTED, receipt.output());
        }
        if (reconcile && Long.valueOf(identity.generation()).equals(receipt.generation())) {
            jdbc.update("UPDATE execution_receipt SET allowed_generation=NULL WHERE id=?", receipt.id());
            return result(ReceiptStatus.NOT_COMMITTED, null);
        }
        return result(receipt.generation() == null ? ReceiptStatus.NOT_COMMITTED : ReceiptStatus.UNKNOWN, null);
    }

    public boolean sessionCanContinue(SessionActor actor) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM user_session s JOIN user_account a ON a.id=s.user_id
                WHERE s.id=UUID_TO_BIN(?) AND s.user_id=? AND s.revoked_at IS NULL AND a.enabled=TRUE)
                """, Boolean.class, actor.sessionId().toString(), actor.userId().toJdbc()));
    }

    private boolean lockAccount(SessionActor actor) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT enabled FROM user_account WHERE id=? FOR UPDATE",
                Boolean.class, actor.userId().toJdbc()));
    }

    private Optional<Receipt> receipt(SessionActor actor, ExecutionIdentity identity, boolean lock) {
        if (!"FORWARD".equals(identity.direction()) || identity.undoBatchId().isPresent()) {
            return Optional.empty();
        }
        return jdbc.query("""
                SELECT r.id, r.parameter_fingerprint, r.allowed_generation, r.result_data
                FROM execution_receipt r JOIN operation_plan p ON p.operation_id=r.operation_id AND p.version=r.plan_version
                WHERE r.user_id=? AND r.operation_id=UUID_TO_BIN(?) AND r.plan_version=? AND r.direction='FORWARD'
                  AND JSON_UNQUOTE(JSON_EXTRACT(p.snapshot, CONCAT('$.steps[',r.step_no-1,'].stepId')))=?
                """ + (lock ? " FOR UPDATE OF r" : ""), (row, index) -> {
                    String output = row.getString("result_data");
                    return new Receipt(row.getBigDecimal("id"), row.getBytes("parameter_fingerprint"),
                            row.getObject("allowed_generation", Long.class), output == null ? null : json.readTree(output));
                }, actor.userId().toJdbc(), identity.operationId().toString(), identity.planVersion(),
                identity.stepId()).stream().findFirst();
    }

    private <A, R> JsonNode apply(ActionBinding<A, R> binding, SessionActor actor, JsonNode args) {
        A payload = binding.payloadType().cast(json.treeToValue(args, binding.payloadType()));
        R output = binding.handler().apply(actor, payload);
        if (output == null) {
            throw new IllegalStateException("Approved action must return its committed output");
        }
        return json.valueToTree(binding.resultType().cast(output));
    }

    private byte[] fingerprint(StepSpec step) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(json.writeValueAsString(step).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static StepExecution result(ReceiptStatus status, JsonNode output) {
        return new StepExecution(status, Optional.ofNullable(output).map(StepOutput::new));
    }

    private record Receipt(java.math.BigDecimal id, byte[] fingerprint, Long generation, JsonNode output) {}
}
