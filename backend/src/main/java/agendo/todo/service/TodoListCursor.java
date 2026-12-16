package agendo.todo.service;

import agendo.common.contract.PhasePorts.Todo;
import agendo.common.contract.PhasePorts.RecycleItem;
import agendo.common.contract.PosId;
import agendo.todo.api.TodoModuleApi.Failure;
import agendo.todo.entity.Todo.Deadline;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class TodoListCursor {
    static final String ORDER = "deadline_date IS NULL,COALESCE(deadline_date,DATE '9999-12-31'),"
            + "COALESCE(deadline_time,TIME '23:59:59'),deadline_time IS NULL,id";
    private static final Set<String> STATUSES = Set.of("OPEN", "OVERDUE", "COMPLETED", "CANCELED");
    private static final Set<String> PRIORITIES = Set.of("NORMAL", "URGENT", "IMPORTANT", "DEFERABLE");
    private static final Set<String> KEYS = Set.of("q", "deadlineFrom", "deadlineTo", "status", "priority", "includeCompleted", "cursor", "limit");
    private final SecretKeySpec signer;

    TodoListCursor() {
        var seed = new byte[32];
        new SecureRandom().nextBytes(seed);
        signer = new SecretKeySpec(seed, "HmacSHA256");
    }

    String encode(PosId owner, Filter filter, Todo todo) {
        var deadline = todo.deadline() == null ? null : Deadline.fromJson(todo.deadline());
        var value = todo.id().decimal() + "|" + (deadline == null ? "" : deadline.date()) + "|"
                + (deadline == null || deadline.time() == null ? "" : deadline.time());
        return token(value.getBytes(StandardCharsets.US_ASCII)) + "." + token(signature(owner, filter, value));
    }

    Key decode(PosId owner, Filter filter, String cursor) {
        if (cursor == null) return null;
        if (!cursor.matches("[A-Za-z0-9_-]{1,100}\\.[A-Za-z0-9_-]{43}")) throw invalid();
        try {
            var parts = cursor.split("\\.");
            var decoder = Base64.getUrlDecoder();
            var value = new String(decoder.decode(parts[0]), StandardCharsets.US_ASCII);
            if (!MessageDigest.isEqual(decoder.decode(parts[1]), signature(owner, filter, value))) throw invalid();
            var fields = value.split("\\|", -1);
            return new Key(PosId.parse(fields[0]), fields[1].isEmpty() ? null : LocalDate.parse(fields[1]),
                    fields[2].isEmpty() ? null : LocalTime.parse(fields[2]));
        } catch (IllegalArgumentException invalid) {
            throw invalid();
        }
    }

    private byte[] signature(PosId owner, Filter filter, String value) {
        var query = filter.query() == null ? "" : token(filter.query().getBytes(StandardCharsets.UTF_8));
        return signature(owner.decimal() + "|" + query + "|" + filter.from() + "|" + filter.to()
                + "|" + filter.status() + "|" + filter.priority() + "|" + filter.includeCompleted()
                + "|" + filter.limit() + "|" + value);
    }

    String encodeDeleted(PosId owner, int limit, RecycleItem item) {
        var value = item.id() + "|" + item.deletedAt();
        return token(value.getBytes(StandardCharsets.US_ASCII)) + "." + token(deletedSignature(owner, limit, value));
    }

    DeletedKey decodeDeleted(PosId owner, int limit, String cursor) {
        if (cursor == null) return null;
        if (!cursor.matches("[A-Za-z0-9_-]{1,100}\\.[A-Za-z0-9_-]{43}")) throw invalid();
        try {
            var parts = cursor.split("\\.");
            var decoder = Base64.getUrlDecoder();
            var value = new String(decoder.decode(parts[0]), StandardCharsets.US_ASCII);
            if (!MessageDigest.isEqual(decoder.decode(parts[1]), deletedSignature(owner, limit, value))) throw invalid();
            var fields = value.split("\\|", -1);
            return new DeletedKey(PosId.parse(fields[0]), Instant.parse(fields[1]));
        } catch (IllegalArgumentException invalid) {
            throw invalid();
        }
    }

    private byte[] deletedSignature(PosId owner, int limit, String value) {
        return signature("recycle|" + owner.decimal() + "|" + limit + "|" + value);
    }

    private byte[] signature(String input) {
        try {
            var mac = Mac.getInstance(signer.getAlgorithm());
            mac.init(signer);
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    record DeletedKey(PosId id, Instant time) {}

    private static String token(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static Failure invalid() {
        return new Failure(400, "INVALID_REQUEST", "待办筛选条件或游标无效");
    }

    record Key(PosId id, LocalDate date, LocalTime time) {
        List<Object> orderValues() {
            return List.of(date == null, date == null ? LocalDate.of(9999, 12, 31) : date,
                    time == null ? LocalTime.of(23, 59, 59) : time, time == null, id.toJdbc());
        }
    }

    record Filter(String query, LocalDate from, LocalDate to, String status, String priority,
                  boolean includeCompleted, int limit) {
        static Filter parse(Map<String, String> input) {
            if (!KEYS.containsAll(input.keySet())) throw invalid();
            var query = input.get("q");
            if (query != null) {
                query = query.replaceAll("^ +| +$", "");
                if (query.isEmpty() || query.codePointCount(0, query.length()) > 200
                        || query.codePoints().anyMatch(Character::isISOControl)) throw invalid();
            }
            var status = input.get("status");
            var priority = input.get("priority");
            if (status != null && !STATUSES.contains(status) || priority != null && !PRIORITIES.contains(priority)) throw invalid();
            var rawLimit = input.getOrDefault("limit", "25");
            var completed = input.getOrDefault("includeCompleted", "false");
            if (!rawLimit.matches("[0-9]{1,3}") || !completed.equals("true") && !completed.equals("false")) throw invalid();
            int limit = Integer.parseInt(rawLimit);
            var from = filterDate(input.get("deadlineFrom"));
            var to = filterDate(input.get("deadlineTo"));
            if (limit < 1 || limit > 100 || from != null && to != null && !from.isBefore(to)) throw invalid();
            return new Filter(query, from, to, status, priority, completed.equals("true"), limit);
        }

        private static LocalDate filterDate(String input) {
            if (input == null) return null;
            try {
                if (input.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return LocalDate.parse(input);
            } catch (java.time.format.DateTimeParseException ignored) {
                // Use the common filter error below.
            }
            throw invalid();
        }
    }
}
