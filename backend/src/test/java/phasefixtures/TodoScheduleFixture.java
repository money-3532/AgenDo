package phasefixtures;

import agendo.common.contract.PhasePorts.ReminderScheduleWriter;
import agendo.common.contract.PhasePorts.ReminderTarget;
import agendo.common.contract.PhasePorts.ScheduleIntent;
import agendo.common.contract.PhasePorts.SessionActor;
import agendo.todo.api.TodoModuleApi.Failure;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@TestConfiguration(proxyBeanMethods = false)
@Import(TodoTimeFixture.class)
public class TodoScheduleFixture {
    @Bean
    @Primary
    RecordingWriter todoStageWriter() {
        return new RecordingWriter();
    }

    public static final class RecordingWriter implements ReminderScheduleWriter {
        private final AtomicBoolean failNext = new AtomicBoolean();
        private final Map<ReminderTarget, List<ScheduleIntent>> plans = new ConcurrentHashMap<>();

        public void failNextWrite() {
            failNext.set(true);
        }

        public List<ScheduleIntent> lastPlan(ReminderTarget target) {
            return plans.getOrDefault(target, List.of());
        }

        @Override
        public void replace(SessionActor actor, ReminderTarget target, List<ScheduleIntent> future) {
            if (failNext.getAndSet(false)) {
                throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "测试安排写入失败");
            }
            plans.put(target, List.copyOf(future));
        }
    }
}
