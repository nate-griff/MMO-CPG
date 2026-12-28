package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.LinkManager;
import dev.nategriff.mmocpg.VaultConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers {@link VaultUrlSettingsScreen#applyBaseUrlChange}, the testable core
 * of the issue #47 Save button — validation, the {@link VaultConfig#save}
 * write, and the save-then-{@link LinkManager#setBaseUrl} sequencing (which
 * is what actually triggers {@code unlink()} on a real URL change). No live
 * game is needed: this drives the package-private seam directly with a real
 * {@link LinkManager} built against a {@code @TempDir}, the same concession
 * {@code CheckoutTabTest}/{@code ShopTabTest} take for their own package-
 * private seams. What cannot be covered this way — the {@code EditBox}/
 * {@code Button} wiring in {@link VaultUrlSettingsScreen#init} and the
 * title-screen hook in {@code TitleScreenVaultSettingsButton} — needs a
 * running game and is exercised only by hand.
 */
class VaultUrlSettingsScreenTest {

    @Test
    void rejectsAnInvalidUrlWithoutTouchingLinkManagerOrDisk(@TempDir Path configDir) {
        LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");

        VaultUrlSettingsScreen.SaveResult result =
            VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, "not-a-url");

        assertFalse(result.success());
        assertEquals("http://localhost:8080", linkManager.baseUrl(), "an invalid URL must not reach LinkManager");
        assertFalse(Files.exists(configDir.resolve("mmocpg").resolve("vault-config.json")),
            "an invalid URL must not reach disk");
    }

    @Test
    void rejectsABlankUrl(@TempDir Path configDir) {
        LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");

        VaultUrlSettingsScreen.SaveResult result =
            VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, "   ");

        assertFalse(result.success());
    }

    @Test
    void rejectsANullUrl(@TempDir Path configDir) {
        LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");

        VaultUrlSettingsScreen.SaveResult result =
            VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, null);

        assertFalse(result.success());
    }

    @Test
    void trimsWhitespaceBeforeValidatingAndSaving(@TempDir Path configDir) {
        LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");

        VaultUrlSettingsScreen.SaveResult result =
            VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, "  https://vault.example.com  ");

        assertTrue(result.success());
        assertEquals("https://vault.example.com", linkManager.baseUrl());
        assertEquals("https://vault.example.com", VaultConfig.load(configDir).baseUrl());
    }

    @Test
    void onSuccessSavesToDiskAndUpdatesLinkManagerToTheSameValue(@TempDir Path configDir) {
        LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");

        VaultUrlSettingsScreen.SaveResult result =
            VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, "https://new-vault.example.com");

        assertTrue(result.success());
        assertEquals("https://new-vault.example.com", linkManager.baseUrl());
        assertEquals("https://new-vault.example.com", VaultConfig.load(configDir).baseUrl());
    }

    @Test
    void doesNotClobberUseNamespacedCommandsWhenOnlyTheUrlChanges(@TempDir Path configDir) {
        LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080", true);

        VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, "https://new-vault.example.com");

        assertTrue(VaultConfig.load(configDir).useNamespacedCommands(),
            "useNamespacedCommands should have been carried through from the live LinkManager, not defaulted");
    }

    @Test
    void aRealUrlChangeUnlinksTheOldToken(@TempDir Path configDir) throws Exception {
        LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");
        linkManager.saveToken("old-vault-token");
        assertEquals(LinkManager.State.LINKED, linkManager.getState());

        VaultUrlSettingsScreen.SaveResult result =
            VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, "https://a-different-vault.example.com");

        assertTrue(result.success());
        assertEquals(LinkManager.State.NOT_LINKED, linkManager.getState());
        assertTrue(result.message().toLowerCase().contains("cleared"),
            "the confirmation should mention the old link was cleared: " + result.message());
    }

    @Test
    void savingTheSameUrlDoesNotUnlink(@TempDir Path configDir) throws Exception {
        LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");
        linkManager.saveToken("still-good-token");
        assertEquals(LinkManager.State.LINKED, linkManager.getState());

        VaultUrlSettingsScreen.SaveResult result =
            VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, "http://localhost:8080");

        assertTrue(result.success());
        assertEquals(LinkManager.State.LINKED, linkManager.getState(),
            "re-saving the same URL should not clear an existing, still-valid link");
    }

    @Test
    void anIoFailureIsReportedAsAFailureNotAThrow(@TempDir Path configDir) throws Exception {
        // Make the mmocpg subdirectory a file instead of a directory, so
        // VaultConfig.save's Files.createDirectories(...) call fails.
        Files.writeString(configDir.resolve("mmocpg"), "not a directory");
        LinkManager linkManager = new LinkManager(configDir.resolve("elsewhere"), "http://localhost:8080");

        VaultUrlSettingsScreen.SaveResult result =
            VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, "https://vault.example.com");

        assertFalse(result.success());
        assertEquals("http://localhost:8080", linkManager.baseUrl(),
            "LinkManager must not be updated when the save itself failed");
    }

    @Test
    void savingAPlainHttpAddressOnAnotherMachineWarns(@TempDir Path configDir) {
        for (String url : new String[] {"http://vault.example.com", "http://192.168.1.20:8080", "http://127.example.com"}) {
            LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");

            VaultUrlSettingsScreen.SaveResult result =
                VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, url);

            assertTrue(result.success(), url);
            assertTrue(result.message().contains("unencrypted"), url + ": " + result.message());
        }
    }

    @Test
    void httpsAndThisMachineDoNotWarn(@TempDir Path configDir) {
        for (String url : new String[] {"https://vault.example.com", "http://localhost:9000",
                "http://127.0.0.1:8080", "http://[::1]:8080"}) {
            LinkManager linkManager = new LinkManager(configDir, "http://localhost:8080");

            VaultUrlSettingsScreen.SaveResult result =
                VaultUrlSettingsScreen.applyBaseUrlChange(configDir, linkManager, url);

            assertTrue(result.success(), url);
            assertFalse(result.message().contains("unencrypted"), url + ": " + result.message());
        }
    }
}
