package agendo.notification.service;

import java.net.URI;

@FunctionalInterface
public interface PushGateway {
    enum Result { ACCEPTED, RETRYABLE_FAILURE, TERMINAL_FAILURE, UNKNOWN }

    Result send(URI endpoint, byte[] publicKey, byte[] authSecret, String payload, int ttlSeconds);
}
