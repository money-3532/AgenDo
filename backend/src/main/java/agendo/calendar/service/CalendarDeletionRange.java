package agendo.calendar.service;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

record CalendarDeletionRange(UUID id, long first, long end, long selected, CalendarScopeService.Scope scope,
                             String title, Instant removedAt, boolean purged) {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<CalendarDeletionRange>> LIST = new TypeReference<>() {};

    static List<CalendarDeletionRange> parse(String json) {
        return json == null ? List.of() : JSON.readValue(json, LIST);
    }

    static String serialize(List<CalendarDeletionRange> ranges) {
        return JSON.writeValueAsString(ranges);
    }

    boolean contains(long number) {
        return number >= first && number < end;
    }

    static boolean hidden(List<CalendarDeletionRange> ranges, long number) {
        return ranges.stream().anyMatch(range -> range.contains(number));
    }

    static List<Span> visible(long first, long end, List<CalendarDeletionRange> ranges) {
        return subtract(new Span(first, end), ranges.stream().map(range -> new Span(range.first, range.end)).toList());
    }

    static List<Span> subtract(Span base, List<Span> excluded) {
        var result = new ArrayList<Span>();
        long position = base.first();
        for (var span : excluded.stream().sorted(Comparator.comparingLong(Span::first)).toList()) {
            if (span.first() >= base.end()) break;
            if (span.end() <= position) continue;
            if (span.first() > position) result.add(new Span(position, span.first()));
            position = Math.max(position, span.end());
        }
        if (position < base.end()) result.add(new Span(position, base.end()));
        return result;
    }

    record Span(long first, long end) {
        Long databaseEnd() { return end == Long.MAX_VALUE ? null : end; }
    }
}
