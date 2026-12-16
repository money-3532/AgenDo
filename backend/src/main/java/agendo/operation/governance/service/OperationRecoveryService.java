package agendo.operation.governance.service;

import agendo.application.usecase.execution.ExecutionReceiptService;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.SessionExitHandler;
import agendo.common.contract.PhasePorts.ExecutionIdentity;
import agendo.common.contract.PhasePorts.ReceiptStatus;
import agendo.common.contract.PosId;
import agendo.operation.governance.service.OperationPlanService.Problem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class OperationRecoveryService implements SessionExitHandler {
    private final JdbcTemplate jdbc;
    private final OperationRunner runner;
    private final ExecutionReceiptService receipts;

    public OperationRecoveryService(JdbcTemplate jdbc, OperationRunner runner, ExecutionReceiptService receipts) {
        this.jdbc = jdbc;
        this.runner = runner;
        this.receipts = receipts;
    }

    @Transactional
    public Map<String, Object> retry(SessionActor actor, UUID id, JsonNode body) {
        var version = body.path("planVersion");
        if (!body.isObject() || body.size() != 2 || !version.isIntegralNumber() || !version.canConvertToLong()
                || version.asLong() < 1 || version.asLong() > 4_294_967_295L) {
            throw new Problem(400, "INVALID_REQUEST", "请提供计划的当前版本和修订");
        }
        var plan = locked(actor, id, JsonNodeFactory.instance.objectNode().set("revision", body.path("revision")));
        if (version.asLong() != plan.version()) {
            throw new Problem(409, "PLAN_CHANGED", "计划版本已变化，请核对后重试");
        }
        if (!plan.confirmed() || !actor.sessionId().equals(plan.session()) || !receipts.sessionCanContinue(actor)
                || "AUTH_REVOKED".equals(plan.stopReason()) || !(plan.phase().equals("FINISHED")
                || plan.phase().equals("RECONCILING"))) {
            throw new Problem(409, "STATE_CONFLICT", "该计划当前无法重试");
        }
        if (plan.phase().equals("RECONCILING")) {
            settleUnknown(actor, id, plan);
        }
        int reopened = jdbc.update("""
                UPDATE operation_step SET state='PENDING',reason_code=NULL
                WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND state IN ('FAILED','SKIPPED')
                """, id.toString(), plan.version());
        if (reopened == 0) {
            throw new Problem(409, "STATE_CONFLICT", "没有可重试的步骤");
        }
        jdbc.update("""
                UPDATE operation SET phase='RUNNING',revision=revision+1,generation=generation+1,stop_reason=NULL
                WHERE id=UUID_TO_BIN(?)
                """, id.toString());
        runner.scheduleAfterCommit(actor, id);
        return accepted(id, plan, "RUNNING");
    }

    @Transactional
    public Map<String, Object> stop(SessionActor actor, UUID id, JsonNode body) {
        var plan = locked(actor, id, body);
        String phase = stopUnclaimed(id, plan.version(), "USER_STOP");
        return accepted(id, plan, phase);
    }

    @Transactional
    public void closeShortcut(SessionActor actor, UUID id, JsonNode body) {
        var plan = locked(actor, id, body);
        if (!plan.phase().equals("FINISHED")) {
            throw new Problem(409, "RESULT_PENDING", "请先停止计划并核实在途结果");
        }
        jdbc.update("""
                UPDATE operation SET shortcut_closed_at=UTC_TIMESTAMP(3),revision=revision+1
                WHERE id=UUID_TO_BIN(?) AND shortcut_closed_at IS NULL
                """, id.toString());
    }

    @Override
    public void onExit(SessionActor actor) {
        var owned = jdbc.queryForList("""
                SELECT BIN_TO_UUID(id) AS id FROM operation
                WHERE user_id=? AND session_id=UUID_TO_BIN(?) AND phase IN ('READY','DRAFT','RUNNING','RECONCILING')
                ORDER BY id
                """, String.class, actor.userId().toJdbc(), actor.sessionId().toString());
        for (String id : owned) {
            Long version = jdbc.queryForObject("SELECT current_version FROM operation WHERE id=UUID_TO_BIN(?) FOR UPDATE",
                    Long.class, id);
            stopUnclaimed(UUID.fromString(id), version, "AUTH_REVOKED");
        }
    }

    private String stopUnclaimed(UUID id, long version, String reason) {
        jdbc.update("""
                UPDATE operation_step SET state='SKIPPED',reason_code=?
                WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND state='PENDING'
                """, reason, id.toString(), version);
        var committed = jdbc.queryForList("""
                SELECT s.step_no FROM operation_step s JOIN execution_receipt r
                    ON r.operation_id=s.operation_id AND r.plan_version=s.plan_version AND r.step_no=s.step_no
                WHERE s.operation_id=UUID_TO_BIN(?) AND s.plan_version=? AND s.state IN ('RUNNING','UNKNOWN')
                    AND r.direction='FORWARD' AND r.committed_at IS NOT NULL
                """, Integer.class, id.toString(), version);
        if (!committed.isEmpty()) {
            jdbc.update("UPDATE operation SET phase='RECONCILING' WHERE id=UUID_TO_BIN(?)", id.toString());
            for (int step : committed) {
                jdbc.update("""
                        UPDATE operation_step SET state='SUCCEEDED',reason_code=NULL
                        WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND step_no=?
                        """, id.toString(), version, step);
            }
        }
        boolean hasPendingResult = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM operation_step
                WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND state IN ('RUNNING','UNKNOWN'))
                """, Boolean.class, id.toString(), version));
        String phase = hasPendingResult ? "RECONCILING" : "FINISHED";
        jdbc.update("UPDATE operation SET stop_reason=?,phase=?,revision=revision+1 WHERE id=UUID_TO_BIN(?)",
                reason, phase, id.toString());
        return phase;
    }

    private void settleUnknown(SessionActor actor, UUID id, Locked plan) {
        // A worker may still own an in-flight step after a user requests stop.
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM operation_step WHERE operation_id=UUID_TO_BIN(?)
                AND plan_version=? AND state='RUNNING')
                """, Boolean.class, id.toString(), plan.version()))) {
            throw new Problem(409, "RESULT_PENDING", "仍有步骤在执行，请稍后核对");
        }
        var unknown = jdbc.query("""
                SELECT s.step_no, o.generation,
                  JSON_UNQUOTE(JSON_EXTRACT(p.snapshot, CONCAT('$.steps[',s.step_no-1,'].stepId'))) AS step_id
                FROM operation_step s JOIN operation o ON o.id=s.operation_id
                JOIN operation_plan p ON p.operation_id=s.operation_id AND p.version=s.plan_version
                WHERE s.operation_id=UUID_TO_BIN(?) AND s.plan_version=? AND s.state='UNKNOWN'
                """, (row, index) -> new Unknown(row.getInt("step_no"), row.getString("step_id"),
                row.getLong("generation")), id.toString(), plan.version());
        for (var step : unknown) {
            var identity = new ExecutionIdentity(id, plan.version(), step.id(), "FORWARD", Optional.empty(), step.generation());
            var evidence = receipts.verify(actor, identity, true).status();
            if (evidence == ReceiptStatus.UNKNOWN) {
                throw new Problem(409, "RESULT_PENDING", "原执行结果仍待核实");
            }
            jdbc.update("""
                    UPDATE operation_step SET state=?,reason_code=NULL
                    WHERE operation_id=UUID_TO_BIN(?) AND plan_version=? AND step_no=?
                    """, evidence == ReceiptStatus.COMMITTED ? "SUCCEEDED" : "FAILED", id.toString(), plan.version(), step.number());
        }
    }

    Locked locked(SessionActor actor, UUID id, JsonNode body) {
        if (!body.isObject() || body.size() != 1) {
            throw new Problem(400, "INVALID_REQUEST", "请提供计划的最新修订");
        }
        PosId revision = OperationPlanService.readRevision(body);
        var plan = jdbc.query("""
                SELECT BIN_TO_UUID(o.session_id) AS session, o.phase, o.revision, o.current_version, o.stop_reason,
                    p.confirmed_at
                FROM operation o JOIN operation_plan p ON p.operation_id=o.id AND p.version=o.current_version
                WHERE o.id=UUID_TO_BIN(?) AND o.user_id=? FOR UPDATE OF o
                """, (row, index) -> new Locked(UUID.fromString(row.getString("session")), row.getString("phase"),
                PosId.fromJdbc(row.getBigDecimal("revision")), row.getLong("current_version"),
                row.getString("stop_reason"), row.getTimestamp("confirmed_at") != null),
                id.toString(), actor.userId().toJdbc()).stream().findFirst()
                .orElseThrow(() -> new Problem(404, "RESOURCE_NOT_FOUND", "找不到此计划"));
        if (!revision.equals(plan.revision())) {
            throw new Problem(409, "REVISION_CONFLICT", "计划已有更新，请刷新后重试");
        }
        return plan;
    }

    private static Map<String, Object> accepted(UUID id, Locked plan, String phase) {
        return Map.of("operationId", id, "revision", plan.revision().toJdbc().add(java.math.BigDecimal.ONE).toPlainString(),
                "phase", phase);
    }

    record Locked(UUID session, String phase, PosId revision, long version, String stopReason, boolean confirmed) {}
    private record Unknown(int number, String id, long generation) {}
}
