package dev.nategriff.mmocpg.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerConfigTest {
    private static final String SECRET = "0f".repeat(32);

    @TempDir
    Path configDir;

    private void write(String json) throws IOException {
        Files.createDirectories(configDir.resolve("mmocpg"));
        Files.writeString(configDir.resolve("mmocpg").resolve("server.json"), json);
    }

    @Test
    void readsTheFile() throws IOException {
        write("{\"vaultUrl\":\" https://vault.example \",\"secret\":\"" + SECRET + "\"}");
        ServerConfig config = ServerConfig.load(configDir).orElseThrow();
        assertEquals(new ServerConfig("https://vault.example", SECRET, false), config);
        assertEquals("https://vault.example", config.dashboardUrl());
    }

    @Test
    void aSeparateDashboardAddressCanBeSet() throws IOException {
        write("{\"vaultUrl\":\"http://localhost:8080\",\"secret\":\"" + SECRET
            + "\",\"allowOfflineMode\":true,\"dashboardUrl\":\"https://vault.example\"}");
        ServerConfig config = ServerConfig.load(configDir).orElseThrow();
        assertEquals("https://vault.example", config.dashboardUrl());
        assertTrue(config.allowOfflineMode());
    }

    @Test
    void aMissingOrUnusableFileOffersNoVault() throws IOException {
        assertTrue(ServerConfig.load(configDir).isEmpty());
        for (String json : new String[] {
            "", "not json", "{}", "{\"vaultUrl\":\"https://vault.example\"}",
            "{\"vaultUrl\":\"vault.example\",\"secret\":\"" + SECRET + "\"}",
            "{\"vaultUrl\":\"https://vault.example\",\"secret\":\"short\"}",
        }) {
            write(json);
            assertTrue(ServerConfig.load(configDir).isEmpty(), json);
        }
    }

    @Test
    void aServerThatDoesNotCheckAccountsIsRefusedUnlessAllowed() {
        assertFalse(new ServerConfig("https://vault.example", SECRET, false).trustsIdentities(false));
        assertTrue(new ServerConfig("https://vault.example", SECRET, true).trustsIdentities(false));
        assertTrue(new ServerConfig("https://vault.example", SECRET, false).trustsIdentities(true));
    }

    @Test
    void theSecretIsNotPrinted() {
        assertFalse(new ServerConfig("https://vault.example", SECRET, false).toString().contains(SECRET));
    }
}
