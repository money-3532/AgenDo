package agendo.user.config;

import agendo.user.service.VerificationDelivery;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
class VerificationRelay implements VerificationDelivery {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(VerificationRelay.class);
    private final URI email;
    private final URI sms;
    private final String bearer;
    private final JsonMapper json;
    private final QqVerificationMail qqMail;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final ThreadPoolExecutor delivery = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64));

    VerificationRelay(JsonMapper json, QqVerificationMail qqMail,
                      @Value("${agendo.account.email-relay:}") String email,
                      @Value("${agendo.account.sms-relay:}") String sms,
                      @Value("${agendo.account.relay-token:}") String bearer) {
        this.email = target(email);
        this.sms = target(sms);
        this.bearer = bearer;
        this.json = json;
        this.qqMail = qqMail;
    }

    @Override
    public boolean available(Channel channel) {
        return (channel == Channel.EMAIL && qqMail.available())
                || (!bearer.isBlank() && endpoint(channel) != null);
    }

    @Override
    public void enqueue(Channel channel, String contact, String purpose, String code) {
        try {
            delivery.execute(() -> deliver(channel, contact, purpose, code));
        } catch (RejectedExecutionException full) {
            LOG.warn("Account verification delivery queue unavailable");
        }
    }

    private void deliver(Channel channel, String contact, String purpose, String code) {
        try {
            if (channel == Channel.EMAIL && qqMail.available()) {
                qqMail.send(contact, purpose, code);
                return;
            }
            var payload = json.writeValueAsString(Map.of("recipient", contact, "purpose", purpose, "code", code));
            var request = HttpRequest.newBuilder(endpoint(channel)).timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + bearer).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status < 200 || status >= 300) LOG.warn("Account verification delivery rejected for {}", channel);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            LOG.warn("Account verification delivery failed for {}", channel);
        }
    }

    private URI endpoint(Channel channel) { return channel == Channel.EMAIL ? email : sms; }

    private static URI target(String value) {
        if (value.isBlank()) return null;
        var uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("Account verification relay must be an HTTPS endpoint");
        }
        return uri;
    }

    @PreDestroy
    void close() { delivery.shutdownNow(); }
}
