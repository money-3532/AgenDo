package agendo.common;

import agendo.common.contract.PosId;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import phasefixtures.ExplicitFixtures;
import phasefixtures.ExplicitFixtures.ContractFixture;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreBaselineTest {
    @Test
    void unsignedIdIsLossless() throws Exception {
        String maximum = "18446744073709551615";
        PosId id = PosId.parse(maximum);
        assertEquals(maximum, id.decimal());
        assertEquals(new BigDecimal(maximum), id.toJdbc());
        assertEquals(maximum, PosId.fromJdbc(new BigDecimal(maximum)).decimal());
        var json = JsonMapper.builder().build();
        assertEquals("\"" + maximum + "\"", json.writeValueAsString(id));
        assertEquals(id, json.readValue("\"" + maximum + "\"", PosId.class));
        assertThrows(RuntimeException.class, () -> json.readValue(maximum, PosId.class));
        try (var application = PhaseTestContext.emptyMySql().start()) {
            var storedValue = PhaseTestContext.jdbc(application).queryForObject(
                    "SELECT CAST(? AS UNSIGNED)", BigDecimal.class, id.toJdbc());
            assertEquals(maximum, PosId.fromJdbc(storedValue).decimal());
        }
        for (String invalid : new String[]{"18446744073709551616", "0", "01", "-1", "+1", "1.0", " 1", "１"}) {
            assertThrows(IllegalArgumentException.class, () -> PosId.parse(invalid), invalid);
        }
    }

    @Test
    void baselineStartsAndMigrates() throws Exception {
        PhaseTestContext database = PhaseTestContext.emptyMySql();
        for (int startup = 0; startup < 2; startup++) {
            try (var application = database.start("--spring.flyway.target=001")) {
                var jdbc = PhaseTestContext.jdbc(application);
                assertTrue(jdbc.queryForObject("SELECT VERSION()", String.class).startsWith("8.4."));
                assertEquals("READ-COMMITTED", jdbc.queryForObject("SELECT @@transaction_isolation", String.class));
                List<String> tables = jdbc.queryForList("""
                        SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history'
                        ORDER BY TABLE_NAME
                        """, String.class);
                assertEquals(List.of("asset", "asset_stage", "calendar_event", "calendar_occurrence_override",
                        "execution_receipt", "logical_notification", "note", "notification_delivery",
                        "operation", "operation_plan", "operation_step", "push_subscription", "relation",
                        "relation_missing", "reminder_schedule", "todo", "user_account", "user_session"), tables);
                assertEquals(18, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE()
                        AND TABLE_NAME <> 'flyway_schema_history' AND ENGINE = 'InnoDB' AND TABLE_COLLATION LIKE 'utf8mb4%'
                        """, Integer.class));
                assertEquals(1, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM flyway_schema_history WHERE success = TRUE AND version = '001'
                        """, Integer.class));
                for (String table : tables) {
                    assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class), table);
                }
            }
        }
    }

    @Test
    void contractWiringRejectsMissingProductionPorts() throws Exception {
        PhaseTestContext database = PhaseTestContext.emptyMySql();
        var failure = assertThrows(IllegalStateException.class, () -> {
            try (var ignored = database.startWith(MissingAnalysisProvider.class, "--spring.profiles.active=integration")) {
                // Starting the complete application must reject incomplete providers.
            }
        });
        assertTrue(failure.getMessage().startsWith("Missing production provider: "), failure.getMessage());
        try (var application = database.start()) {
            assertEquals(0, application.getBeanFactory().getBeanNamesForType(ContractFixture.class).length);
        }
        try (var application = database.startWith(ExplicitFixtures.class)) {
            assertEquals(1, application.getBeansOfType(ContractFixture.class).size());
        }
    }

    @Test
    void contractWiringStartsWithAllProductionPorts() throws Exception {
        try (var application = PhaseTestContext.emptyMySql().start("--spring.profiles.active=integration")) {
            assertTrue(application.isActive());
        }
    }

    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    static class MissingAnalysisProvider {
        @org.springframework.context.annotation.Bean
        static org.springframework.beans.factory.config.BeanFactoryPostProcessor omitAnalysisProvider() {
            return PhaseTestContext.replaceProviders("agentAnalysisService");
        }
    }
}
