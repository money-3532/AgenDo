package agendo.notification.trigger;

import agendo.application.usecase.notification.ProcessDueReminders;
import agendo.notification.service.ReminderScheduleService;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "agendo.rocketmq.nameserver")
public class RocketReminderBroker implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(RocketReminderBroker.class);
    private static final Duration HORIZON = Duration.ofHours(12);
    private static final int SEND_TIMEOUT_MILLIS = 8_000;
    private static final String TAG = "REMINDER_DUE";

    private final ReminderScheduleService schedules;
    private final ProcessDueReminders processor;
    private final Clock clock;
    private final String nameserver;
    private final String topic;
    private volatile DefaultMQProducer producer;
    private DefaultMQPushConsumer consumer;

    public RocketReminderBroker(ReminderScheduleService schedules, ProcessDueReminders processor, Clock clock,
                                @Value("${agendo.rocketmq.nameserver}") String nameserver,
                                @Value("${agendo.rocketmq.topic:AgendoReminderDelay}") String topic) {
        this.schedules = schedules;
        this.processor = processor;
        this.clock = clock;
        this.nameserver = nameserver;
        this.topic = topic;
    }

    @Override
    public synchronized void start() {
        if (isRunning()) return;
        var nextProducer = new DefaultMQProducer(topic + "Producer");
        var nextConsumer = new DefaultMQPushConsumer(topic + "Consumer");
        String instance = UUID.randomUUID().toString();
        nextProducer.setInstanceName(instance + "-producer");
        nextProducer.setNamesrvAddr(nameserver);
        nextProducer.setVipChannelEnabled(false);
        nextProducer.setRetryTimesWhenSendFailed(0);
        nextConsumer.setConsumeFromWhere(org.apache.rocketmq.common.consumer.ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        nextConsumer.setInstanceName(instance + "-consumer");
        nextConsumer.setNamesrvAddr(nameserver);
        nextConsumer.setVipChannelEnabled(false);
        try {
            nextConsumer.subscribe(topic, TAG);
            nextConsumer.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
                try {
                    for (var message : messages) {
                        RocketReminderTrigger.decode(message.getBody()).ifPresent(trigger -> {
                            var result = processor.process(trigger);
                            LOG.info("Reminder received topic={} key={} result={}", topic, message.getKeys(), result);
                        });
                    }
                    return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
                } catch (RuntimeException failure) {
                    LOG.warn("Unable to settle a RocketMQ reminder", failure);
                    return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
            });
            nextProducer.start();
            nextConsumer.start();
            consumer = nextConsumer;
            producer = nextProducer;
        } catch (Exception startupFailure) {
            nextConsumer.shutdown();
            nextProducer.shutdown();
            LOG.warn("RocketMQ reminders unavailable. Due schedules remain available to the database sweep",
                    startupFailure);
        }
    }

    @Override
    public synchronized void stop() {
        var active = producer;
        if (active == null) return;
        producer = null;
        consumer.shutdown();
        consumer = null;
        active.shutdown();
    }

    @Override
    public boolean isRunning() {
        return producer != null;
    }

    public void publish() {
        if (!isRunning()) start();
        var active = producer;
        if (active == null) return;
        var now = clock.instant();
        for (var trigger : schedules.pendingForBroker(now, now.plus(HORIZON))) {
            if (!clock.instant().isBefore(trigger.scheduledAt())) continue;
            try {
                var message = new Message(topic, TAG,
                        trigger.scheduleId().decimal() + "-" + trigger.version().decimal(), trigger.encode());
                message.setDeliverTimeMs(trigger.scheduledAt().toEpochMilli());
                if (active.send(message, SEND_TIMEOUT_MILLIS).getSendStatus() != SendStatus.SEND_OK) return;
                schedules.markEnqueued(trigger);
                LOG.info("Reminder published topic={} key={}", topic, message.getKeys());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception publishFailure) {
                LOG.warn("Unable to publish reminder schedule {}", trigger.scheduleId(), publishFailure);
                return;
            }
        }
    }
}
