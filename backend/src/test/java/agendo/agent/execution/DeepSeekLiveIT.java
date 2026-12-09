package agendo.agent.execution;

import agendo.common.contract.PhasePorts.ExtractedSource;
import agendo.common.contract.PhasePorts.SourceFragment;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.*;

class DeepSeekLiveIT {
    @Test
    void extractsTodoFromSyntheticNotice() {
        var environment = new StandardEnvironment();
        String key = environment.getProperty("DEEPSEEK_API_KEY");
        assertTrue(key != null && !key.isBlank(), "请在当前终端设置 DEEPSEEK_API_KEY");
        var model = new DeepSeekModelConfiguration().deepSeekModelClient(JsonMapper.builder().build(), environment);
        var source = new ExtractedSource(List.of(new SourceFragment("合成通知", "请提交报名表。")));
        var result = model.analyze(new StructuredModelClient.Input(
                "从通知中提取一个待办，待办标题为「提交报名表」。", Optional.of(source)), query -> List.of());
        assertEquals("CANDIDATES", result.kind());
        assertTrue(StreamSupport.stream(result.candidates().spliterator(), false)
                .anyMatch(candidate -> "TODO_CREATE".equals(candidate.path("action").asString())
                        && "提交报名表".equals(candidate.path("draft").path("title").asString())));
    }
}
