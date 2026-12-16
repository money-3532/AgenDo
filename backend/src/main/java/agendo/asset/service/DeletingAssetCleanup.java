package agendo.asset.service;

import agendo.asset.storage.AssetStore;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.UUID;

@Component
class DeletingAssetCleanup {
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(DeletingAssetCleanup.class);
    private final AssetStore storage;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    DeletingAssetCleanup(AssetStore storage, JdbcTemplate jdbc, TransactionTemplate transaction) {
        this.storage = storage;
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    @Scheduled(cron = "${agendo.asset.purge-cron:0 0 4 * * *}", zone = "Asia/Shanghai")
    void runBatch() {
        var pending = jdbc.query("""
                SELECT id,user_id,object_key FROM asset WHERE status='DELETING'
                ORDER BY deleted_at,id LIMIT 100
                """, (row, index) -> new Pending(row.getBigDecimal(1), row.getBigDecimal(2),
                UUID.fromString(row.getString(3))));
        for (var item : pending) {
            try {
                storage.remove(item.key());
                transaction.executeWithoutResult(status -> {
                    jdbc.update("DELETE FROM asset_save_result WHERE user_id=? AND asset_id=?", item.user(), item.id());
                    jdbc.update("DELETE FROM asset WHERE id=? AND user_id=? AND status='DELETING' AND object_key=?",
                            item.id(), item.user(), item.key().toString());
                });
            } catch (IOException | org.springframework.dao.DataAccessException failure) {
                LOGGER.warn("Could not clean file {}", item.id(), failure);
            }
        }
    }

    private record Pending(BigDecimal id, BigDecimal user, UUID key) {}
}
