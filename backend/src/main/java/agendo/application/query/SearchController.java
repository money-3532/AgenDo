package agendo.application.query;

import agendo.common.contract.PhasePorts.*;
import agendo.common.http.BusinessRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;

import static agendo.common.http.BusinessRequest.*;

@RestController
@RequestMapping("/api/v1/search")
class SearchController {
    private final BusinessRequest requests;
    private final SearchService search;

    SearchController(BusinessRequest requests, SearchService search) {
        this.requests = requests;
        this.search = search;
    }

    @GetMapping
    Page<SearchHit> search(HttpServletRequest request, @RequestParam String type,
                           @RequestParam(required = false) String q, @RequestParam(required = false) String from,
                           @RequestParam(required = false) String to, @RequestParam(required = false) String status,
                           @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "25") String limit) {
        var actor = requests.actor(request, false);
        var kind = type(type);
        var start = date(from);
        var end = date(to);
        if (kind == ResourceType.ASSET || kind == ResourceType.NOTE && (start != null || end != null)
                || start != null && end != null && !start.isBefore(end)
                || status != null && (kind != ResourceType.TODO
                    || !Set.of("OPEN", "OVERDUE", "COMPLETED", "CANCELED").contains(status))) throw invalid();
        return search.search(actor, new SearchFilter(query(q), List.of(kind), start, end, limit(limit), cursor, status));
    }

    private static String query(String raw) {
        if (raw == null) return null;
        try {
            return text(raw, 200);
        } catch (Failure invalidQuery) {
            throw invalid();
        }
    }

    private static LocalDate date(String raw) {
        if (raw == null) return null;
        try {
            if (!raw.matches("\\d{4}-\\d{2}-\\d{2}")) throw invalid();
            return LocalDate.parse(raw);
        } catch (DateTimeParseException invalidDate) {
            throw invalid();
        }
    }
}
