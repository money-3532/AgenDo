package agendo.application.recycle;

import agendo.common.contract.PhasePorts.*;
import agendo.common.http.BusinessRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static agendo.common.http.BusinessRequest.*;

@RestController
@RequestMapping("/api/v1/recycle-bin")
class RecycleController {
    private final BusinessRequest requests;
    private final RecycleService recycle;

    RecycleController(BusinessRequest requests, RecycleService recycle) {
        this.requests = requests;
        this.recycle = recycle;
    }

    @GetMapping
    Page<RecycleItem> list(HttpServletRequest request, @RequestParam String type,
                           @RequestParam(defaultValue = "25") String limit, @RequestParam(required = false) String cursor) {
        var actor = requests.actor(request, false);
        var resource = type(type);
        return recycle.owner(resource).list(actor, new ListFilter(List.of(resource), limit(limit), cursor));
    }

    @PostMapping("/{type}/{itemId}/restore")
    Object restore(HttpServletRequest request, @PathVariable String type, @PathVariable String itemId,
                   @RequestBody JsonNode body) {
        var actor = requests.actor(request, true);
        var key = key(type, itemId);
        return recycle.owner(key.type()).restore(actor, key, id(body.path("revision")));
    }

    @PostMapping("/{type}/{itemId}/purge")
    ResponseEntity<?> purge(HttpServletRequest request, @PathVariable String type, @PathVariable String itemId,
                             @RequestBody JsonNode body) {
        var actor = requests.actor(request, true);
        var key = key(type, itemId);
        if (!body.path("confirmed").isBoolean() || !body.path("confirmed").asBoolean()) throw invalid();
        var effect = recycle.owner(key.type()).purge(actor, key, id(body.path("revision")));
        if (effect.assetPurge().isPresent()) return ResponseEntity.accepted().body(effect.assetPurge().get());
        return ResponseEntity.noContent().build();
    }

    private static RecycleKey key(String type, String itemId) {
        try {
            return new RecycleKey(type(type), itemId);
        } catch (IllegalArgumentException invalidKey) {
            throw invalid();
        }
    }
}
