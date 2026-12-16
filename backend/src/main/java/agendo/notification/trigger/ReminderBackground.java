package agendo.notification.trigger;

import agendo.application.usecase.notification.DeliverDuePush;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "agendo.reminders.background", matchIfMissing = true)
class ReminderBackground {
    private final ReminderSweep sweep;
    private final DeliverDuePush push;
    private final ObjectProvider<RocketReminderBroker> broker;

    ReminderBackground(ReminderSweep sweep, DeliverDuePush push, ObjectProvider<RocketReminderBroker> broker) {
        this.sweep = sweep;
        this.push = push;
        this.broker = broker;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 1_000)
    void publishReminders() {
        broker.ifAvailable(RocketReminderBroker::publish);
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 15_000)
    void settleDueReminders() {
        sweep.sweep();
    }

    @Scheduled(fixedDelay = 1_000)
    void deliverDeviceNotifications() {
        push.deliverDue();
    }
}
