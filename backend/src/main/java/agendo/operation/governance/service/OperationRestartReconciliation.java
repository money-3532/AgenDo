package agendo.operation.governance.service;

import agendo.application.usecase.execution.ExecutionReceiptService;
import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

@Component
public class OperationRestartReconciliation {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ExecutionReceiptService receipts;

    public OperationRestartReconciliation(JdbcTemplate jdbc, TransactionTemplate transactions,
                                          ExecutionReceiptService receipts) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.receipts = receipts;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void settleInterruptedPlans() {
        settleInterruptedUndo();
        var operations = jdbc.query("""
                SELECT BIN_TO_UUID(id) AS id,user_id FROM operation WHERE phase IN ('RUNNING','RECONCILING')
                """, (row, index) -> new Interrupted(row.getString("id"), PosId.fromJdbc(row.getBigDecimal("user_id"))));
        for (var operation : operations) {
            transactions.executeWithoutResult(status -> settle(operation));
        }
    }

    private void settleInterruptedUndo() {
        var users = jdbc.queryForList("""
                SELECT DISTINCT o.user_id FROM operation o JOIN operation_undo_step s ON s.operation_id=o.id
                LEFT JOIN execution_receipt r ON r.operation_id=s.operation_id AND r.plan_version=s.plan_version
                  AND r.step_no=s.step_no AND r.direction='REVERSE' AND r.confirmation_batch=s.undo_batch
                  AND r.committed_at IS NOT NULL
                WHERE s.state='PENDING' AND r.id IS NULL
                """, BigDecimal.class);
        for (var user : users) {
            transactions.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM user_account WHERE id=? FOR UPDATE", BigDecimal.class, user);
                jdbc.update("""
                        UPDATE operation_undo_step s JOIN operation o ON o.id=s.operation_id
                        LEFT JOIN execution_receipt r ON r.operation_id=s.operation_id AND r.plan_version=s.plan_version
                          AND r.step_no=s.step_no AND r.direction='REVERSE' AND r.confirmation_batch=s.undo_batch
                          AND r.committed_at IS NOT NULL
                        SET s.state='SKIPPED',s.reason_code='PROCESS_RESTART'
                        WHERE o.user_id=? AND s.state='PENDING' AND r.id IS NULL
                        """, user);
            });
        }
    }

    private void settle(Interrupted operation) {
        var user = operation.user();
        String id = operation.id();
        jdbc.queryForObject("SELECT id FROM user_account WHERE id=? FOR UPDATE", BigDecimal.class, user.toJdbc());
        var plans = jdbc.query("""
                SELECT BIN_TO_UUID(session_id) AS session_id,current_version,generation FROM operation
                WHERE id=UUID_TO_BIN(?) AND phase IN ('RUNNING','RECONCILING') FOR UPDATE
                """, (row, index) -> new Active(new SessionActor(user, UUID.fromString(row.getString("session_id"))),
                row.getLong("current_version"), row.getLong("generation")), id);
        if (plans.isEmpty()) return;
        var plan = plans.get(0);
        jdbc.update("""
                UPDATE operation SET phase='RECONCILING',stop_reason=COALESCE(stop_reason,'PROCESS_RESTART')
                WHERE id=UUID_TO_BIN(?)
                """, id);
        jdbc.update("""
                UPDATE operation_step SET state='SKIPPED',reason_code='PROCESS_RESTART'
                WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND state='PENDING'
                """, id, plan.version());
        var claimed = jdbc.query("""
                SELECT s.step_no,JSON_UNQUOTE(JSON_EXTRACT(p.snapshot, CONCAT('$.steps[',s.step_no-1,'].stepId'))) AS step_id
                FROM operation_step s JOIN operation_plan p ON p.operation_id=s.operation_id AND p.version=s.plan_version
                WHERE s.operation_id=UUID_TO_BIN(?) AND s.plan_version=? AND s.state IN ('RUNNING','UNKNOWN')
                """, (row, index) -> new Claimed(row.getInt("step_no"), row.getString("step_id")), id, plan.version());
        boolean unresolved = false;
        for (var step : claimed) {
            var identity = new ExecutionIdentity(UUID.fromString(id), plan.version(), step.id(), "FORWARD",
                    Optional.empty(), plan.generation());
            var result = receipts.verify(plan.actor(), identity, true).status();
            unresolved |= result == ReceiptStatus.UNKNOWN;
            String state = switch (result) {
                case COMMITTED -> "SUCCEEDED";
                case NOT_COMMITTED -> "FAILED";
                case UNKNOWN -> "UNKNOWN";
            };
            jdbc.update("""
                    UPDATE operation_step SET state=?,reason_code=?
                    WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND step_no=?
                    """, state, result == ReceiptStatus.COMMITTED ? null : "PROCESS_RESTART", id, plan.version(), step.number());
        }
        jdbc.update("UPDATE operation SET phase=?,revision=revision+1 WHERE id=UUID_TO_BIN(?)",
                unresolved ? "RECONCILING" : "FINISHED", id);
    }

    private record Interrupted(String id, PosId user) {}
    private record Active(SessionActor actor, long version, long generation) {}
    private record Claimed(int number, String id) {}
}
