package phasefixtures;

import agendo.AgendoApplication;
import agendo.common.contract.PhasePorts.ListFilter;
import agendo.common.contract.PhasePorts.OwnedRecycle;
import agendo.common.contract.PhasePorts.RecycleKey;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PosId;
import agendo.user.service.UserSessionService;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@TestConfiguration(proxyBeanMethods = false)
@Profile("local & !integration")
@Import(TodoBrowserApp.RecycleFixture.class)
public class TodoBrowserApp {
    public static void main(String[] args) {
        new SpringApplicationBuilder(AgendoApplication.class, TodoBrowserApp.class).run(args);
    }

    @Bean
    TodoScheduleFixture.RecordingWriter todoBrowserSchedules() {
        return new TodoScheduleFixture.RecordingWriter();
    }

    @RestController
    @RequestMapping("/api/v1/recycle-bin")
    static class RecycleFixture {
        private final OwnedRecycle recycle;
        private final UserSessionService sessions;

        RecycleFixture(OwnedRecycle recycle, UserSessionService sessions) {
            this.recycle = recycle;
            this.sessions = sessions;
        }

        @GetMapping
        Object list(@CookieValue("JSESSIONID") String cookie, @RequestParam ResourceType type,
                    @RequestParam(defaultValue = "25") int limit, @RequestParam(required = false) String cursor) {
            return recycle.list(actor(cookie, null), new ListFilter(List.of(type), limit, cursor));
        }

        @PostMapping("/{type}/{itemId}/restore")
        Object restore(@CookieValue("JSESSIONID") String cookie, @RequestHeader("X-CSRF-Token") String csrf,
                       @PathVariable ResourceType type, @PathVariable String itemId, @RequestBody Map<String, String> body) {
            return recycle.restore(actor(cookie, csrf), new RecycleKey(type, itemId), PosId.parse(body.get("revision")));
        }

        private SessionActor actor(String cookie, String csrf) {
            var session = sessions.fromCookie(cookie).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
            if (csrf != null && !session.csrfToken().equals(csrf)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            return session.session().actor();
        }
    }
}
