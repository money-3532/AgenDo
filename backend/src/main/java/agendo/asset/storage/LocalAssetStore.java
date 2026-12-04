package agendo.asset.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

@Component
public class LocalAssetStore implements AssetStore {
    private final Path directory;

    public LocalAssetStore(@Value("${agendo.files.root:./ops/local/data/files}") String root) {
        directory = Path.of(root).toAbsolutePath().normalize().resolve("assets");
    }

    @Override
    public void store(UUID key, byte[] bytes) throws IOException {
        Files.createDirectories(directory);
        Files.write(path(key), bytes, StandardOpenOption.CREATE_NEW);
    }

    @Override
    public InputStream open(UUID key) throws IOException {
        return Files.newInputStream(path(key));
    }

    @Override
    public void remove(UUID key) throws IOException {
        Files.deleteIfExists(path(key));
    }

    private Path path(UUID key) {
        return directory.resolve(key.toString());
    }
}
