package dev.nategriff.mmocpg;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

import java.nio.file.Path;

public class MmoCpgMod implements ClientModInitializer {
    public static final String MOD_ID = Log.MOD_ID;
    public static final Logger LOGGER = Log.LOGGER;

    @Override
    public void onInitializeClient() {
        LOGGER.info("MMO CPG vault mod initializing");
        Path configDir = FabricLoader.getInstance().getConfigDir();
        VaultConfig.Settings settings = VaultConfig.load(configDir);
        LinkManager linkManager = new LinkManager(configDir, settings.baseUrl(), settings.useNamespacedCommands());
        linkManager.loadSavedToken();
        if (VaultAddress.sendsUnencrypted(settings.baseUrl())) {
            LOGGER.warn("The vault address uses http:// to another machine, so the link token is sent unencrypted.");
        }
        // Started once, for the life of the process: keeps a claimed session
        // whose close failed open for a retry, and hands an unclaimed session's
        // items back if the player quits.
        new CheckoutSessionKeeper(linkManager).start();
        // Sends again any import or sale the vault never answered.
        PendingRequests.INSTANCE.start(linkManager);
        // Also start-once: polls the wallet and draws the balance in the corner,
        // so checking it never means opening a screen. Kept in a local variable
        // (mirroring linkManager above) rather than discarded, so issue #82 can
        // thread the same instance into VaultScreen — see WalletHud's own
        // javadoc ("Why a poll rather than per-trade updates") for why
        // VaultScreen must reuse this poller rather than run a second one.
        WalletHud walletHud = new WalletHud(linkManager);
        walletHud.start();
        // On a server that runs this mod, everything above leaves the vault to it.
        ServerGateway.start();
        ModKeybindings.register(linkManager, walletHud);
        InventoryVaultButton.register(linkManager, walletHud);
        VaultCommand.register(linkManager, walletHud);
        // Issue #47: the only way to change the vault base URL without a
        // relaunch, and deliberately reachable only from the title screen —
        // see TitleScreenVaultSettingsButton's javadoc for the design
        // decision and why the hook it uses is scoped correctly.
        TitleScreenVaultSettingsButton.register(linkManager);
    }
}
