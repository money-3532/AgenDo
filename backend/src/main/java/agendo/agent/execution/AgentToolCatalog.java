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
                    .map(file -> Map.of("title", file.displayName(), "id", file.id().decimal(),
                            "revision", file.revision().decimal())).toList(),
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

    List<SearchHit> mentionedTodos(SessionActor actor, String prompt, tools.jackson.databind.JsonNode history) {
        var owner = owners.get(ResourceType.TODO);
        if (owner == null) return List.of();
        String existing = prompt.replaceAll("(?:新?建|添加|新增|另加)(?:个|一个)?待办[^，。；,;\\n]*", "");
        if (existing.isBlank()) return List.of();
        var context = new StringBuilder(existing);
        if (history != null && prompt.length() <= 40) {
            for (int i = history.size()-1; i >= Math.max(0, history.size()-8); i--) {
                var turn = history.path(i);
                if (turn.has("detail")) break;
                context.append('\n').append(turn.path("text").asString(""));
            }
        }
        String titles = context.toString();
        var page = owner.search(actor, new SearchFilter(null, List.of(ResourceType.TODO), null, null, 50, null));
        if (page.nextCursor() != null) return List.of();
        return page.items().stream().filter(hit -> {
            String title = hit.title();
            return titles.contains(title) || (title.startsWith("交") && title.length() >= 3
                    && existing.contains(title.substring(1) + "交了"));
        }).toList();
    }

    StructuredModelClient.ReadTools forActor(SessionActor actor) {
        return query -> {
            if (query == null || query.isBlank() || query.codePointCount(0, query.length()) > 200) {
                throw new IllegalArgumentException("请输入有效的搜索词");
            }
            var hits = new LinkedHashMap<List<?>, SearchHit>();
            for (var type : ResourceType.values()) {
                var owner = owners.get(type);
                if (owner == null) continue;
                var page = owner.search(actor, new SearchFilter(query.strip(), List.of(type), null, null, 10, null));
                for (var hit : page.items()) {
                    if (hit.ref().type() != type) continue;
                    if (type == ResourceType.NOTE && notes != null) {
                        var note = notes.read(actor, hit.ref().id());
                        hit = new SearchHit(hit.ref(), hit.title(), hit.summary(), null,
                                Map.of("revision", note.revision().decimal()));
                    }
                    hits.putIfAbsent(hit.occurrenceNo() == null ? List.of(hit.ref()) : List.of(hit.ref(), hit.occurrenceNo()), hit);
                }
            }
            if (assets != null) {
                for (var file : assets.list(actor, true, 10, null, query.strip(), null)) {
                    var ref = new Ref(ResourceType.ASSET, file.id());
                    String summary = "文件名：" + file.fileName()
                            + (file.purpose() == null ? "" : "｜用途：" + file.purpose());
                    hits.put(List.of(ref), new SearchHit(ref, file.displayName(), summary, null,
                            Map.of("revision", file.revision().decimal())));
                }
            }
            var rankedFiles = new LinkedHashMap<List<?>, SearchHit>();
            if (rag != null) for (var hit : rag.search(actor, query.strip())) {
                var key = List.of(hit.ref());
                var named = hits.get(key);
                rankedFiles.putIfAbsent(key, named == null || hit.details() != null ? hit
                        : new SearchHit(hit.ref(), hit.title(), hit.summary(), hit.occurrenceNo(), named.details()));
            }
            hits.forEach((key, hit) -> {
                if (hit.ref().type() == ResourceType.ASSET) rankedFiles.putIfAbsent(key, hit);
            });
            var result = new ArrayList<>(rankedFiles.values().stream().limit(10).toList());
            for (var hit : hits.values()) {
                if (hit.ref().type() != ResourceType.ASSET && result.size() < 20) result.add(hit);
            }
            return List.copyOf(result);
        };
    }
}
