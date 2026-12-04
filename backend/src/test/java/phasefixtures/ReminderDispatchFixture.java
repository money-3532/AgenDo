package phasefixtures;

import agendo.common.contract.PhasePorts.CalendarReminderCursor;
import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PhasePorts.ReminderEligibility;
import agendo.common.contract.PhasePorts.ReminderTarget;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PhasePorts.ScheduleIntent;
import agendo.common.contract.PhasePorts.ScheduledTarget;
import agendo.common.contract.PhasePorts.TypedProvider;
import agendo.common.contract.PosId;
import agendo.support.PhaseClock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.util.Optional;

@Configuration(proxyBeanMethods = false)
public class ReminderDispatchFixture {
    @Bean
    static org.springframework.beans.factory.config.BeanFactoryPostProcessor isolateFixtureEligibility() {
        return agendo.support.PhaseTestContext.replaceProviders("todoReminderEligibility", "calendarSeriesReminder");
    }

    @Bean
    @Primary
    public PhaseClock reminderTestClock() {
        return new PhaseClock();
    }

    @Bean
    public TypedProvider<ReminderEligibility> todoReminderEligibilityFixture() {
        return new TypedProvider<>(ResourceType.TODO, (userId, target, intent) -> true);
    }

    @Bean
    public TypedProvider<ReminderEligibility> seriesReminderEligibilityFixture() {
        return new TypedProvider<>(ResourceType.CALENDAR_SERIES, (userId, target, intent) -> true);
    }

    @Bean
    @Primary
    public CalendarReminderCursor calendarReminderCursorFixture() {
        return (userId, seriesId, cursor) -> {
            if (!PosId.parse("5").equals(cursor.settledOccurrence())) return Optional.empty();
            var next = new ReminderTarget(new Ref(ResourceType.CALENDAR_SERIES, seriesId), Optional.of(PosId.parse("3")));
            return Optional.of(new ScheduledTarget(next,
                    new ScheduleIntent("CALENDAR_EVENT", null, cursor.settledAt().plusSeconds(1))));
        };
    }
}
