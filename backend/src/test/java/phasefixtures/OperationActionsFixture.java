package phasefixtures;

import agendo.common.contract.PhasePorts.Action;
import agendo.common.contract.PhasePorts.ActionBinding;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@TestConfiguration(proxyBeanMethods = false)
public class OperationActionsFixture {
    @Bean
    static BeanFactoryPostProcessor replaceActionsUnderFaultInjection() {
        return factory -> {
            var definitions = (BeanDefinitionRegistry) factory;
            for (String name : new String[]{"approvedTodoCreate", "approvedTodoDelete",
                    "approvedCalendarCreate", "approvedCalendarDelete"}) {
                if (definitions.containsBeanDefinition(name)) definitions.removeBeanDefinition(name);
            }
        };
    }

    @Bean
    ActionBinding<JsonNode, JsonNode> operationTodoFixture(JdbcTemplate jdbc, JsonMapper json, ExecutionGate gate) {
        var firstB = new java.util.concurrent.atomic.AtomicBoolean(true);
        return new ActionBinding<>(Action.TODO_CREATE, JsonNode.class, JsonNode.class, (actor, fields) -> {
            var title = fields.path("title").asString();
            if (title.equals("B") && firstB.getAndSet(false)) {
                throw new IllegalStateException("Synthetic first attempt failure");
            }
            if (title.equals("hold")) {
                gate.started().countDown();
                try {
                    if (!gate.release().await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Synthetic action was not released");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            jdbc.update("""
                    INSERT INTO todo(user_id,title,created_at,updated_at)
                    VALUES(?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, actor.userId().toJdbc(), fields.path("title").asString());
            String id = jdbc.queryForObject("SELECT CAST(LAST_INSERT_ID() AS CHAR)", String.class);
            return json.valueToTree(Map.of("id", id, "revision", "1"));
        });
    }

    @Bean
    ExecutionGate operationExecutionGate() {
        return new ExecutionGate(new CountDownLatch(1), new CountDownLatch(1));
    }

    @Bean
    ActionBinding<JsonNode, JsonNode> operationTodoDeleteFixture(JdbcTemplate jdbc, JsonMapper json) {
        return new ActionBinding<>(Action.TODO_DELETE, JsonNode.class, JsonNode.class, (actor, args) -> {
            int changed = jdbc.update("""
                    UPDATE todo SET deleted_at=UTC_TIMESTAMP(3),revision=revision+1
                    WHERE id=? AND user_id=? AND revision=? AND deleted_at IS NULL
                    """, args.path("id").asString(), actor.userId().toJdbc(), args.path("revision").asString());
            if (changed != 1) throw new IllegalStateException("Synthetic revision conflict");
            return json.valueToTree(Map.of("id", args.path("id").asString(), "changed", true));
        });
    }

    public record ExecutionGate(CountDownLatch started, CountDownLatch release) {}

    @Bean
    ActionBinding<JsonNode, JsonNode> operationCalendarCreateFixture(JdbcTemplate jdbc, JsonMapper json) {
        return new ActionBinding<>(Action.CALENDAR_CREATE, JsonNode.class, JsonNode.class, (actor, args) -> {
            jdbc.update("""
                    INSERT INTO calendar_event(user_id,title,first_local_date,all_day,created_at)
                    VALUES(?,?,?,TRUE,UTC_TIMESTAMP(3))
                    """, actor.userId().toJdbc(), args.path("title").asString(), args.path("date").asString());
            return json.valueToTree(Map.of("id", jdbc.queryForObject("SELECT CAST(LAST_INSERT_ID() AS CHAR)",
                    String.class), "revision", "1"));
        });
    }

    @Bean
    ActionBinding<JsonNode, JsonNode> operationCalendarDeleteFixture(JdbcTemplate jdbc, JsonMapper json) {
        return new ActionBinding<>(Action.CALENDAR_DELETE, JsonNode.class, JsonNode.class, (actor, args) -> {
            int changed = jdbc.update("""
                    UPDATE calendar_event SET deleted_at=UTC_TIMESTAMP(3), revision=revision+1
                    WHERE id=? AND user_id=? AND revision=? AND deleted_at IS NULL
                    """, args.path("id").asString(), actor.userId().toJdbc(), args.path("revision").asString());
            if (changed != 1) throw new IllegalStateException("Synthetic revision conflict");
            return json.valueToTree(Map.of("id", args.path("id").asString(), "changed", true));
        });
    }
}
