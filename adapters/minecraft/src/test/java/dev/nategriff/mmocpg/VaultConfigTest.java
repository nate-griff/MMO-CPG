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
}
