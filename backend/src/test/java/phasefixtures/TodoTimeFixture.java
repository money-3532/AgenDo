package phasefixtures;

import agendo.support.PhaseClock;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@TestConfiguration(proxyBeanMethods = false)
public class TodoTimeFixture {
    @Bean
    @Primary
    PhaseClock todoTime() {
        return new PhaseClock();
    }
}
