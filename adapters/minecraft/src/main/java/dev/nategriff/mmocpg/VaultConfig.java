package dev.nategriff.mmocpg;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Reads the mod's vault base URL from a hand-editable JSON config file at
 * {@code <configDir>/mmocpg/vault-config.json} — the same {@code mmocpg}
 * subdirectory {@link LinkManager}'s adapter-token file already lives in.
 *
 * <p>Plain Java, no rendering/game-thread concerns, matching {@link
 * LinkManager}'s style. There's no live-reload or in-code save path here:
 * this is the config-file baseline only (see GitHub issue #37); a future
 * in-game settings screen can add a write-from-code path if/when it lands.
 */
public final class VaultConfig {
    public static final String DEFAULT_BASE_URL = "http://localhost:8080";

    private record ConfigFile(String baseUrl) {}

    private VaultConfig() {
    }

    /**
     * Resolves the vault base URL from {@code <configDir>/mmocpg/vault-config.json}.
     *
     * <p>If the file is absent, unreadable, malformed, or its {@code baseUrl}
     * is null/blank, this degrades to {@link #DEFAULT_BASE_URL} rather than
     * throwing — matching {@link LinkManager#loadSavedToken()}'s best-effort
     * error handling. When the file is absent, a default one is written out
     * (best-effort) so the player has an example file to hand-edit.
     */
    public static String load(Path configDir) {
        Path configFilePath = configDir.resolve("mmocpg").resolve("vault-config.json");
        Gson gson = new Gson();

        if (!Files.exists(configFilePath)) {
            writeDefault(configFilePath, gson);
            return DEFAULT_BASE_URL;
        }

        try {
            String json = Files.readString(configFilePath);
            ConfigFile parsed = gson.fromJson(json, ConfigFile.class);
            if (parsed == null || parsed.baseUrl() == null || parsed.baseUrl().isBlank()) {
                return DEFAULT_BASE_URL;
            }
            return parsed.baseUrl();
        } catch (Exception e) {
            // Best-effort: covers IOException (unreadable file) and Gson's
            // JsonSyntaxException (malformed JSON) alike, degrading to the
            // default rather than preventing the mod from starting.
            return DEFAULT_BASE_URL;
        }
    }

    private static void writeDefault(Path configFilePath, Gson gson) {
        try {
            Files.createDirectories(configFilePath.getParent());
            Files.writeString(configFilePath, gson.toJson(new ConfigFile(DEFAULT_BASE_URL)));
        } catch (IOException ignored) {
            // Best-effort: falling back to the default URL in memory is fine
            // even if we couldn't write the example file to disk.
        }
    }
}
