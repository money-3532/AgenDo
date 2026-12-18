package agendo.agent.input;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class CandidateStepIdsTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void preservesTheThreeStepPlanThroughPreviewNumbering() {
        var model = json.readTree("""
                [
                  {"clientId":"todo-1","action":"TODO_CREATE","draft":{"title":"春展准备"}},
                  {"clientId":"note-1","action":"NOTE_CREATE","draft":{"title":"春展准备清单","body":[]}},
                  {"clientId":"rel-1","action":"RELATION_CREATE","draft":{
                    "left":{"fromStep":"note-1","output":"target"},
                    "right":{"fromStep":"todo-1","output":"target"}},
                    "dependsOn":["note-1","todo-1"]}
                ]
                """);
        var response = AnalyzeInputController.canonicalCandidateIds(model);
        assertEquals("s1", response.at("/0/clientId").asString());
        assertEquals("s2", response.at("/1/clientId").asString());
        assertEquals("s3", response.at("/2/clientId").asString());
        assertEquals("s2", response.at("/2/draft/left/fromStep").asString());
        assertEquals("s1", response.at("/2/draft/right/fromStep").asString());
        assertEquals("s2", response.at("/2/dependsOn/0").asString());
        assertEquals("s1", response.at("/2/dependsOn/1").asString());
        assertEquals(model.at("/0/draft"), response.at("/0/draft"));
        assertEquals(model.at("/1/draft"), response.at("/1/draft"));
        assertEquals("note-1", model.at("/2/draft/left/fromStep").asString());
    }

    @Test
    void rejectsUnresolvedReferencesInsteadOfAccidentallyBindingAnotherStep() {
        var model = json.readTree("""
                [{"clientId":"original","action":"TODO_CREATE","draft":{"title":"作业"}},
                 {"clientId":"edit","action":"TODO_UPDATE",
                  "draft":{"id":{"fromStep":"s1","output":"target"},"changes":{"title":"修改"}},
                  "dependsOn":["s1"]}]
                """);
        assertThrows(IllegalStateException.class, () -> AnalyzeInputController.canonicalCandidateIds(model));
    }
}
