package phasefixtures;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@TestConfiguration(proxyBeanMethods = false)
public class ExplicitFixtures {
    public record ContractFixture() {}

    @Bean
    ContractFixture fixture() {
        return new ContractFixture();
    }
}
