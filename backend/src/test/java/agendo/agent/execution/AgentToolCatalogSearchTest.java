package agendo.agent.execution;

import agendo.asset.entity.Asset;
import agendo.asset.service.AssetService;
import agendo.asset.storage.AssetStore;
import agendo.common.contract.PosId;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PhasePorts.SessionActor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentToolCatalogSearchTest {
    @Test
    void fallsBackToAssetDirectoryWithOriginalFileName() {
        var actor = new SessionActor(new PosId("1"), UUID.randomUUID());
        var asset = new Asset(
                new PosId("42"), new PosId("1"), "2024年报销制度.pdf", "application/pdf", 120,
                "报销制度", "旧版报销制度", List.of("报销"), true, OffsetDateTime.now());
        var assets = new AssetService(
                (JdbcTemplate) null, (TransactionTemplate) null, (AssetStore) null, null,
                new StaticListableBeanFactory().getBeanProvider(Clock.class)) {
            @Override
            public List<Asset> list(SessionActor owner, boolean library, int size, String cursor, String q,
                                    String keyword) {
                assertEquals(actor, owner);
                assertTrue(library);
                return List.of(asset);
            }
        };
        var catalog = new AgentToolCatalog(List.of(), null, null, assets, null);

        var hits = catalog.forActor(actor).searchOwned("报销");

        assertEquals(1, hits.size());
        assertEquals(ResourceType.ASSET, hits.get(0).ref().type());
        assertEquals("报销制度", hits.get(0).title());
        assertTrue(hits.get(0).summary().contains("旧版报销制度"));
        assertTrue(hits.get(0).summary().contains("2024年报销制度.pdf"));
    }
}
