package dev.nategriff.mmocpg;

import com.google.gson.Gson;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Reads the mod's vault base URL from a hand-editable JSON config file at
 * {@code <configDir>/mmocpg/vault-config.json} — the same {@code mmocpg}
 * subdirectory {@code LinkManager}'s adapter-token file already lives in.
 *
 * <p>Plain Java, no rendering/game-thread concerns, matching {@link
 * LinkManager}'s style.
 *
 * <p>Issue #47 added {@link #save} — a title-screen settings screen's
 * write-from-code path, exactly what this class's javadoc used to say did
 * not exist yet (see GitHub issue #37 for the original config-file-only
 * baseline). {@link #load} is unchanged: it is still the process-start
 * baseline, and {@code save} does not attempt any live-reload of its
 * own — the caller (the settings screen) is responsible for also pushing
 * the new value into the running {@code LinkManager}.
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
     * than throwing — matching {@code LinkManager#loadSavedToken()}'s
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

    /**
     * Writes {@code settings} to {@code <configDir>/mmocpg/vault-config.json},
     * in the same {@link ConfigFile} shape {@link #load} reads — so a file this
     * writes and a hand-edited one stay interchangeable, and a save-then-load
     * round trip returns exactly what was saved. Unlike {@link #writeDefault},
     * this is not best-effort: a caller (the issue #47 settings screen) needs
     * to know whether the write actually landed, so a failure is a thrown
     * {@link IOException} rather than a swallowed one.
     *
     * <p>Takes the whole {@link Settings} record, not just a URL, on purpose:
     * this method has no way to know what the file's other key
     * ({@code useNamespacedCommands}) currently holds, so a caller that only
     * means to change the URL must read the existing {@link Settings} first
     * (e.g. from the {@code LinkManager} already holding them) and pass that
     * value straight through, rather than this method silently defaulting —
     * and possibly clobbering — a key it was never told about.
     *
     * @throws IllegalArgumentException if {@code settings.baseUrl()} fails
     *                                   {@link #isValidBaseUrl} — defense in
     *                                   depth against ever persisting a base
     *                                   URL {@link VaultApiClient} cannot use,
     *                                   even if a future caller forgets to
     *                                   check first.
     */
    public static void save(Path configDir, Settings settings) throws IOException {
        if (!isValidBaseUrl(settings.baseUrl())) {
            throw new IllegalArgumentException("Not a valid vault base URL: " + settings.baseUrl());
        }
        Path configFilePath = configDir.resolve("mmocpg").resolve("vault-config.json");
        Files.createDirectories(configFilePath.getParent());
        Files.writeString(configFilePath,
            new Gson().toJson(new ConfigFile(settings.baseUrl(), settings.useNamespacedCommands())));
    }

    /**
     * A URL is worth writing to disk (and handing to {@link VaultApiClient})
     * only if it is non-blank, starts with a scheme {@code VaultApiClient}
     * actually understands, and parses as a URI with a host.
     *
     * <p>The scheme check is deliberately narrower than "has some scheme":
     * {@code VaultApiClient}'s constructor branches on
     * {@code baseUrl.startsWith("https://")} to choose between its HTTP/1.1
     * and HTTP/2 clients (see its own javadoc), with anything else silently
     * falling into the HTTP/1.1 branch — so a URL with, say, a bare
     * {@code ftp://} or no scheme at all would not fail loudly here, it would
     * just quietly misbehave two classes away. Requiring exactly
     * {@code http://} or {@code https://} up front keeps that branch's
     * assumption true for anything this method has approved.
     *
     * <p>The host check catches the input {@code "http://"} on its own, which
     * has the right prefix and parses as a syntactically valid URI but has
     * nothing after the scheme for {@link VaultApiClient} to actually connect
     * to.
     */
    public static boolean isValidBaseUrl(String url) {
        if (url == null) {
            return false;
        }
        String trimmed = url.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return false;
        }
        try {
            URI uri = new URI(trimmed);
            return uri.getHost() != null && !uri.getHost().isBlank();
        } catch (URISyntaxException e) {
            return false;
        }
    }
}
