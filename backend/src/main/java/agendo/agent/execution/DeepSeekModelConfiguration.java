package agendo.agent.execution;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@Conditional(DeepSeekModelConfiguration.ApiKeyConfigured.class)
class DeepSeekModelConfiguration {
    @Bean
    StructuredModelClient deepSeekModelClient(JsonMapper json, Environment environment) {
        return new DeepSeekStructuredModelClient(json, URI.create("https://api.deepseek.com/chat/completions"),
                environment.getRequiredProperty("DEEPSEEK_API_KEY").strip(),
                environment.getProperty("DEEPSEEK_MODEL", "deepseek-flash"), Duration.ofSeconds(30));
    }

    static final class ApiKeyConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return StringUtils.hasText(context.getEnvironment().getProperty("DEEPSEEK_API_KEY"));
        }
    }
}
