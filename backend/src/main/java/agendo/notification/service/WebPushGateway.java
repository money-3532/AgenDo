package agendo.notification.service;

import nl.martijndwars.webpush.Encoding;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.PushService;
import nl.martijndwars.webpush.Utils;
import org.apache.http.HttpHost;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.jose4j.lang.JoseException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Security;

@Component
@ConditionalOnProperty("agendo.push.vapid.subject")
class WebPushGateway implements PushGateway {
    private final PushService push;
    private final CloseableHttpClient client;
    private final boolean localProxy;

    WebPushGateway(@Value("${agendo.push.vapid.public-key}") String publicKey,
                   @Value("${agendo.push.vapid.private-key}") String privateKey,
                   @Value("${agendo.push.vapid.subject}") String subject,
                   @Value("${agendo.push.local-proxy-port:0}") int proxyPort) {
        if (proxyPort < 0 || proxyPort > 65_535) {
            throw new IllegalArgumentException("Invalid local Web Push proxy port");
        }
        localProxy = proxyPort != 0;
        try {
            Security.addProvider(new BouncyCastleProvider());
            push = new PushService(publicKey, privateKey, subject);
            if (!Utils.verifyKeyPair(push.getPrivateKey(), push.getPublicKey())
                    || !(subject.startsWith("mailto:") || subject.startsWith("https://"))) {
                throw new IllegalArgumentException("Invalid Web Push credentials or subject");
            }
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid Web Push credentials or subject");
        }
        var timeouts = RequestConfig.custom().setConnectTimeout(3_000).setConnectionRequestTimeout(3_000)
                .setSocketTimeout(5_000).build();
        var builder = HttpClients.custom().setDefaultRequestConfig(timeouts).disableRedirectHandling()
                .setDnsResolver(host -> localProxy && "127.0.0.1".equals(host)
                        ? InetAddress.getAllByName(host) : resolvePublicAddresses(host))
                .disableAutomaticRetries().disableCookieManagement();
        if (localProxy) {
            builder.setProxy(new HttpHost("127.0.0.1", proxyPort, "http"));
        }
        client = builder.build();
    }

    private static InetAddress[] resolvePublicAddresses(String host) throws UnknownHostException {
        var addresses = InetAddress.getAllByName(host);
        for (var address : addresses) {
            if (!isPublicAddress(address)) throw new UnknownHostException("Push provider must resolve to public addresses");
        }
        return addresses;
    }

    private static boolean isPublicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] octets = address.getAddress();
        int first = Byte.toUnsignedInt(octets[0]);
        int second = Byte.toUnsignedInt(octets[1]);
        if (octets.length == 16) return (first & 0xe0) == 0x20;
        return first != 0 && first < 224 && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 198 && (second == 18 || second == 19));
    }

    @Override
    public Result send(URI endpoint, byte[] publicKey, byte[] authSecret, String payload, int ttlSeconds) {
        if (localProxy) {
            try {
                // A CONNECT proxy resolves the destination itself. Check it here as well.
                resolvePublicAddresses(endpoint.getHost());
            } catch (UnknownHostException noResolution) {
                return Result.UNKNOWN;
            }
        }
        org.apache.http.client.methods.HttpPost request;
        try {
            var message = new Notification(endpoint.toASCIIString(), Utils.loadPublicKey(publicKey), authSecret,
                    payload.getBytes(StandardCharsets.UTF_8), ttlSeconds);
            request = push.preparePost(message, Encoding.AES128GCM);
        } catch (GeneralSecurityException | JoseException | IOException | IllegalArgumentException invalid) {
            return Result.TERMINAL_FAILURE;
        }
        try (var response = client.execute(request)) {
            int status = response.getStatusLine().getStatusCode();
            if (status >= 200 && status < 300) return Result.ACCEPTED;
            if (status == 429 || status == 503) return Result.RETRYABLE_FAILURE;
            if (status == 408 || status >= 500) return Result.UNKNOWN;
            return Result.TERMINAL_FAILURE;
        } catch (IOException noReceipt) {
            return Result.UNKNOWN;
        }
    }

    @PreDestroy
    void close() throws IOException {
        client.close();
    }
}
