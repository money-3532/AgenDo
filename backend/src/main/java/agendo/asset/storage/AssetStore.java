package agendo.asset.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

public interface AssetStore {
    void store(UUID key, byte[] bytes) throws IOException;
    InputStream open(UUID key) throws IOException;
    void remove(UUID key) throws IOException;
}
