package agendo.todo.service;

import agendo.common.contract.PhasePorts.CreateTodoRequest;
import agendo.common.contract.PhasePorts.ListFilter;
import agendo.common.contract.PhasePorts.Page;
import agendo.common.contract.PhasePorts.RecycleItem;
import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.ReferenceSnapshot;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PhasePorts.Restored;
import agendo.common.contract.PhasePorts.ReminderScheduleWriter;
import agendo.common.contract.PhasePorts.ReminderEligibility;
import agendo.common.contract.PhasePorts.ReminderTarget;
import agendo.common.contract.PhasePorts.ScheduleIntent;
import agendo.common.contract.PhasePorts.SearchFilter;
import agendo.common.contract.PhasePorts.SearchHit;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.Todo;
import agendo.common.contract.PosId;
import agendo.todo.api.TodoModuleApi;
import agendo.todo.entity.Todo.Deadline;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import static agendo.todo.entity.Todo.BUSINESS_ZONE;

@Service
public class TodoService implements TodoModuleApi, ReminderEligibility {
    private static final Set<String> PRIORITIES = Set.of("NORMAL", "URGENT", "IMPORTANT", "DEFERABLE");
    private static final String FIELDS = "id,revision,title,description,priority,status,reminder_control,resume_at,deadline_date,deadline_time";
    private static final String OVERDUE = "(deadline_date < ? OR (deadline_time IS NOT NULL AND TIMESTAMP(deadline_date,deadline_time) < ?))";
    private final TodoListCursor cursorCodec = new TodoListCursor();
    private final TodoListCursor searchCursorCodec = new TodoListCursor();
    private final TodoListCursor recycleCursorCodec = new TodoListCursor();
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ObjectProvider<ReminderScheduleWriter> reminders;

    public TodoService(JdbcTemplate jdbc, Clock clock, ObjectProvider<ReminderScheduleWriter> reminders) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.reminders = reminders;
    }

    @Override
    @Transactional
    public Todo create(SessionActor actor, CreateTodoRequest command) {
        var fields = command.fields();
        var title = title(fields.path("title"));
        var description = description(fields.path("description"));
        var priority = fields.has("priority") ? priority(fields.path("priority")) : "NORMAL";
        var deadline = Deadline.fromJson(fields.path("deadline"));
        var reminder = TodoReminderPlan.Control.fromRequest(fields.path("reminder"), clock.instant());
        var now = now();
        jdbc.update("""
                INSERT INTO todo(user_id,title,description,priority,deadline_kind,deadline_date,deadline_time,
                deadline_cycle,reminder_control,resume_at,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, actor.userId().toJdbc(), title, description, priority, deadline == null ? null : deadline.type(),
                deadline == null ? null : deadline.date(), deadline == null ? null : deadline.time(),
                deadline == null ? 0 : 1, reminder.mode(), reminder.utcResume(), now, now);
        var id = PosId.fromJdbc(jdbc.queryForObject("SELECT LAST_INSERT_ID()", BigDecimal.class));
        var saved = read(actor, id);
        if (deadline != null) refreshSchedules(actor, saved);
        return saved;
    }

    @Transactional
    public Todo update(SessionActor actor, PosId id, JsonNode fields) {
        var expected = revision(fields);
        var current = read(actor, id, true);
        checkRevision(current, expected);
        var title = fields.has("title") ? title(fields.path("title")) : current.title();
        var description = fields.has("description") ? description(fields.path("description")) : current.description();
        var priority = fields.has("priority") ? priority(fields.path("priority")) : current.priority();
        var previousDeadline = current.deadline() == null ? null : Deadline.fromJson(current.deadline());
        var deadline = fields.has("deadline") ? Deadline.fromJson(fields.path("deadline")) : previousDeadline;
        var deadlineChanged = !Objects.equals(previousDeadline, deadline);
        var previousReminder = TodoReminderPlan.Control.fromJson(current.reminder());
        var reminder = fields.has("reminder")
                ? TodoReminderPlan.Control.fromRequest(fields.path("reminder"), clock.instant()) : previousReminder;
        var reminderChanged = !previousReminder.equals(reminder);
        if (current.title().equals(title) && Objects.equals(current.description(), description)
                && current.priority().equals(priority) && !deadlineChanged && !reminderChanged) {
            return current;
        }
        jdbc.update("""
                UPDATE todo SET title=?,description=?,priority=?,deadline_kind=?,deadline_date=?,deadline_time=?,
                deadline_cycle=deadline_cycle+?,reminder_control=?,resume_at=?,revision=revision+1,updated_at=?
                WHERE user_id=? AND id=?
                """, title, description, priority, deadline == null ? null : deadline.type(),
                deadline == null ? null : deadline.date(), deadline == null ? null : deadline.time(),
                deadlineChanged ? 1 : 0, reminder.mode(), reminder.utcResume(), now(), actor.userId().toJdbc(), id.toJdbc());
        var updated = read(actor, id);
        if ((deadlineChanged || reminderChanged) && (previousDeadline != null || deadline != null)) refreshSchedules(actor, updated);
        return updated;
    }

    @Transactional
    public Todo state(SessionActor actor, PosId id, JsonNode fields) {
        var expected = revision(fields);
        var target = switch (fields.path("action").asString("")) {
            case "COMPLETE" -> "COMPLETED";
            case "CANCEL" -> "CANCELED";
            case "REOPEN" -> "OPEN";
            default -> throw new Failure(400, "INVALID_REQUEST", "待办状态操作无效");
        };
        var current = read(actor, id, true);
        checkRevision(current, expected);
        if (current.status().equals(target)) return current;
        if (!"OPEN".equals(target) && !"OPEN".equals(current.status())) {
            throw new Failure(422, "INVALID_TRANSITION", "请先重开待办，再更改状态");
        }
        jdbc.update("UPDATE todo SET status=?,revision=revision+1,updated_at=? WHERE user_id=? AND id=?",
                target, now(), actor.userId().toJdbc(), id.toJdbc());
        var updated = read(actor, id);
        if (current.deadline() != null) refreshSchedules(actor, updated);
        return updated;
    }

    private void refreshSchedules(SessionActor actor, Todo todo) {
        var now = clock.instant();
        var intents = TodoReminderPlan.candidates(todo, cycle(actor.userId(), todo.id())).stream()
                .filter(intent -> intent.dueAt().isAfter(now)).toList();
        replaceSchedules(actor, todo.id(), intents);
    }

    private String cycle(PosId owner, PosId id) {
        return jdbc.queryForObject("SELECT deadline_cycle FROM todo WHERE user_id=? AND id=?", BigDecimal.class,
                owner.toJdbc(), id.toJdbc()).toBigIntegerExact().toString();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean check(PosId userId, ReminderTarget target, ScheduleIntent intent) {
        if (target.target().type() != ResourceType.TODO || target.occurrenceNo().isPresent()) return false;
        var id = target.target().id();
        try {
            var todo = readOwned(userId, id, true, false);
            return TodoReminderPlan.currentlyEligible(todo, intent, clock.instant())
                    && TodoReminderPlan.candidates(todo, cycle(userId, id)).contains(intent);
        } catch (Failure unavailable) {
            if (unavailable.status() == 404) return false;
            throw unavailable;
        }
    }

    private void replaceSchedules(SessionActor actor, PosId id, List<ScheduleIntent> future) {
        var writer = reminders.getIfAvailable();
        if (writer == null) throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "暂时无法更新待办提醒");
        writer.replace(actor, new ReminderTarget(new Ref(ResourceType.TODO, id), Optional.empty()), future);
    }

    @Transactional
    public Deleted delete(SessionActor actor, PosId id, PosId revision) {
        var current = read(actor, id, true);
        checkRevision(current, revision);
        var now = now();
        jdbc.update("UPDATE todo SET deleted_at=?,revision=revision+1,updated_at=? WHERE user_id=? AND id=?",
                now, now, actor.userId().toJdbc(), id.toJdbc());
        var deleted = read(actor, id, false, true);
        if (current.deadline() != null) replaceSchedules(actor, id, List.of());
        return new Deleted(new Ref(ResourceType.TODO, id), deleted.revision(), id.decimal(), deleted.revision());
    }

    @Override
    @Transactional
    public Restored restore(SessionActor actor, PosId id, PosId revision) {
        var current = read(actor, id, true, true);
        checkRevision(current, revision);
        jdbc.update("UPDATE todo SET deleted_at=NULL,revision=revision+1,updated_at=? WHERE user_id=? AND id=?",
                now(), actor.userId().toJdbc(), id.toJdbc());
        var restored = read(actor, id);
        if (restored.deadline() != null) refreshSchedules(actor, restored);
        return new Restored(new Ref(ResourceType.TODO, id), restored.revision(), List.of());
    }

    @Override
    public Page<RecycleItem> listRecycled(SessionActor actor, ListFilter filter) {
        int limit = filter.limit();
        if (limit < 1 || limit > 100 || !filter.types().equals(List.of(ResourceType.TODO))) {
            throw new Failure(400, "INVALID_REQUEST", "待办回收筛选条件无效");
        }
        var key = recycleCursorCodec.decodeDeleted(actor.userId(), limit, filter.cursor());
        var sql = "SELECT id,revision,title,deleted_at FROM todo WHERE user_id=? AND deleted_at IS NOT NULL";
        var args = key == null ? new Object[]{actor.userId().toJdbc(), limit + 1}
                : new Object[]{actor.userId().toJdbc(), key.time().atOffset(ZoneOffset.UTC).toLocalDateTime(),
                key.id().toJdbc(), limit + 1};
        if (key != null) sql += " AND (deleted_at,id) < (?,?)";
        var rows = jdbc.query(sql + " ORDER BY deleted_at DESC,id DESC LIMIT ?", (row, index) -> {
            var id = PosId.fromJdbc(row.getBigDecimal("id"));
            var deletedAt = row.getObject("deleted_at", LocalDateTime.class).toInstant(ZoneOffset.UTC);
            return new RecycleItem(id.decimal(), new Ref(ResourceType.TODO, id),
                    PosId.fromJdbc(row.getBigDecimal("revision")), row.getString("title"), deletedAt, null, null);
        }, args);
        var page = rows.subList(0, Math.min(rows.size(), limit));
        var cursor = rows.size() > limit ? recycleCursorCodec.encodeDeleted(actor.userId(), limit, page.get(limit - 1)) : null;
        return new Page<>(page, cursor);
    }

    public ReferenceSnapshot referenceSnapshot(SessionActor actor, Ref target) {
        requireTodo(target);
        return jdbc.query("SELECT revision,deleted_at IS NOT NULL AS recycled FROM todo WHERE user_id=? AND id=?",
                (row, index) -> new ReferenceSnapshot(PosId.fromJdbc(row.getBigDecimal("revision")), row.getBoolean("recycled")),
                actor.userId().toJdbc(), target.id().toJdbc()).stream().findFirst()
                .orElseThrow(() -> new Failure(404, "RESOURCE_NOT_FOUND", "待办不存在"));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockRecycled(SessionActor actor, PosId id, PosId revision) {
        checkRevision(read(actor, id, true, true), revision);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void removeRecycled(SessionActor actor, PosId id) {
        jdbc.update("DELETE FROM todo WHERE user_id=? AND id=? AND deleted_at IS NOT NULL",
                actor.userId().toJdbc(), id.toJdbc());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockActive(SessionActor actor, Ref target) {
        requireTodo(target);
        read(actor, target.id(), true);
    }

    private static void requireTodo(Ref target) {
        if (target.type() != ResourceType.TODO) {
            throw new Failure(400, "INVALID_REQUEST", "关联目标须为待办");
        }
    }

    private static void checkRevision(Todo current, PosId expected) {
        if (!current.revision().equals(expected)) {
            throw new Failure(409, "REVISION_CONFLICT", "待办已更新，请重新读取后再保存");
        }
    }

    private static String title(JsonNode input) {
        var title = input.isString() ? input.asString().replaceAll("^ +| +$", "") : "";
        if (title.isEmpty() || title.codePointCount(0, title.length()) > 200
                || title.codePoints().anyMatch(Character::isISOControl)) {
            throw new Failure(400, "INVALID_REQUEST", "请输入有效待办标题");
        }
        return title;
    }

    private static String description(JsonNode input) {
        if (input.isMissingNode() || input.isNull()) return null;
        var text = input.isString() ? input.asString().strip() : "";
        if (text.isEmpty() || text.codePointCount(0, text.length()) > 4000
                || text.codePoints().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\t' && ch != '\r')) {
            throw new Failure(400, "INVALID_REQUEST", "请输入有效待办描述");
        }
        return text;
    }

    private static String priority(JsonNode input) {
        var text = input.asString("");
        if (!input.isString() || !PRIORITIES.contains(text)) {
            throw new Failure(400, "INVALID_REQUEST", "待办优先级无效");
        }
        return text;
    }

    private static PosId revision(JsonNode fields) {
        try {
            return PosId.fromJson(fields.path("revision"));
        } catch (IllegalArgumentException invalid) {
            throw new Failure(400, "INVALID_REQUEST", "待办修订编号无效");
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    public Todo read(SessionActor actor, PosId id) {
        return read(actor, id, false);
    }

    public Page<Todo> list(SessionActor actor, Map<String, String> query) {
        return list(actor, TodoListCursor.Filter.parse(query), query.get("cursor"), cursorCodec);
    }

    public Page<SearchHit> search(SessionActor actor, SearchFilter query) {
        if ((query.from() != null && query.from().getYear() < 1000)
                || (query.to() != null && query.to().getYear() < 1000)) {
            throw new Failure(400, "INVALID_REQUEST", "待办搜索日期无效");
        }
        var filter = new TodoListCursor.Filter(query.q(), query.from(), query.to(), query.status(), null, true, query.limit());
        var page = list(actor, filter, query.cursor(), searchCursorCodec);
        var hits = page.items().stream().map(todo -> {
            var description = todo.description();
            var summary = description == null ? null : description.substring(0,
                    description.offsetByCodePoints(0, Math.min(160, description.codePointCount(0, description.length()))));
            return new SearchHit(new Ref(ResourceType.TODO, todo.id()), todo.title(), summary, null);
        }).toList();
        return new Page<>(hits, page.nextCursor());
    }

    private Page<Todo> list(SessionActor actor, TodoListCursor.Filter filter, String token, TodoListCursor cursors) {
        var cursor = cursors.decode(actor.userId(), filter, token);
        var sql = new StringBuilder("SELECT " + FIELDS + " FROM todo WHERE user_id=? AND deleted_at IS NULL");
        var args = new ArrayList<Object>();
        args.add(actor.userId().toJdbc());
        if (filter.query() != null) {
            sql.append(" AND (title LIKE ? ESCAPE '!' OR description LIKE ? ESCAPE '!')");
            var pattern = "%" + filter.query().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            args.add(pattern);
            args.add(pattern);
        }
        filter(sql, args, "priority=?", filter.priority());
        filter(sql, args, "deadline_date>=?", filter.from());
        filter(sql, args, "deadline_date<?", filter.to());
        var now = clock.instant();
        var businessNow = LocalDateTime.ofInstant(now, BUSINESS_ZONE);
        if ("OPEN".equals(filter.status()) || "OVERDUE".equals(filter.status())) {
            sql.append(" AND status='OPEN' AND ");
            if ("OPEN".equals(filter.status())) sql.append("NOT COALESCE(").append(OVERDUE).append(",FALSE)");
            else sql.append(OVERDUE);
            args.add(businessNow.toLocalDate());
            args.add(businessNow);
        } else if (filter.status() != null) {
            filter(sql, args, "status=?", filter.status());
        } else if (!filter.includeCompleted()) {
            sql.append(" AND status<>'COMPLETED'");
        }
        var order = TodoListCursor.ORDER;
        if (cursor != null) {
            sql.append(" AND (").append(order).append(") > (?,?,?,?,?)");
            args.addAll(cursor.orderValues());
        }
        sql.append(" ORDER BY ").append(order).append(" LIMIT ?");
        args.add(filter.limit() + 1);
        var rows = jdbc.query(sql.toString(), (row, index) -> map(row, now), args.toArray());
        var page = rows.subList(0, Math.min(rows.size(), filter.limit()));
        var next = page.size() < rows.size() ? cursors.encode(actor.userId(), filter, page.get(page.size() - 1)) : null;
        return new Page<>(List.copyOf(page), next);
    }

    private static void filter(StringBuilder sql, ArrayList<Object> args, String expression, Object value) {
        if (value == null) return;
        sql.append(" AND ").append(expression);
        args.add(value);
    }

    private Todo read(SessionActor actor, PosId id, boolean lock) {
        return read(actor, id, lock, false);
    }

    private Todo read(SessionActor actor, PosId id, boolean lock, boolean deleted) {
        return readOwned(actor.userId(), id, lock, deleted);
    }

    private Todo readOwned(PosId owner, PosId id, boolean lock, boolean deleted) {
        var sql = "SELECT " + FIELDS + " " + """
                FROM todo WHERE user_id=? AND id=? AND deleted_at
                """ + (deleted ? " IS NOT NULL" : " IS NULL");
        var now = clock.instant();
        return jdbc.query(lock ? sql + " FOR UPDATE" : sql, (row, index) -> map(row, now),
                owner.toJdbc(), id.toJdbc()).stream().findFirst()
                .orElseThrow(() -> new Failure(404, "RESOURCE_NOT_FOUND", "待办不存在"));
    }

    private static Todo map(ResultSet row, Instant now) throws SQLException {
        var date = row.getObject("deadline_date", LocalDate.class);
        var deadline = date == null ? null : new Deadline(date, row.getObject("deadline_time", LocalTime.class));
        var status = row.getString("status");
        var display = status.equals("OPEN") && deadline != null && deadline.overdueAt(now) ? "OVERDUE" : status;
        var resume = row.getObject("resume_at", LocalDateTime.class);
        var reminder = new TodoReminderPlan.Control(row.getString("reminder_control"),
                resume == null ? null : resume.toInstant(ZoneOffset.UTC));
        return new Todo(PosId.fromJdbc(row.getBigDecimal("id")), PosId.fromJdbc(row.getBigDecimal("revision")),
                row.getString("title"), row.getString("description"), deadline == null ? null : deadline.toJson(),
                row.getString("priority"), reminder.toJson(), reminder.effectiveAt(now), status, display);
    }
}
