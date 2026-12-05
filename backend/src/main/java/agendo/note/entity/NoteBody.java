package agendo.note.entity;

import agendo.common.contract.PosId;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static agendo.common.http.BusinessRequest.*;

public record NoteBody(JsonNode json, String text, List<PosId> attachments) {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static NoteBody parse(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) node = JSON.createArrayNode();
        if (!node.isArray() || node.size() > 500) throw validation();
        var text = new StringBuilder();
        var assets = new ArrayList<PosId>();
        int count = 0;
        for (var item : node) {
            switch (item.path("type").asString()) {
                case "PARAGRAPH" -> {
                    keys(item, Set.of("type", "runs"));
                    count += runs(item.path("runs"), text);
                }
                case "LIST", "CHECKLIST" -> {
                    boolean checklist = item.path("type").asString().equals("CHECKLIST");
                    keys(item, checklist ? Set.of("type", "items") : Set.of("type", "items", "ordered"));
                    if (!checklist && !item.path("ordered").isBoolean()) throw validation();
                    var entries = item.path("items");
                    if (!entries.isArray() || entries.isEmpty() || entries.size() > 200) throw validation();
                    for (var entry : entries) {
                        keys(entry, checklist ? Set.of("runs", "checked") : Set.of("runs"));
                        if (checklist && !entry.path("checked").isBoolean()) throw validation();
                        count += runs(entry.path("runs"), text);
                    }
                }
                case "ATTACHMENT" -> {
                    keys(item, Set.of("type", "assetId"));
                    assets.add(id(item.path("assetId")));
                }
                default -> throw validation();
            }
            if (count > 20_000 || assets.size() > 20) throw validation();
        }
        return new NoteBody(node, text.toString().stripTrailing(), assets.stream().distinct().toList());
    }

    private static int runs(JsonNode runs, StringBuilder text) {
        if (!runs.isArray() || runs.size() > 200) throw validation();
        int count = 0;
        for (var run : runs) {
            keys(run, Set.of("text", "marks", "href"));
            var field = run.path("text");
            if (!field.isString()) throw validation();
            String value = field.asString();
            if (value.codePoints().anyMatch(cp -> (cp < 32 && cp != 9 && cp != 10 && cp != 13) || cp == 127)) {
                throw validation();
            }
            count += value.codePointCount(0, value.length());
            if (count > 20_000) throw validation();
            text.append(value);
            if (run.has("marks")) {
                var marks = run.path("marks");
                if (!marks.isArray() || marks.size() > 2) throw validation();
                var seen = new HashSet<String>();
                for (var mark : marks) {
                    var style = mark.asString();
                    if ((!style.equals("BOLD") && !style.equals("ITALIC")) || !seen.add(style)) throw validation();
                }
            }
            if (run.has("href")) validateLink(run.path("href"));
        }
        text.append('\n');
        return count;
    }

    private static void validateLink(JsonNode node) {
        if (!node.isString() || node.asString().length() > 2048) throw validation();
        try {
            var uri = URI.create(node.asString());
            if ((!node.asString().startsWith("https://") && !node.asString().startsWith("http://"))
                    || uri.getHost() == null || uri.getUserInfo() != null) throw validation();
        } catch (IllegalArgumentException invalid) {
            throw validation();
        }
    }

    public static void keys(JsonNode node, Set<String> permitted) {
        if (!node.isObject() || !permitted.containsAll(node.propertyNames())) throw validation();
    }
}
