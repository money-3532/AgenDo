package agendo.calendar.service;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.common.http.BusinessRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

@Service
public class CalendarSearch implements OwnedSearch {
    private static final Comparator<Position> ORDER = Comparator.comparing(Position::date)
            .thenComparing(Position::timed).thenComparing(Position::start)
            .thenComparing(position -> position.id().toJdbc())
            .thenComparing(position -> position.occurrence().toJdbc());
    private final JdbcTemplate jdbc;
    private final RecurrenceService recurrence;

    public CalendarSearch(JdbcTemplate jdbc, RecurrenceService recurrence) {
        this.jdbc = jdbc;
        this.recurrence = recurrence;
    }

    @Override
    public Page<SearchHit> search(SessionActor actor, SearchFilter filter) {
        var type = filter.types().get(0);
        var scope = actor.userId().decimal() + "|" + type + "|" + filter.from() + "|"
                + filter.to() + "|" + filter.limit() + "|" + encode(filter.q() == null ? "" : filter.q()) + "|";
        var after = Position.decode(scope, filter.cursor());
        var rows = type == ResourceType.CALENDAR_SERIES ? series(actor, filter, after) : ordinary(actor, filter, after);
        var visible = rows.subList(0, Math.min(rows.size(), filter.limit()));
        return new Page<>(visible.stream().map(event -> new SearchHit(new Ref(type, Position.of(event).id()),
                event.title(), event.description(), event.occurrenceNo(), event)).toList(), rows.size() > filter.limit()
                ? Position.of(visible.get(visible.size() - 1)).encodeIn(scope) : null);
    }

    private List<Event> series(SessionActor actor, SearchFilter filter, Position after) {
        if (after != null && after.occurrence() == null) throw BusinessRequest.invalid();
        var from = filter.from() == null ? LocalDate.of(1000, 1, 1) : filter.from();
        var to = filter.to() == null ? RecurrenceService.MAX_DATE.plusDays(1) : filter.to();
        if (after != null && after.date().isAfter(from)) from = after.date();
        var query = filter.q() == null ? "" : filter.q().toLowerCase(Locale.ROOT);
        return recurrence.range(actor, from, to, filter.limit() + 1,
                fields -> matches(query, fields.title(), fields.description()),
                event -> matches(query, event.title(), event.description())
                        && (after == null || ORDER.compare(Position.of(event), after) > 0))
                .stream().sorted(Comparator.comparing(Position::of, ORDER)).limit(filter.limit() + 1L).toList();
    }

    private static boolean matches(String query, String title, String description) {
        return title.toLowerCase(Locale.ROOT).contains(query)
                || description != null && description.toLowerCase(Locale.ROOT).contains(query);
    }

    private List<Event> ordinary(SessionActor actor, SearchFilter filter, Position after) {
        var sql = new StringBuilder("""
                SELECT * FROM calendar_event WHERE user_id=? AND deleted_at IS NULL AND series_id IS NULL
                """);
        var arguments = new ArrayList<Object>();
        arguments.add(actor.userId().toJdbc());
        if (filter.from() != null) {
            sql.append(" AND first_local_date>=?");
            arguments.add(filter.from());
        }
        if (filter.to() != null) {
            sql.append(" AND first_local_date<?");
            arguments.add(filter.to());
        }
        if (filter.q() != null) {
            sql.append(" AND (LOCATE(?,title)>0 OR LOCATE(?,description)>0)");
            arguments.add(filter.q());
            arguments.add(filter.q());
        }
        if (after != null) {
            sql.append(" AND (first_local_date, NOT all_day, COALESCE(start_local_time,TIME '00:00:00'), id)>(?,?,?,?)");
            arguments.add(after.date());
            arguments.add(after.timed());
            arguments.add(after.start());
            arguments.add(after.id().toJdbc());
        }
        sql.append(" ORDER BY first_local_date, all_day DESC, start_local_time, id LIMIT ?");
        arguments.add(filter.limit() + 1);
        return jdbc.query(sql.toString(), (row, index) -> CalendarService.fields(row).event(
                PosId.fromJdbc(row.getBigDecimal("id")), PosId.fromJdbc(row.getBigDecimal("revision"))),
                arguments.toArray());
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private record Position(LocalDate date, boolean timed, LocalTime start, PosId id, PosId occurrence) {
        static Position of(Event event) {
            return new Position(event.date(), !event.allDay(),
                    event.startTime() == null ? LocalTime.MIDNIGHT : event.startTime(),
                    event.id() == null ? event.seriesId() : event.id(), event.occurrenceNo());
        }

        String encodeIn(String scope) {
            return encode(scope + date + "|" + timed + "|" + start + "|" + id.decimal()
                    + "|" + (occurrence == null ? "" : occurrence.decimal()));
        }

        static Position decode(String scope, String token) {
            if (token == null) return null;
            try {
                if (token.length() > 2048) throw BusinessRequest.invalid();
                var value = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
                if (!value.startsWith(scope)) throw BusinessRequest.invalid();
                var fields = value.substring(scope.length()).split("\\|", -1);
                if (fields.length != 5 || !List.of("true", "false").contains(fields[1])) {
                    throw BusinessRequest.invalid();
                }
                return new Position(LocalDate.parse(fields[0]), Boolean.parseBoolean(fields[1]),
                        LocalTime.parse(fields[2]), PosId.parse(fields[3]),
                        fields[4].isEmpty() ? null : PosId.parse(fields[4]));
            } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
                throw BusinessRequest.invalid();
            }
        }
    }
}
