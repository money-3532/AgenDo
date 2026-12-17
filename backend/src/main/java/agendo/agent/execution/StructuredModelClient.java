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
                 List<ConfirmedResult> recentResults, tools.jackson.databind.JsonNode history) {
        public Input(String prompt, Optional<ExtractedSource> source, List<ConfirmedResult> results) {
            this(prompt, source, results, null);
        }
        public Input(String prompt, Optional<ExtractedSource> untrustedSource) {
            this(prompt, untrustedSource, List.of());
        }
    }

    record ModuleResult(Object listing, String nextCursor, String fullNote) {}

    @FunctionalInterface
    interface ReadTools {
        List<SearchHit> searchOwned(String query);
        default List<SearchHit> mentionedTodos() { return List.of(); }

        default ModuleResult browse(String module, String title, boolean readBody, int matchIndex, String cursor) {
            throw new IllegalArgumentException("当前分析不支持栏目查询");
        }

        default agendo.common.contract.PhasePorts.Page<SearchHit> searchByDate(
                String kind, java.time.LocalDate from, java.time.LocalDate to) {
            throw new IllegalArgumentException("当前分析不支持按日期查询");
        }
    }
}
