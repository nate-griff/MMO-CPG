package dev.nategriff.mmocpg;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MmoCpgMod implements ClientModInitializer {
    public static final String MOD_ID = "mmocpg";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    /** Phase 1 dev default: the vault backend running locally. */
    private static final String VAULT_BASE_URL = "http://localhost:8080";

    @Override
    public void onInitializeClient() {
        LOGGER.info("MMO CPG vault mod initializing");
        LinkManager linkManager = new LinkManager(FabricLoader.getInstance().getConfigDir(), VAULT_BASE_URL);
        linkManager.loadSavedToken();
        ModKeybindings.register(linkManager);
        VaultCommand.register(linkManager);
        // Started once, for the life of the process: keeps an open checkout
        // session from being swept into Locked while the player is still
        // deciding, and hands its items back if they quit without claiming.
        new CheckoutSessionKeeper(linkManager).start();
    }
}
