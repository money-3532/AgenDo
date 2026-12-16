package agendo.agent.execution;

import agendo.common.contract.PhasePorts.*;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class AgentToolCatalog {
    private final Map<ResourceType, OwnedSearch> owners;

    private final RagAssetSearch rag;

    public AgentToolCatalog(List<TypedProvider<OwnedSearch>> providers, RagAssetSearch rag) {
        this.rag = rag;
        owners = TypedProvider.index(providers);
    }

    StructuredModelClient.ReadTools forActor(SessionActor actor) {
        return query -> {
            if (query == null || query.isBlank() || query.codePointCount(0, query.length()) > 200) {
                throw new IllegalArgumentException("请输入有效的搜索词");
            }
            var hits = new LinkedHashMap<Ref, SearchHit>();
            for (var hit : rag.search(actor, query.strip())) hits.put(hit.ref(), hit);
            for (var type : ResourceType.values()) {
                var owner = owners.get(type);
                if (owner == null) continue;
                var page = owner.search(actor, new SearchFilter(query.strip(), List.of(type), null, null, 10, null));
                for (var hit : page.items()) {
                    if (hit.ref().type() == type) hits.putIfAbsent(hit.ref(), hit);
                }
            }
            return new ArrayList<>(hits.values()).stream().limit(10).toList();
        };
    }
}
