package agendo.application.usecase.notification;

import agendo.common.contract.PhasePorts.ReminderEligibility;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PhasePorts.TypedProvider;
import agendo.notification.service.PushDeliveryService;
import agendo.notification.service.PushGateway;
import agendo.notification.service.PushSubscriptionService;
import agendo.user.api.UserModuleApi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@Component
public class DeliverDuePush {
    private static final Logger LOG = LoggerFactory.getLogger(DeliverDuePush.class);
    private static final int MAX_TTL_SECONDS = 120;
    private final PushDeliveryService deliveries;
    private final PushSubscriptionService subscriptions;
    private final ObjectProvider<PushGateway> gateway;
    private final UserModuleApi accounts;
    private final Map<ResourceType, ReminderEligibility> eligibility;
    private final TransactionTemplate transaction;
    private final Clock clock;

    DeliverDuePush(PushDeliveryService deliveries, PushSubscriptionService subscriptions,
                   ObjectProvider<PushGateway> gateway, UserModuleApi accounts,
                   List<TypedProvider<ReminderEligibility>> eligibility,
                   PlatformTransactionManager transactionManager, Clock clock) {
        this.deliveries = deliveries;
        this.subscriptions = subscriptions;
        this.gateway = gateway;
        this.accounts = accounts;
        this.eligibility = TypedProvider.index(eligibility);
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public void deliverDue() {
        var now = clock.instant();
        deliveries.settleExpired(now);
        var sender = gateway.getIfAvailable();
        if (sender == null) return;
        for (var pending : deliveries.due(now)) {
            deliver(pending, sender);
        }
    }

    private void deliver(PushDeliveryService.Pending pending, PushGateway sender) {
        var provider = eligibility.get(pending.target().target().type());
        if (provider == null) return;
        var delivery = transaction.execute(status -> {
            var now = clock.instant();
            if (!accounts.lockEnabledAccount(pending.user())
                    || !provider.check(pending.user(), pending.target(), pending.intent())) {
                deliveries.discard(pending.id(), now);
                return null;
            }
            return deliveries.claim(pending.id(), clock.instant());
        });
        if (delivery == null) return;

        int ttl = (int) Math.min(MAX_TTL_SECONDS, Duration.between(clock.instant(), delivery.expiresAt()).toSeconds());
        var result = PushGateway.Result.TERMINAL_FAILURE;
        if (ttl > 0 && subscriptions.allowed(delivery.endpoint())) {
            try {
                result = sender.send(URI.create(delivery.endpoint()), delivery.key(), delivery.auth(),
                        "{\"notificationId\":\"" + delivery.notificationId().decimal() + "\"}", ttl);
            } catch (RuntimeException uncertain) {
                LOG.warn("No push provider outcome for delivery {}", pending.id());
                result = PushGateway.Result.UNKNOWN;
            }
        }
        deliveries.complete(pending.id(), delivery, result, clock.instant());
    }
}
