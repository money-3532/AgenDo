package agendo.agent.execution;

import agendo.asset.entity.Asset;
import agendo.common.contract.PhasePorts.*;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class AgentToolCatalog {
    private static final int SEARCH_LIMIT = 20;
    private static final int ASSET_SEARCH_LIMIT = 10;
    private final Map<ResourceType, OwnedSearch> owners;

    private final RagAssetSearch rag;

    private final agendo.note.service.NoteService notes;
    private final agendo.asset.service.AssetService assets;
    private final agendo.application.recycle.RecycleService recycle;

    public AgentToolCatalog(List<TypedProvider<OwnedSearch>> providers, RagAssetSearch rag) {
        this(providers, rag, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentToolCatalog(List<TypedProvider<OwnedSearch>> providers, RagAssetSearch rag,
                            agendo.note.service.NoteService notes, agendo.asset.service.AssetService assets,
                            agendo.application.recycle.RecycleService recycle) {
        this.notes = notes;
        this.assets = assets;
        this.recycle = recycle;
        this.rag = rag;
        owners = TypedProvider.index(providers);
    }

    StructuredModelClient.ModuleResult browse(SessionActor actor, String module, String title, boolean readBody,
                                              int matchIndex, String cursor) {
        int limit = 25;
        if (module.equals("NOTES")) {
            var page = notes.list(actor, title, limit, cursor);
            var matches = title == null ? page.items() : page.items().stream()
                    .filter(note -> note.title().contains(title)).toList();
            String full = null;
            if (readBody && title != null && !matches.isEmpty()
                    && (matchIndex > 0 && matchIndex <= matches.size()
                    || matchIndex == 0 && matches.size() == 1 && page.nextCursor() == null)) {
                var selected = notes.read(actor, matches.get(Math.max(0, matchIndex - 1)).id());
                full = "《" + selected.title() + "》正文\n\n"
                        + agendo.note.entity.NoteBody.parse(selected.body()).text();
            }
            return new StructuredModelClient.ModuleResult(matches.stream().map(agendo.note.entity.Note::title)
                    .toList(), page.nextCursor(), full);
        }
        if (module.equals("LIBRARY")) {
            var rows = assets.list(actor, true, limit + 1, cursor, title, null);
            return new StructuredModelClient.ModuleResult(rows.stream().limit(limit)
                    .map(agendo.asset.entity.Asset::displayName).toList(),
                    rows.size() > limit ? rows.get(limit - 1).id().decimal() : null, null);
        }
        if (module.equals("RECYCLE")) {
            var groups = new LinkedHashMap<String, Object>();
            for (var type : ResourceType.values()) {
                var page = recycle.list(actor, type, limit, null);
                groups.put(type.name(), Map.of("items", page.items().stream()
                        .map(item -> Map.of("title", item.title(), "deletedAt", item.deletedAt().toString())).toList(),
                        "truncated", page.nextCursor() != null));
            }
            return new StructuredModelClient.ModuleResult(groups, null, null);
        }
        throw new IllegalArgumentException("未知栏目");
    }

    Page<SearchHit> searchByDate(SessionActor actor, String kind, java.time.LocalDate from, java.time.LocalDate to) {
        var types = switch (kind) {
            case "TODO" -> List.of(ResourceType.TODO);
            case "CALENDAR" -> List.of(ResourceType.CALENDAR_EVENT, ResourceType.CALENDAR_SERIES);
            default -> throw new IllegalArgumentException("请选择待办或日程");
        };
        var hits = new ArrayList<SearchHit>();
        boolean truncated = false;
        for (var type : types) {
            var owner = owners.get(type);
            if (owner == null) throw new IllegalStateException("日期查询暂不可用");
            var page = owner.search(actor, new SearchFilter(null, List.of(type), from, to.plusDays(1), 50, null));
            hits.addAll(page.items());
            truncated |= page.nextCursor() != null;
        }
        return new Page<>(hits, truncated ? "more" : null);
    }

    StructuredModelClient.ReadTools forActor(SessionActor actor) {
        return query -> {
            if (query == null || query.isBlank() || query.codePointCount(0, query.length()) > 200) {
                throw new IllegalArgumentException("请输入有效的搜索词");
            }
            String q = query.strip();
            var hits = new LinkedHashMap<List<?>, SearchHit>();
            int assetCount = 0;

            // 资料检索优先于其他栏目，并给文件类结果单独预留最多 10 条，避免被待办/笔记结果挤掉。
            if (rag != null) {
                for (var hit : rag.search(actor, q)) {
                    if (hit.ref().type() != ResourceType.ASSET || assetCount >= ASSET_SEARCH_LIMIT) continue;
                    if (hits.putIfAbsent(List.of(hit.ref()), hit) == null) assetCount++;
                }
            }
            // 文件名/用途/关键词兜底：正文无法解析或 RAG 命中不足时，仍能按资料目录定位文件。
            if (assetCount < ASSET_SEARCH_LIMIT && assets != null) {
                for (var asset : assets.list(actor, true, ASSET_SEARCH_LIMIT, null, q, null)) {
                    var ref = new Ref(ResourceType.ASSET, asset.id());
                    var hit = new SearchHit(ref, asset.displayName(), assetSummary(asset), null);
                    if (hits.putIfAbsent(List.of(ref), hit) == null) {
                        assetCount++;
                        if (assetCount >= ASSET_SEARCH_LIMIT) break;
                    }
                }
            }

            for (var type : ResourceType.values()) {
                var owner = owners.get(type);
                if (owner == null) continue;
                var page = owner.search(actor, new SearchFilter(q, List.of(type), null, null, 10, null));
                for (var hit : page.items()) {
                    if (hit.ref().type() == type) hits.putIfAbsent(hit.occurrenceNo() == null ? List.of(hit.ref()) : List.of(hit.ref(), hit.occurrenceNo()), hit);
                }
            }
            return new ArrayList<>(hits.values()).stream().limit(SEARCH_LIMIT).toList();
        };
    }

    private static String assetSummary(Asset asset) {
        var parts = new ArrayList<String>();
        if (asset.purpose() != null && !asset.purpose().isBlank()) parts.add("用途：" + asset.purpose());
        if (asset.fileName() != null && !asset.fileName().isBlank()) parts.add("文件名：" + asset.fileName());
        return String.join("｜", parts);
    }
}
