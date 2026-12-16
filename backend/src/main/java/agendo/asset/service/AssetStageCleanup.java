package agendo.asset.service;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class AssetStageCleanup {
    private final AssetService assets;

    AssetStageCleanup(AssetService assets) {
        this.assets = assets;
    }

    @Scheduled(fixedDelayString = "${agendo.asset.stage-cleanup-delay:PT15M}",
            initialDelayString = "${agendo.asset.stage-cleanup-delay:PT15M}")
    void cleanTemporaryFiles() {
        assets.cleanTemporaryFiles();
    }
}
