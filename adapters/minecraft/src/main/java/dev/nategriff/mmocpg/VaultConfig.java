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

    /**
     * See {@link #load}'s javadoc on {@code useNamespacedCommands} for why
     * this defaults to {@code false}.
     */
    public static final boolean DEFAULT_USE_NAMESPACED_COMMANDS = false;

    /**
     * The mod's resolved settings, as returned by {@link #load}.
     *
     * @param useNamespacedCommands whether give/item commands are sent as
     *                              {@code minecraft:give}/{@code minecraft:item}
     *                              instead of the plain {@code give}/{@code item}
     */
    public record Settings(String baseUrl, boolean useNamespacedCommands) {}

    /** {@code Boolean}, not {@code boolean}: a missing key must be distinguishable (as null) from an explicit {@code false}. */
    private record ConfigFile(String baseUrl, Boolean useNamespacedCommands) {}

    private VaultConfig() {
    }

    /**
     * Resolves the mod's settings from {@code <configDir>/mmocpg/vault-config.json}.
     *
     * <p>If the file is absent, unreadable, malformed, or {@code baseUrl} is
     * null/blank, {@code baseUrl} degrades to {@link #DEFAULT_BASE_URL} rather
     * than throwing — matching {@link LinkManager#loadSavedToken()}'s
     * best-effort error handling. When the file is absent, a default one is
     * written out (best-effort) so the player has an example file to
     * hand-edit. A missing/null {@code useNamespacedCommands} key degrades the
     * same way, to {@link #DEFAULT_USE_NAMESPACED_COMMANDS}.
     *
     * <p>{@code useNamespacedCommands} defaults to {@code false} because
     * vanilla Minecraft never registers a {@code minecraft:}-namespaced alias
     * for any built-in command — singleplayer's integrated server and a
     * vanilla dedicated server both build their command tree from the same
     * {@code net.minecraft.commands.Commands} constructor, which registers
     * {@code GiveCommand}/{@code ItemCommands} only under their bare literal
     * name (verified against the real MC 26.2 {@code Commands} class; there is
     * no namespace-redirect loop anywhere in it). The {@code minecraft:}
     * fallback is Bukkit/Paper/Spigot-specific: those servers' own command map
     * registers every vanilla command under both its bare name and a
     * {@code minecraft:}-prefixed fallback specifically so a plugin can shadow
     * the bare name (e.g. EssentialsX's own {@code /give}) without losing
     * access to vanilla's. Sending the namespaced form unconditionally (as a
     * prior fix for that EssentialsX case did — see issue #40) therefore broke
     * every claim/import on vanilla, where {@code minecraft:give} simply is
     * not a registered command. Set this to {@code true} only when the
     * connected server is Bukkit-family AND has a plugin shadowing
     * {@code /give} or {@code /item}.
     */
    public static Settings load(Path configDir) {
        Path configFilePath = configDir.resolve("mmocpg").resolve("vault-config.json");
        Gson gson = new Gson();

        if (!Files.exists(configFilePath)) {
            writeDefault(configFilePath, gson);
            return new Settings(DEFAULT_BASE_URL, DEFAULT_USE_NAMESPACED_COMMANDS);
        }

        try {
            String json = Files.readString(configFilePath);
            ConfigFile parsed = gson.fromJson(json, ConfigFile.class);
            if (parsed == null) {
                return new Settings(DEFAULT_BASE_URL, DEFAULT_USE_NAMESPACED_COMMANDS);
            }
            String baseUrl = (parsed.baseUrl() == null || parsed.baseUrl().isBlank())
                ? DEFAULT_BASE_URL
                : parsed.baseUrl();
            boolean useNamespacedCommands = parsed.useNamespacedCommands() == null
                ? DEFAULT_USE_NAMESPACED_COMMANDS
                : parsed.useNamespacedCommands();
            return new Settings(baseUrl, useNamespacedCommands);
        } catch (Exception e) {
            // Best-effort: covers IOException (unreadable file) and Gson's
            // JsonSyntaxException (malformed JSON) alike, degrading to the
            // defaults rather than preventing the mod from starting.
            return new Settings(DEFAULT_BASE_URL, DEFAULT_USE_NAMESPACED_COMMANDS);
        }
    }

    private static void writeDefault(Path configFilePath, Gson gson) {
        try {
            Files.createDirectories(configFilePath.getParent());
            Files.writeString(configFilePath,
                gson.toJson(new ConfigFile(DEFAULT_BASE_URL, DEFAULT_USE_NAMESPACED_COMMANDS)));
        } catch (IOException ignored) {
            // Best-effort: falling back to the defaults in memory is fine
            // even if we couldn't write the example file to disk.
        }
    }
}
