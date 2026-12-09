package agendo.agent.execution;

import agendo.common.contract.PhasePorts.Analysis;
import agendo.common.contract.PhasePorts.ExtractedSource;
import agendo.common.contract.PhasePorts.SearchHit;
import java.util.List;
import java.util.Optional;

public interface StructuredModelClient {
    Analysis analyze(Input input, ReadTools tools);

    record Input(String prompt, Optional<ExtractedSource> untrustedSource) {}

    @FunctionalInterface
    interface ReadTools {
        List<SearchHit> searchOwned(String query);
    }
}
