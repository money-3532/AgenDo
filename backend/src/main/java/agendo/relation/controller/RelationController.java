package agendo.relation.controller;

import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.http.BusinessRequest;
import agendo.relation.service.RelationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static agendo.common.http.BusinessRequest.*;

@RestController
@RequestMapping("/api/v1/relations")
public class RelationController {
    private final BusinessRequest requests;
    private final RelationService relations;

    public RelationController(BusinessRequest requests, RelationService relations) {
        this.requests = requests;
        this.relations = relations;
    }

    @PostMapping
    ResponseEntity<?> create(HttpServletRequest request, @RequestBody JsonNode body) {
        var saved = relations.create(requests.actor(request, true), ref(body.path("left")), ref(body.path("right")));
        return ResponseEntity.status(saved.created() ? 201 : 200).body(saved.relation());
    }

    @GetMapping
    Object list(HttpServletRequest request, @RequestParam String type, @RequestParam String id,
                @RequestParam(defaultValue = "25") String limit, @RequestParam(required = false) String cursor) {
        return relations.list(requests.actor(request, false), new Ref(type(type), id(id)), limit(limit), cursor);
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(HttpServletRequest request, @PathVariable String id) {
        relations.delete(requests.actor(request, true), id(id));
        return ResponseEntity.noContent().build();
    }

    private static Ref ref(JsonNode value) {
        return new Ref(type(value.path("type").asString()), id(value.path("id")));
    }

    private static ResourceType type(String value) {
        try {
            return ResourceType.valueOf(value);
        } catch (IllegalArgumentException invalidType) {
            throw invalid();
        }
    }
}
