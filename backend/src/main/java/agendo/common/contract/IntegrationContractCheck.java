package agendo.common.contract;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static agendo.common.contract.PhasePorts.*;

@Component
@Profile("integration")
final class IntegrationContractCheck implements ApplicationRunner {
    private final ApplicationContext context;

    IntegrationContractCheck(ApplicationContext context) {
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        for (Class<?> expected : List.of(TodoOwner.class, CalendarOwner.class, SessionAccess.class,
                TodoCompositeCreate.class, CalendarCompositeCreate.class, ReferenceOwner.class,
                ReminderScheduleWriter.class, ReminderEligibility.class, CalendarReminderCursor.class,
                OwnedSearch.class, OwnedRecycle.class, StagedAssetReader.class, SavedAssetReader.class,
                AgentAnalysisApi.class,
                ConfirmedStepExecutor.class)) {
            if (context.getBeanNamesForType(expected).length == 0) {
                throw new IllegalStateException("Missing production provider: " + expected.getSimpleName());
            }
        }
        if (context.getBeanNamesForType(SessionExitHandler.class).length < 2) {
            throw new IllegalStateException("Missing production session exit providers");
        }
        Set<Action> actions = EnumSet.noneOf(Action.class);
        for (var binding : context.getBeansOfType(ActionBinding.class).values()) {
            if (!actions.add(binding.action())) {
                throw new IllegalStateException("Duplicate approved action: " + binding.action());
            }
        }
        if (!actions.equals(EnumSet.allOf(Action.class))) {
            throw new IllegalStateException("Missing production approved actions");
        }

        var mapping = context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
        Set<String> actual = mapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream().filter(path -> path.startsWith("/api/v1/"))
                        .flatMap(path -> info.getMethodsCondition().getMethods().stream()
                                .map(method -> method.name() + " " + path)))
                .collect(Collectors.toSet());
        Set<String> expected = Arrays.stream(new ClassPathResource("contracts/api-v1-routes.txt")
                        .getContentAsString(StandardCharsets.UTF_8).split("\\R"))
                .filter(line -> !line.isBlank())
                .collect(Collectors.toSet());
        if (!actual.equals(expected)) {
            var missing = new java.util.TreeSet<>(expected);
            missing.removeAll(actual);
            var extra = new java.util.TreeSet<>(actual);
            extra.removeAll(expected);
            throw new IllegalStateException("API v1 missing=" + missing + ", extra=" + extra);
        }
    }
}
