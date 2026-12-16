package phasefixtures;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.SessionExitHandler;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@TestConfiguration(proxyBeanMethods = false)
public class SessionExitFixture {
    @Bean
    ExitRecorder exitRecorder() {
        return new ExitRecorder();
    }

    public static final class ExitRecorder implements SessionExitHandler {
        private final List<SessionActor> actors = new CopyOnWriteArrayList<>();

        @Override
        public void onExit(SessionActor actor) {
            actors.add(actor);
        }

        public List<SessionActor> actors() {
            return List.copyOf(actors);
        }
    }
}
