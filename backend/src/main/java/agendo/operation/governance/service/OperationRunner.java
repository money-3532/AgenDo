package agendo.operation.governance.service;

import agendo.application.usecase.execution.ExecutionReceiptService;
import agendo.common.contract.PhasePorts.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

@Component
public class OperationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(OperationRunner.class);
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final TransactionTemplate transactions;
    private final ExecutionReceiptService receipts;
    private final Executor executor;

    public OperationRunner(JdbcTemplate jdbc, JsonMapper json, TransactionTemplate transactions,
                           ExecutionReceiptService receipts, @Qualifier("applicationTaskExecutor") Executor executor) {
        this.jdbc = jdbc;
        this.json = json;
        this.transactions = transactions;
        this.receipts = receipts;
        this.executor = executor;
    }

    public void scheduleAfterCommit(SessionActor actor, UUID operationId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                executor.execute(() -> run(actor, operationId));
            }
        });
    }

    private void run(SessionActor actor, UUID id) {
        try {
            for (var claimed = transactions.execute(status -> claim(actor, id)); claimed != null;
                 claimed = transactions.execute(status -> claim(actor, id))) {
                StepExecution result;
                try {
                    result = receipts.execute(actor, claimed.identity(), claimed.step());
                } catch (RuntimeException failure) {
                    LOG.warn("Operation {} step {} [{}] execution failed; falling back to verify",
                            id, claimed.step().stepId(), claimed.step().action(), failure);
                    result = receipts.verify(actor, claimed.identity(), true);
                }
                var completed = claimed;
                String state = switch (result.status()) {
                    case COMMITTED -> "SUCCEEDED";
                    case NOT_COMMITTED -> "FAILED";
                    case UNKNOWN -> "UNKNOWN";
                };
                transactions.executeWithoutResult(status -> record(actor, completed, state));
                if (state.equals("UNKNOWN")) {
                    return;
                }
            }
        } catch (RuntimeException unavailable) {
            LOG.error("Operation {} requires reconciliation", id, unavailable);
        }
    }

    private Claimed claim(SessionActor actor, UUID id) {
        var active = jdbc.query("""
                SELECT o.current_version,o.generation,p.snapshot
                FROM operation o JOIN operation_plan p ON p.operation_id=o.id AND p.version=o.current_version
                WHERE o.id=UUID_TO_BIN(?) AND o.user_id=? AND o.phase='RUNNING' AND o.stop_reason IS NULL
                FOR UPDATE OF o
                """, (row, index) -> new Active(row.getLong("current_version"), row.getLong("generation"),
                json.readTree(row.getString("snapshot")).path("steps")), id.toString(), actor.userId().toJdbc())
                .stream().findFirst();
        if (active.isEmpty()) {
            return null;
        }
        var plan = active.get();
        Map<String, String> states = new LinkedHashMap<>();
        Map<String, OperationTargetReference.Target> outputs = new LinkedHashMap<>();
        jdbc.query("""
                SELECT s.step_no,s.state,r.result_data
                FROM operation_step s LEFT JOIN execution_receipt r ON r.operation_id=s.operation_id
                  AND r.plan_version=s.plan_version AND r.step_no=s.step_no AND r.direction='FORWARD'
                WHERE s.operation_id=UUID_TO_BIN(?) AND s.plan_version=? ORDER BY s.step_no
                """, row -> {
                    var source = plan.steps().get(row.getInt("step_no") - 1);
                    String stepId = source.path("stepId").asString();
                    states.put(stepId, row.getString("state"));
                    String output = row.getString("result_data");
                    if (output != null) {
                        outputs.put(stepId, new OperationTargetReference.Target(
                                Action.valueOf(source.path("action").asString()), json.readTree(output)));
                    }
                }, id.toString(), plan.version());
        if (states.containsValue("RUNNING") || states.containsValue("UNKNOWN")) {
            return null;
        }
        boolean authorized = receipts.sessionCanContinue(actor);
        if (authorized) {
            for (int index = 0; index < plan.steps().size(); index++) {
                var step = json.treeToValue(plan.steps().get(index), StepSpec.class);
                if (!"PENDING".equals(states.get(step.stepId()))
                        || !step.dependsOn().stream().allMatch(dep -> "SUCCEEDED".equals(states.get(dep)))) {
                    continue;
                }
                int number = index + 1;
                try {
                    step = OperationTargetReference.resolve(step, outputs);
                } catch (IllegalArgumentException invalidTarget) {
                    updateStep(id, plan.version(), number, "FAILED", "TARGET_UNAVAILABLE");
                    states.put(step.stepId(), "FAILED");
                    continue;
                }
                var identity = new ExecutionIdentity(id, plan.version(), step.stepId(), "FORWARD",
                        Optional.empty(), plan.generation());
                receipts.reserve(actor, identity, number, step);
                updateStep(id, plan.version(), number, "RUNNING", null);
                jdbc.update("UPDATE operation SET revision=revision+1 WHERE id=UUID_TO_BIN(?)", id.toString());
                return new Claimed(identity, step, number);
            }
        }
        jdbc.update("""
                UPDATE operation_step SET state='SKIPPED',reason_code=?
                WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND state='PENDING'
                """, authorized ? "DEPENDENCY_FAILED" : "AUTH_REVOKED", id.toString(), plan.version());
        jdbc.update("""
                UPDATE operation SET phase='FINISHED',revision=revision+1,stop_reason=? WHERE id=UUID_TO_BIN(?)
                """, authorized ? null : "AUTH_REVOKED", id.toString());
        return null;
    }

    private void record(SessionActor actor, Claimed claimed, String state) {
        var identity = claimed.identity();
        String id = identity.operationId().toString();
        List<LockedOperation> operations = jdbc.query("""
                SELECT phase,stop_reason FROM operation WHERE id=UUID_TO_BIN(?) AND user_id=? AND generation=? FOR UPDATE
                """, (row, index) -> new LockedOperation(row.getString("phase"), row.getString("stop_reason") != null),
                id, actor.userId().toJdbc(), identity.generation());
        if (operations.isEmpty()) {
            return;
        }
        updateStep(identity.operationId(), identity.planVersion(), claimed.number(), state,
                switch (state) {
                    case "UNKNOWN" -> "RESULT_PENDING";
                    case "FAILED" -> "ACTION_FAILED";
                    default -> null;
                });
        var operation = operations.get(0);
        String phase = state.equals("UNKNOWN") ? "RECONCILING" : operation.stopping() ? "FINISHED" : operation.phase();
        jdbc.update("UPDATE operation SET revision=revision+1,phase=? WHERE id=UUID_TO_BIN(?)", phase, id);
    }

    private void updateStep(UUID id, long version, int number, String state, String reason) {
        jdbc.update("""
                UPDATE operation_step SET state=?,reason_code=?
                WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND step_no=?
                """, state, reason, id.toString(), version, number);
    }

    private record Active(long version, long generation, JsonNode steps) {}
    private record LockedOperation(String phase, boolean stopping) {}
    private record Claimed(ExecutionIdentity identity, StepSpec step, int number) {}
}
