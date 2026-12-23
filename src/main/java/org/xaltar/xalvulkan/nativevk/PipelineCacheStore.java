package org.xaltar.xalvulkan.nativevk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Cache disque des artéfacts de pipeline (SPIR-V compilés, blobs de pipeline par clé). */
public final class PipelineCacheStore {
    private final Path directory;

    public PipelineCacheStore(Path directory) {
        this.directory = directory;
    }

    public Path directory() {
        return directory;
    }

    public Path file(String key) {
        return directory.resolve(hash(key) + ".bin");
    }

    public byte[] get(String key) {
        Path path = file(key);
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            return Files.readAllBytes(path);
        } catch (IOException error) {
            return null;
        }
    }

    public boolean put(String key, byte[] data) {
        if (data == null) {
            return false;
        }
        try {
            Files.createDirectories(directory);
            Path target = file(key);
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.write(temp, data);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException error) {
            return false;
        }
    }

    public static String hash(String key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes, 0, 16);
        } catch (NoSuchAlgorithmException unavailable) {
            return Integer.toHexString(key.hashCode());
        }
    }
}
