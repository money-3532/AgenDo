package phasefixtures;

import agendo.common.contract.PhasePorts.AgentAnalysisApi;
import agendo.common.contract.PhasePorts.Analysis;
import agendo.common.contract.PhasePorts.SavedAssetReader;
import agendo.common.contract.PhasePorts.StagedAssetReader;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.json.JsonMapper;

import java.util.NoSuchElementException;

@Configuration(proxyBeanMethods = false)
public class AnalyzeInputFixture {
    @Bean @Primary
    AgentAnalysisApi analysisFixture(JsonMapper json) {
        return (actor, prompt, source) -> new Analysis("CLARIFICATION", json.createArrayNode(), "请补充日期");
    }

    @Bean
    @org.springframework.context.annotation.Primary
    StagedAssetReader stagedAssetFixture() {
        return (actor, interactionId, uploadId) -> { throw new NoSuchElementException(); };
    }

    @Bean @Primary
    SavedAssetReader unavailableSavedAssetFixture() {
        return (actor, assetId) -> { throw new NoSuchElementException(); };
    }
}
