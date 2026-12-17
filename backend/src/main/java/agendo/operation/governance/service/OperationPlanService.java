package agendo.operation.governance.service;

import agendo.common.contract.PhasePorts.Action;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class OperationPlanService {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final OperationRunner runner;
    private final OperationUndoService undo;

    public OperationPlanService(JdbcTemplate jdbc, JsonMapper json, OperationRunner runner, OperationUndoService undo) {
        this.jdbc = jdbc;
        this.json = json;
        this.runner = runner;
        this.undo = undo;
    }

    @Transactional
    public Preview preview(SessionActor actor, UUID key, JsonNode body) {
        if (!body.isObject() || body.size() != 1) {
            throw invalidPlan();
        }
        List<PlanStep> steps = parseSteps(body.path("steps"));
        String snapshot = json.writeValueAsString(canonical(body));
        byte[] fingerprint = digest(snapshot);
        jdbc.queryForObject("SELECT id FROM user_account WHERE id = ? FOR UPDATE", java.math.BigDecimal.class,
                actor.userId().toJdbc());
        var existing = jdbc.query("""
                SELECT BIN_TO_UUID(o.id) AS id, p.fingerprint
                FROM operation o JOIN operation_plan p ON p.operation_id=o.id AND p.version=1
                WHERE o.user_id=? AND o.request_key=UUID_TO_BIN(?)
                """, (row, index) -> new Existing(UUID.fromString(row.getString("id")), row.getBytes("fingerprint")),
                actor.userId().toJdbc(), key.toString()).stream().findFirst();
        if (existing.isPresent()) {
            var previous = existing.get();
            if (!MessageDigest.isEqual(previous.fingerprint(), fingerprint)) {
                throw new Problem(409, "IDEMPOTENCY_CONFLICT", "该请求已用于另一个计划");
            }
            return new Preview(false, payload(previous.id(), fingerprint, steps));
        }

        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO operation(id,user_id,session_id,current_version,phase,created_at,request_key)
                VALUES(UUID_TO_BIN(?),?,UUID_TO_BIN(?),1,'READY',UTC_TIMESTAMP(3),UUID_TO_BIN(?))
                """, id.toString(), actor.userId().toJdbc(), actor.sessionId().toString(), key.toString());
        jdbc.update("""
                INSERT INTO operation_plan(operation_id,version,fingerprint,snapshot)
                VALUES(UUID_TO_BIN(?),1,?,?)
                """, id.toString(), fingerprint, snapshot);
        for (int index = 0; index < steps.size(); index++) {
            jdbc.update("""
                    INSERT INTO operation_step(operation_id,plan_version,step_no,state)
                    VALUES(UUID_TO_BIN(?),1,?,'PENDING')
                    """, id.toString(), index + 1);
        }
        return new Preview(true, payload(id, fingerprint, steps));
    }

    @Transactional
    public Map<String, Object> revise(SessionActor actor, UUID id, JsonNode body) {
        if (!body.isObject() || body.size() != 2) {
            throw invalidPlan();
        }
        var expectedRevision = readRevision(body);
        var nodes = body.path("steps");
        var steps = parseSteps(nodes);
        var plan = current(actor, id, true);
        requireRevision(plan, expectedRevision);
        if (plan.confirmedRevision() != null || !(plan.phase().equals("READY") || plan.phase().equals("DRAFT"))) {
            throw new Problem(409, "STATE_CONFLICT", "该计划已无法修订");
        }
        long version = plan.version() + 1;
        if (version > 4_294_967_295L) {
            throw new Problem(409, "STATE_CONFLICT", "计划已达到版本上限");
        }
        String snapshot = json.writeValueAsString(Map.of("steps", canonical(nodes)));
        jdbc.update("""
                INSERT INTO operation_plan(operation_id,version,fingerprint,snapshot)
                VALUES(UUID_TO_BIN(?),?,?,?)
                """, id.toString(), version, digest(snapshot), snapshot);
        for (int index = 0; index < steps.size(); index++) {
            jdbc.update("""
                    INSERT INTO operation_step(operation_id,plan_version,step_no,state)
                    VALUES(UUID_TO_BIN(?),?,?,'PENDING')
                    """, id.toString(), version, index + 1);
        }
        jdbc.update("UPDATE operation SET current_version=?, revision=revision+1, phase='READY' WHERE id=UUID_TO_BIN(?)",
                version, id.toString());
        return view(actor, id, current(actor, id, false));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> get(SessionActor actor, UUID id) {
        return view(actor, id, current(actor, id, false));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<agendo.common.contract.PhasePorts.ConfirmedResult> confirmedResults(SessionActor actor, UUID id) {
        var current = current(actor, id, false);
        var result = json.valueToTree(view(actor, id, current));
        var reversed = new HashSet<String>();
        for (var batch : result.path("undoBatches")) {
            for (var step : batch.path("steps")) {
                if ("COMMITTED".equals(step.path("evidence").asString())) reversed.add(step.path("stepId").asString());
            }
        }
        var confirmed = new ArrayList<agendo.common.contract.PhasePorts.ConfirmedResult>();
        for (int index = 0; index < current.steps().size(); index++) {
            var spec = current.steps().path(index);
            var settled = result.path("steps").path(index);
            var action = Action.valueOf(spec.path("action").asString());
            if (!(Set.of(Action.CALENDAR_CREATE, Action.TODO_CREATE, Action.NOTE_CREATE, Action.ASSET_SAVE).contains(action))
                    || !"COMMITTED".equals(settled.path("evidence").asString())
                    || reversed.contains(spec.path("stepId").asString())) continue;
            var output = settled.path("output");
            if (!output.path("target").isObject() || !output.path("changed").asBoolean(false)) continue;
            var target = json.treeToValue(output.path("target"), agendo.common.contract.PhasePorts.Ref.class);
            var args = spec.path("args");
            confirmed.add(new agendo.common.contract.PhasePorts.ConfirmedResult(action, target,
                    args.path("title").asString(args.path("displayName").asString("")), output.path("revision").asString("")));
        }
        return List.copyOf(confirmed);
    }

    @Transactional
    public Map<String, Object> confirm(SessionActor actor, UUID id, JsonNode body) {
        var revision = readRevision(body);
        var version = body.path("planVersion");
        var fingerprint = body.path("fingerprint");
        if (!body.isObject() || body.size() != 3 || !version.isIntegralNumber() || !version.canConvertToLong()
                || version.asLong() < 1 || version.asLong() > 4_294_967_295L
                || !fingerprint.isString() || !fingerprint.asString().matches("[0-9a-f]{64}")) {
            throw invalidPlan();
        }
        var plan = current(actor, id, true);
        if (!actor.sessionId().equals(plan.session())) {
            throw new Problem(409, "PLAN_CHANGED", "请在当前会话重新预览并确认计划");
        }
        if (version.asLong() != plan.version() || !fingerprint.asString().equals(plan.fingerprint())) {
            throw new Problem(409, "PLAN_CHANGED", "计划已变化，请重新预览并确认");
        }
        var acceptedRevision = revision.toJdbc().add(java.math.BigDecimal.ONE).toPlainString();
        var accepted = Map.<String, Object>of("operationId", id, "revision", acceptedRevision, "phase", "RUNNING");
        if (revision.equals(plan.confirmedRevision())) {
            return accepted;
        }
        requireRevision(plan, revision);
        if (!plan.phase().equals("READY") || plan.confirmedRevision() != null) {
            throw new Problem(409, "STATE_CONFLICT", "该计划已无法确认");
        }
        jdbc.update("""
                UPDATE operation_plan SET confirmed_at=UTC_TIMESTAMP(3), confirmed_revision=?
                WHERE operation_id=UUID_TO_BIN(?) AND version=?
                """, revision.toJdbc(), id.toString(), plan.version());
        jdbc.update("""
                UPDATE operation SET phase='RUNNING',generation=generation+1,revision=revision+1
                WHERE id=UUID_TO_BIN(?)
                """, id.toString());
        runner.scheduleAfterCommit(actor, id);
        return accepted;
    }

    static PosId readRevision(JsonNode body) {
        try {
            return PosId.fromJson(body.path("revision"));
        } catch (IllegalArgumentException malformed) {
            throw invalidPlan();
        }
    }

    private static void requireRevision(CurrentPlan plan, PosId expected) {
        if (!expected.equals(plan.revision())) {
            throw new Problem(409, "REVISION_CONFLICT", "计划已有更新，请刷新后重试");
        }
    }

    private CurrentPlan current(SessionActor actor, UUID id, boolean lock) {
        return jdbc.query("""
                SELECT BIN_TO_UUID(o.session_id) AS session_id, o.revision, o.phase, o.current_version,
                    p.fingerprint, p.snapshot, p.confirmed_revision
                FROM operation o JOIN operation_plan p ON p.operation_id=o.id AND p.version=o.current_version
                WHERE o.id=UUID_TO_BIN(?) AND o.user_id=?
                """ + (lock ? " FOR UPDATE" : ""), (row, index) -> new CurrentPlan(
                UUID.fromString(row.getString("session_id")), PosId.fromJdbc(row.getBigDecimal("revision")),
                row.getString("phase"), row.getLong("current_version"), HexFormat.of().formatHex(row.getBytes("fingerprint")),
                json.readTree(row.getString("snapshot")).path("steps"), row.getBigDecimal("confirmed_revision") == null
                ? null : PosId.fromJdbc(row.getBigDecimal("confirmed_revision"))),
                id.toString(), actor.userId().toJdbc()).stream().findFirst()
                .orElseThrow(() -> new Problem(404, "RESOURCE_NOT_FOUND", "找不到此计划"));
    }

    private Map<String, Object> view(SessionActor actor, UUID id, CurrentPlan current) {
        var steps = jdbc.query("""
                SELECT s.step_no,s.state,s.reason_code,r.result_data,r.allowed_generation,r.id AS receipt_id
                FROM operation_step s LEFT JOIN execution_receipt r ON r.operation_id=s.operation_id
                AND r.plan_version=s.plan_version AND r.step_no=s.step_no AND r.direction='FORWARD'
                WHERE s.operation_id=UUID_TO_BIN(?) AND s.plan_version=? ORDER BY s.step_no
                """, (row, index) -> {
                    var source = current.steps().get(row.getInt("step_no") - 1);
                    var result = new LinkedHashMap<String, Object>();
                    result.put("stepId", source.path("stepId").asString());
                    String state = row.getString("state");
                    String receipt = row.getString("result_data");
                    result.put("status", receipt == null ? state : "SUCCEEDED");
                    if (receipt != null) {
                        var output = json.readTree(receipt);
                        result.put("evidence", "COMMITTED");
                        result.put("output", publicOutput(source.path("action").asString(), output));
                    } else if (row.getObject("receipt_id") != null) {
                        result.put("evidence", state.equals("FAILED") || row.getObject("allowed_generation") == null
                                ? "NOT_COMMITTED" : "UNKNOWN");
                    }
                    if (receipt == null && row.getString("reason_code") != null) {
                        result.put("reason", row.getString("reason_code"));
                    }
                    return result;
                }, id.toString(), current.version());
        return Map.of("id", id, "revision", current.revision().decimal(), "phase", current.phase(),
                "planVersion", current.version(), "fingerprint", current.fingerprint(), "steps", steps,
                "undoAvailable", undo.available(actor, id), "undoBatches", undo.results(id, current.version()));
    }

    private static Map<String, Object> publicOutput(String action, JsonNode value) {
        var result = new LinkedHashMap<String, Object>();
        var target = action.startsWith("RELATION_") ? value.path("left") : value.path("target");
        if (target.isObject()) {
            result.put("target", Map.of("type", target.path("type").asString(), "id", target.path("id").asString()));
        } else if (action.startsWith("CALENDAR_") && value.path("seriesId").isString()) {
            result.put("target", Map.of("type", "CALENDAR_SERIES", "id", value.path("seriesId").asString()));
        } else if (value.path("id").isString()) {
            String type = action.substring(0, action.indexOf('_'));
            result.put("target", Map.of("type", type.equals("CALENDAR") ? "CALENDAR_EVENT" : type,
                    "id", value.path("id").asString()));
        }
        if (value.path("revision").isString()) {
            result.put("revision", value.path("revision").asString());
        }
        result.put("changed", value.path("changed").asBoolean(true));
        return result;
    }

    private static Map<String, Object> payload(UUID id, byte[] fingerprint, List<PlanStep> steps) {
        return Map.of("id", id, "revision", "1", "phase", "READY", "planVersion", 1,
                "fingerprint", HexFormat.of().formatHex(fingerprint), "undoAvailable", false,
                "steps", steps.stream().map(step -> Map.of("stepId", step.id(), "status", "PENDING")).toList());
    }

    private static List<PlanStep> parseSteps(JsonNode nodes) {
        if (!nodes.isArray() || nodes.isEmpty() || nodes.size() > 50) {
            throw invalidPlan();
        }
        var plan = new LinkedHashMap<String, PlanStep>();
        for (var node : nodes) {
            var id = node.path("stepId");
            var action = node.path("action");
            var args = node.path("args");
            var dependencies = node.path("dependsOn");
            if (!node.isObject() || node.size() != 4 || !validStepId(id) || !action.isString()
                    || !args.isObject() || !dependencies.isArray() || dependencies.size() > 49) {
                throw invalidPlan();
            }
            Action approved;
            try {
                approved = Action.valueOf(action.asString());
            } catch (IllegalArgumentException unsupported) {
                throw invalidPlan();
            }
            var seen = new HashSet<String>();
            for (var dependency : dependencies) {
                if (!validStepId(dependency) || !seen.add(dependency.asString())) {
                    throw invalidPlan();
                }
            }
            if (!OperationTargetReference.valid(approved, args, seen)
                    || plan.putIfAbsent(id.asString(), new PlanStep(id.asString(), Set.copyOf(seen))) != null) {
                throw invalidPlan();
            }
            try {
                OperationDraftValidation.validate(approved, args);
            } catch (agendo.common.http.BusinessRequest.Failure invalid) {
                throw new Problem(422, "VALIDATION_FAILED", invalid.getMessage());
            }
        }
        var resolved = new HashSet<String>();
        while (resolved.size() < plan.size()) {
            int before = resolved.size();
            for (var step : plan.values()) {
                if (resolved.containsAll(step.dependencies())) {
                    resolved.add(step.id());
                }
            }
            if (before == resolved.size()) {
                throw invalidPlan();
            }
        }
        return List.copyOf(plan.values());
    }

    private static boolean validStepId(JsonNode value) {
        return value.isString() && value.asString().matches("[A-Za-z][A-Za-z0-9_-]{0,31}");
    }

    private static Object canonical(JsonNode node) {
        if (node.isObject()) {
            var sorted = new TreeMap<String, Object>();
            node.properties().forEach(field -> sorted.put(field.getKey(), canonical(field.getValue())));
            return sorted;
        }
        if (node.isArray()) {
            var values = new ArrayList<>();
            node.forEach(item -> values.add(canonical(item)));
            return values;
        }
        return node;
    }

    private static byte[] digest(String snapshot) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(snapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Problem invalidPlan() {
        return new Problem(400, "INVALID_REQUEST", "请检查计划的步骤与依赖");
    }

    private record PlanStep(String id, Set<String> dependencies) {}
    private record CurrentPlan(UUID session, PosId revision, String phase, long version, String fingerprint,
                               JsonNode steps, PosId confirmedRevision) {}
    private record Existing(UUID id, byte[] fingerprint) {}
    public record Preview(boolean created, Map<String, Object> operation) {}

    public static class Problem extends RuntimeException {
        private final int status;
        private final String code;

        public Problem(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }
        public String code() { return code; }
    }
}
