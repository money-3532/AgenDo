package agendo.agent.execution;

import agendo.common.contract.PhasePorts.Analysis;
import agendo.common.contract.PhasePorts.ConfirmedResult;
import agendo.common.contract.PhasePorts.ExtractedSource;
import agendo.common.contract.PhasePorts.SearchHit;
import java.util.List;
import java.util.Optional;

public interface StructuredModelClient {
    Analysis analyze(Input input, ReadTools tools);

    final class Unavailable extends IllegalStateException {
        public Unavailable(String message) {
            super(message);
        }
    }

    record Input(String prompt, Optional<ExtractedSource> untrustedSource,
                 List<ConfirmedResult> recentResults) {
        public Input(String prompt, Optional<ExtractedSource> untrustedSource) {
            this(prompt, untrustedSource, List.of());
        }
    }

    @FunctionalInterface
    interface ReadTools {
        List<SearchHit> searchOwned(String query);
    }
}
