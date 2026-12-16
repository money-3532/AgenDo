package agendo.calendar.config;

import agendo.calendar.service.CalendarRecycleHandler;
import agendo.calendar.service.CalendarReminderCoordinator;
import agendo.calendar.service.CalendarApprovedActions;
import agendo.calendar.service.CalendarService;
import agendo.calendar.service.CalendarSearch;
import agendo.calendar.api.CalendarModuleApi.Deleted;
import agendo.common.contract.PhasePorts.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class CalendarConfiguration {
    @Bean
    TypedProvider<ReminderTitle> calendareventTitle(CalendarReminderCoordinator reminders) {
        return new TypedProvider<>(ResourceType.CALENDAR_EVENT, reminders::reminderTitle);
    }

    @Bean
    TypedProvider<ReminderTitle> calendarseriesTitle(CalendarReminderCoordinator reminders) {
        return new TypedProvider<>(ResourceType.CALENDAR_SERIES, reminders::reminderTitle);
    }

    @Bean
    TypedProvider<OwnedSearch> calendarEventSearch(CalendarSearch search) {
        return new TypedProvider<>(ResourceType.CALENDAR_EVENT, search);
    }

    @Bean
    TypedProvider<OwnedSearch> calendarSeriesSearch(CalendarSearch search) {
        return new TypedProvider<>(ResourceType.CALENDAR_SERIES, search);
    }

    @Bean
    TypedProvider<OwnedRecycle> calendarEventRecycle(CalendarRecycleHandler handler) {
        return new TypedProvider<>(ResourceType.CALENDAR_EVENT, handler);
    }

    @Bean
    TypedProvider<OwnedRecycle> calendarSeriesRecycle(CalendarRecycleHandler handler) {
        return new TypedProvider<>(ResourceType.CALENDAR_SERIES, handler);
    }

    @Bean
    TypedProvider<ReminderEligibility> calendarEventReminder(CalendarReminderCoordinator reminders) {
        return new TypedProvider<>(ResourceType.CALENDAR_EVENT, reminders);
    }

    @Bean
    TypedProvider<ReminderEligibility> calendarSeriesReminder(CalendarReminderCoordinator reminders) {
        return new TypedProvider<>(ResourceType.CALENDAR_SERIES, reminders);
    }

    @Bean
    TypedProvider<ReferenceOwner> calendarEventReference(CalendarService calendar) {
        return new TypedProvider<>(ResourceType.CALENDAR_EVENT, calendar);
    }

    @Bean
    TypedProvider<ReferenceOwner> calendarSeriesReference(CalendarService calendar) {
        return new TypedProvider<>(ResourceType.CALENDAR_SERIES, calendar);
    }

    @Bean
    TypedProvider<ReferenceSnapshotReader> calendarEventSnapshot(CalendarService calendar) {
        return new TypedProvider<>(ResourceType.CALENDAR_EVENT, calendar::referenceSnapshot);
    }

    @Bean
    TypedProvider<ReferenceSnapshotReader> calendarSeriesSnapshot(CalendarService calendar) {
        return new TypedProvider<>(ResourceType.CALENDAR_SERIES, calendar::referenceSnapshot);
    }

    @Bean
    ActionBinding<CalendarApprovedActions.Create, Event> approvedCalendarCreate(CalendarApprovedActions actions) {
        return new ActionBinding<>(Action.CALENDAR_CREATE, CalendarApprovedActions.Create.class, Event.class, actions::create);
    }

    @Bean
    ActionBinding<CalendarApprovedActions.Update, Event> approvedCalendarUpdate(CalendarApprovedActions actions) {
        return new ActionBinding<>(Action.CALENDAR_UPDATE, CalendarApprovedActions.Update.class, Event.class, actions::update);
    }

    @Bean
    ActionBinding<CalendarApprovedActions.Delete, Deleted> approvedCalendarDelete(CalendarApprovedActions actions) {
        return new ActionBinding<>(Action.CALENDAR_DELETE, CalendarApprovedActions.Delete.class, Deleted.class, actions::delete);
    }
}
