package phasefixtures;

import agendo.asset.storage.AssetStore;
import agendo.asset.storage.LocalAssetStore;
import agendo.support.PhaseClock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
public class AssetStorageFixture {
    @Bean
    @Primary
    PhaseClock assetClock() {
        return new PhaseClock();
    }

    @Bean
    @Primary
    ControllableStore assetTestStore(LocalAssetStore delegate) {
        return new ControllableStore(delegate);
    }

    public static class ControllableStore implements AssetStore {
        private final AssetStore delegate;
        public volatile boolean rejectNextWrite;
        public volatile boolean rejectNextVerification;
        private volatile UUID inaccessibleKey;
        public final java.util.concurrent.CountDownLatch firstRemoval = new java.util.concurrent.CountDownLatch(1);
        public volatile boolean loseRemovalResponse;

        ControllableStore(AssetStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public void store(UUID key, byte[] bytes) throws IOException {
            if (rejectNextWrite) {
                rejectNextWrite = false;
                throw new IOException("test write failure");
            }
            delegate.store(key, bytes);
            if (rejectNextVerification) {
                rejectNextVerification = false;
                inaccessibleKey = key;
            }
        }

        @Override
        public InputStream open(UUID key) throws IOException {
            if (key.equals(inaccessibleKey)) {
                inaccessibleKey = null;
                throw new IOException("test read-back failure");
            }
            return delegate.open(key);
        }

        @Override
        public void remove(UUID key) throws IOException {
            delegate.remove(key);
            if (loseRemovalResponse) {
                firstRemoval.countDown();
                throw new IOException("test removal response lost");
            }
        }
    }
}
