package agendo.agent.execution;

import agendo.agent.input.DocumentExtractionException;
import agendo.agent.input.DocumentExtractor;
import agendo.asset.entity.Asset;
import agendo.asset.service.AssetService;
import agendo.common.contract.PhasePorts.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Component
class RagAssetSearch {
    private static final Duration BUDGET = Duration.ofSeconds(30);
    private static final int MAX_CORPUS_CHARS = 2_000_000;
    private final Semaphore workerSlot = new Semaphore(1);

    private final AssetService assets;
    private final SessionAccess sessions;
    private final JsonMapper json;
    private final DocumentExtractor extractor;
    private final String python;
    private final Path worker;

    RagAssetSearch(AssetService assets, SessionAccess sessions, JsonMapper json, ObjectProvider<DocumentExtractor.OcrEngine> ocr,
                   @Value("${agendo.rag.python:}") String python,
                   @Value("${agendo.rag.worker:backend/rag/java_search.py}") String worker) {
        this.assets = assets;
        this.sessions = sessions;
        this.json = json;
        this.python = python;
        this.worker = Path.of(worker).toAbsolutePath();
        this.extractor = new DocumentExtractor(ocr.getIfAvailable(() -> (image, time) -> {
            return "";
        }));
    }

    List<SearchHit> search(SessionActor actor, String query) {
        if (python.isBlank()) return List.of();
        if (!workerSlot.tryAcquire()) throw unavailable(null);
        try {
            return searchLibrary(actor, query, System.nanoTime() + BUDGET.toNanos());
        } catch (IOException | tools.jackson.core.JacksonException failure) {
            throw unavailable(failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw unavailable(failure);
        } finally {
            workerSlot.release();
        }
    }

    private List<SearchHit> searchLibrary(SessionActor actor, String query, long deadline)
            throws IOException, InterruptedException {
        var documents = new ArrayList<Document>();
        var candidates = new LinkedHashMap<String, Asset>();
        String cursor = null;
        long characters = 0;
        while (true) {
            remaining(deadline);
            var page = assets.list(actor, true, 50, cursor, null, null);
            if (page.isEmpty()) break;
            for (var asset : page) {
                remaining(deadline);
                var fragments = read(actor, asset);
                if (fragments.isEmpty()) continue;
                characters += fragments.stream().mapToLong(fragment -> fragment.text().length()).sum();
                if (characters > MAX_CORPUS_CHARS) throw unavailable(null);
                String id = asset.id().decimal();
                documents.add(new Document(id, asset.displayName(), asset.fileName(), asset.purpose(),
                        asset.keywords(), fragments));
                candidates.put(id, asset);
            }
            if (page.size() < 50) break;
            cursor = page.get(page.size() - 1).id().decimal();
        }
        if (documents.isEmpty()) return List.of();

        var hits = runWorker(new Request(query, documents), deadline);
        if (!sessions.isAuthorized(actor)) throw unavailable(null);
        var result = new ArrayList<SearchHit>();
        for (var hit : hits) {
            var indexed = candidates.remove(hit.id());
            if (indexed == null) continue;
            try {
                var current = assets.details(actor, indexed.id());
                if (current.inLibrary() && current.revision().equals(indexed.revision())) {
                    result.add(new SearchHit(new Ref(ResourceType.ASSET, current.id()), current.displayName(),
                            "文件名：" + current.fileName()
                                    + (current.purpose() == null ? "" : "｜用途：" + current.purpose())
                                    + "｜" + hit.location() + "：" + hit.excerpt(), null,
                            java.util.Map.of("revision", current.revision().decimal())));
                }
            } catch (AssetService.Failure failure) {
                if (failure.status().value() != 404) throw failure;
            }
        }
        return List.copyOf(result);
    }

    private List<SourceFragment> read(SessionActor actor, Asset asset) throws IOException {
        try (var content = assets.openSaved(actor, asset.id()).content()) {
            return extractor.extract(new StagedInput(asset.mediaType(), asset.sizeBytes(), content)).fragments();
        } catch (DocumentExtractionException | NoSuchElementException ignored) {
            return List.of();
        }
    }

    private Hit[] runWorker(Request request, long deadline) throws IOException, InterruptedException {
        Path directory = Files.createTempDirectory("agendo-rag-");
        Path input = directory.resolve("request.json");
        Path output = directory.resolve("response.json");
        Process process = null;
        try {
            json.writeValue(input.toFile(), request);
            remaining(deadline);
            var builder = new ProcessBuilder(python, "-B", worker.toString(), input.toString(), output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            process = builder.start();
            if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS) || process.exitValue() != 0) {
                throw unavailable(null);
            }
            return json.readValue(output.toFile(), Hit[].class);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                process.onExit().join();
            }
            Files.deleteIfExists(output);
            Files.deleteIfExists(input);
            Files.deleteIfExists(directory);
        }
    }

    private static long remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw unavailable(null);
        return nanos;
    }

    private static IllegalStateException unavailable(Throwable cause) {
        return new IllegalStateException("资料正文检索暂不可用", cause);
    }

    private record Request(String query, List<Document> documents) {}
    private record Document(String id, String displayName, String fileName, String purpose, List<String> keywords,
                            List<SourceFragment> fragments) {}
    private record Hit(String id, String location, String excerpt) {}
}
