package dev.nategriff.mmocpg;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

public class MmoCpgMod implements ClientModInitializer {
    public static final String MOD_ID = "mmocpg";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        LOGGER.info("MMO CPG vault mod initializing");
        Path configDir = FabricLoader.getInstance().getConfigDir();
        VaultConfig.Settings settings = VaultConfig.load(configDir);
        LinkManager linkManager = new LinkManager(configDir, settings.baseUrl(), settings.useNamespacedCommands());
        linkManager.loadSavedToken();
        ModKeybindings.register(linkManager);
        VaultCommand.register(linkManager);
        // Issue #47: the only way to change the vault base URL without a
        // relaunch, and deliberately reachable only from the title screen —
        // see TitleScreenVaultSettingsButton's javadoc for the design
        // decision and why the hook it uses is scoped correctly.
        TitleScreenVaultSettingsButton.register(linkManager);
        // Started once, for the life of the process: keeps an open checkout
        // session from being swept into Locked while the player is still
        // deciding, and hands its items back if they quit without claiming.
        new CheckoutSessionKeeper(linkManager).start();
        // Also start-once: polls the wallet and draws the balance in the corner,
        // so checking it never means opening a screen.
        new WalletHud(linkManager).start();
    }
}
