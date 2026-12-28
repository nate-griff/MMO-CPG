package dev.nategriff.mmocpg;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VaultConfigTest {

    private static final String DEFAULT_BASE_URL = "http://localhost:8080";

    @Test
    void loadReturnsDefaultUrlWhenNoFileExists(@TempDir Path configDir) {
        String baseUrl = VaultConfig.load(configDir).baseUrl();
        assertEquals(DEFAULT_BASE_URL, baseUrl);
    }

    @Test
    void loadWritesDefaultConfigFileWhenNoneExists(@TempDir Path configDir) throws Exception {
        VaultConfig.load(configDir);

        Path configFile = configDir.resolve("mmocpg").resolve("vault-config.json");
        assertTrue(Files.exists(configFile));
        assertTrue(Files.readString(configFile).contains(DEFAULT_BASE_URL));
    }

    @Test
    void loadReturnsCustomUrlWhenFilePresentWithValidUrl(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"), "{\"baseUrl\":\"https://vault.example.com\"}");

        String baseUrl = VaultConfig.load(configDir).baseUrl();
        assertEquals("https://vault.example.com", baseUrl);
    }

    @Test
    void loadReturnsDefaultUrlWhenFileIsMalformedJson(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"), "{ this is not valid json ");

        String baseUrl = VaultConfig.load(configDir).baseUrl();
        assertEquals(DEFAULT_BASE_URL, baseUrl);
    }

    @Test
    void loadReturnsDefaultUrlWhenBaseUrlKeyIsMissing(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"), "{}");

        String baseUrl = VaultConfig.load(configDir).baseUrl();
        assertEquals(DEFAULT_BASE_URL, baseUrl);
    }

    @Test
    void loadReturnsDefaultUrlWhenBaseUrlIsBlank(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"), "{\"baseUrl\":\"   \"}");

        String baseUrl = VaultConfig.load(configDir).baseUrl();
        assertEquals(DEFAULT_BASE_URL, baseUrl);
    }

    @Test
    void loadReturnsDefaultUrlWhenBaseUrlIsNull(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"), "{\"baseUrl\":null}");

        String baseUrl = VaultConfig.load(configDir).baseUrl();
        assertEquals(DEFAULT_BASE_URL, baseUrl);
    }

    @Test
    void loadDoesNotOverwriteExistingCustomConfigFile(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Path configFile = modDir.resolve("vault-config.json");
        Files.writeString(configFile, "{\"baseUrl\":\"https://vault.example.com\"}");

        VaultConfig.load(configDir);

        assertEquals("https://vault.example.com", VaultConfig.load(configDir).baseUrl());
        assertTrue(Files.readString(configFile).contains("vault.example.com"));
    }

    // ==================================================================
    // Issue #40: useNamespacedCommands opt-in.
    // ==================================================================

    @Test
    void loadDefaultsUseNamespacedCommandsToFalseWhenNoFileExists(@TempDir Path configDir) {
        assertFalse(VaultConfig.load(configDir).useNamespacedCommands());
    }

    @Test
    void loadWritesDefaultConfigFileWithNamespacedCommandsFalse(@TempDir Path configDir) throws Exception {
        VaultConfig.load(configDir);

        Path configFile = configDir.resolve("mmocpg").resolve("vault-config.json");
        assertTrue(Files.readString(configFile).contains("\"useNamespacedCommands\":false"));
    }

    @Test
    void loadReturnsTrueWhenFileSetsUseNamespacedCommands(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"),
            "{\"baseUrl\":\"https://vault.example.com\",\"useNamespacedCommands\":true}");

        assertTrue(VaultConfig.load(configDir).useNamespacedCommands());
    }

    @Test
    void loadDefaultsUseNamespacedCommandsToFalseWhenKeyIsMissing(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"), "{\"baseUrl\":\"https://vault.example.com\"}");

        assertFalse(VaultConfig.load(configDir).useNamespacedCommands());
    }

    @Test
    void loadDefaultsUseNamespacedCommandsToFalseWhenFileIsMalformedJson(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"), "{ this is not valid json ");

        assertFalse(VaultConfig.load(configDir).useNamespacedCommands());
    }

    // ==================================================================
    // Issue #47: isValidBaseUrl.
    // ==================================================================

    @Test
    void isValidBaseUrlAcceptsPlainHttpLocalhost() {
        assertTrue(VaultConfig.isValidBaseUrl("http://localhost:8080"));
    }

    @Test
    void isValidBaseUrlAcceptsHttpsDomain() {
        assertTrue(VaultConfig.isValidBaseUrl("https://vault.example.com"));
    }

    @Test
    void isValidBaseUrlRejectsNull() {
        assertFalse(VaultConfig.isValidBaseUrl(null));
    }

    @Test
    void isValidBaseUrlRejectsBlank() {
        assertFalse(VaultConfig.isValidBaseUrl("   "));
    }

    @Test
    void isValidBaseUrlRejectsEmptyString() {
        assertFalse(VaultConfig.isValidBaseUrl(""));
    }

    @Test
    void isValidBaseUrlRejectsMissingScheme() {
        assertFalse(VaultConfig.isValidBaseUrl("localhost:8080"));
    }

    @Test
    void isValidBaseUrlRejectsNonHttpScheme() {
        // VaultApiClient only branches correctly on http:// vs https:// (see
        // its own javadoc); anything else would silently fall into the
        // HTTP/1.1 branch rather than fail loudly, so this must be rejected
        // here instead.
        assertFalse(VaultConfig.isValidBaseUrl("ftp://vault.example.com"));
    }

    @Test
    void isValidBaseUrlRejectsSchemeWithNoHost() {
        assertFalse(VaultConfig.isValidBaseUrl("http://"));
    }

    @Test
    void isValidBaseUrlRejectsMalformedUri() {
        assertFalse(VaultConfig.isValidBaseUrl("http://[not-valid"));
    }

    @Test
    void isValidBaseUrlAcceptsUrlWithPath() {
        assertTrue(VaultConfig.isValidBaseUrl("https://example.com/vault"));
    }

    // ==================================================================
    // Issue #47: save.
    // ==================================================================

    @Test
    void saveThenLoadRoundTripsBaseUrl(@TempDir Path configDir) throws Exception {
        VaultConfig.save(configDir, new VaultConfig.Settings("https://round-trip.example.com", false));

        assertEquals("https://round-trip.example.com", VaultConfig.load(configDir).baseUrl());
    }

    @Test
    void saveThenLoadRoundTripsUseNamespacedCommands(@TempDir Path configDir) throws Exception {
        VaultConfig.save(configDir, new VaultConfig.Settings("https://round-trip.example.com", true));

        assertTrue(VaultConfig.load(configDir).useNamespacedCommands());
    }

    @Test
    void saveDoesNotClobberUseNamespacedCommandsWhenOnlyUrlChanges(@TempDir Path configDir) throws Exception {
        // Seed a file with useNamespacedCommands already true, as if a player
        // had hand-edited it (or a Bukkit-server player had set it via a
        // previous save) — then save a settings screen's URL-only change and
        // confirm the other key survives.
        VaultConfig.save(configDir, new VaultConfig.Settings("https://old.example.com", true));

        VaultConfig.Settings current = VaultConfig.load(configDir);
        VaultConfig.save(configDir, new VaultConfig.Settings("https://new.example.com", current.useNamespacedCommands()));

        VaultConfig.Settings reloaded = VaultConfig.load(configDir);
        assertEquals("https://new.example.com", reloaded.baseUrl());
        assertTrue(reloaded.useNamespacedCommands(), "useNamespacedCommands should have survived the URL-only change");
    }

    @Test
    void saveOverwritesAnExistingFile(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("vault-config.json"), "{\"baseUrl\":\"https://original.example.com\"}");

        VaultConfig.save(configDir, new VaultConfig.Settings("https://replacement.example.com", false));

        assertEquals("https://replacement.example.com", VaultConfig.load(configDir).baseUrl());
    }

    @Test
    void saveCreatesTheModDirectoryWhenAbsent(@TempDir Path configDir) throws Exception {
        VaultConfig.save(configDir, new VaultConfig.Settings("https://fresh.example.com", false));

        assertTrue(Files.exists(configDir.resolve("mmocpg").resolve("vault-config.json")));
    }

    @Test
    void saveRejectsAnInvalidUrlAndDoesNotWriteAFile(@TempDir Path configDir) {
        assertThrows(IllegalArgumentException.class,
            () -> VaultConfig.save(configDir, new VaultConfig.Settings("not-a-url", false)));

        assertFalse(Files.exists(configDir.resolve("mmocpg").resolve("vault-config.json")),
            "an invalid URL must not reach disk");
    }

    @Test
    void saveRejectsBlankUrl(@TempDir Path configDir) {
        assertThrows(IllegalArgumentException.class,
            () -> VaultConfig.save(configDir, new VaultConfig.Settings("   ", false)));
    }
}
