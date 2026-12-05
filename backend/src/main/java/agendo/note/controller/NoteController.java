package agendo.note.controller;

import agendo.common.http.BusinessRequest;
import agendo.note.service.NoteService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/notes")
public class NoteController {
    private final NoteService notes;
    private final BusinessRequest requests;
    private final agendo.application.usecase.note.WriteNoteWithAttachments writes;

    public NoteController(NoteService notes, BusinessRequest requests,
                          agendo.application.usecase.note.WriteNoteWithAttachments writes) {
        this.notes = notes;
        this.requests = requests;
        this.writes = writes;
    }

    @PostMapping
    ResponseEntity<?> create(HttpServletRequest request, @RequestBody JsonNode command) {
        return ResponseEntity.status(201).body(writes.create(requests.actor(request, true), command));
    }

    @GetMapping("/{id}")
    Object read(HttpServletRequest request, @PathVariable String id) {
        return notes.read(requests.actor(request, false), BusinessRequest.id(id));
    }

    @PatchMapping("/{id}")
    Object update(HttpServletRequest request, @PathVariable String id, @RequestBody JsonNode command) {
        return writes.update(requests.actor(request, true), BusinessRequest.id(id), command);
    }

    @GetMapping
    Object list(HttpServletRequest request, @RequestParam(required = false) String q,
                @RequestParam(defaultValue = "25") String limit, @RequestParam(required = false) String cursor) {
        return notes.list(requests.actor(request, false), q, BusinessRequest.limit(limit), cursor);
    }

    @DeleteMapping("/{id}")
    Object delete(HttpServletRequest request, @PathVariable String id, @RequestParam String revision) {
        return notes.delete(requests.actor(request, true), BusinessRequest.id(id), BusinessRequest.id(revision));
    }

    @DeleteMapping("/{id}/attachments/{assetId}")
    Object detach(HttpServletRequest request, @PathVariable String id, @PathVariable String assetId,
                  @RequestParam String revision) {
        return writes.detach(requests.actor(request, true), BusinessRequest.id(id),
                BusinessRequest.id(assetId), BusinessRequest.id(revision));
    }
}
