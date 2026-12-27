package org.yanoproject.app.e2e;

import org.yanoproject.api.config.YanoPropertyKeys;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * The devnet profile with the local node-to-client socket on. The socket is {@code -Dn2c.ogmios.socket} when an
 * external Ogmios waits on it, otherwise {@code ipc/node.socket} in the profile's temporary storage directory.
 */
public final class N2cOgmiosTestProfile extends DevnetTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.put(YanoPropertyKeys.N2c.SOCKET_PATH, socketPath().toString());
        return overrides;
    }

    private static Path socketPath() {
        String external = System.getProperty("n2c.ogmios.socket");
        if (external != null && !external.isBlank()) {
            return Path.of(external);
        }
        try {
            return Files.createDirectories(TEMP_STORAGE_DIR.resolve("ipc")).resolve("node.socket");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
