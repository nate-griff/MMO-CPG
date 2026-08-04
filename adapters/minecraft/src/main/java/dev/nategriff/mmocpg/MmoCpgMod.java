package dev.nategriff.mmocpg;

import dev.nategriff.mmocpg.gui.VaultScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MmoCpgMod implements ClientModInitializer {
    public static final String MOD_ID = "mmocpg";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        LOGGER.info("MMO CPG vault mod initializing");
        // Task 16 wires LinkManager's saved-token load here.
        // Task 21 wires keybind/command registration here.
        registerDebugVaultScreenCommand();
    }

    // ---------------------------------------------------------------------
    // TEMPORARY / THROWAWAY — Task 18 Step 7 manual-test hook only.
    // Registers a client-side `/mmocpgvault` command that builds a LinkManager
    // against a locally-running vault, loads any previously saved adapter
    // token, and opens VaultScreen so a human can exercise the Link and Wallet
    // tabs. Delete this method (and its call above + the imports it needs) once
    // Task 18's manual checkpoint passes; the real entry point is Task 21's
    // keybind, not this.
    // ---------------------------------------------------------------------
    private static final String DEBUG_VAULT_BASE_URL = "http://localhost:8080";

    private static void registerDebugVaultScreenCommand() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            dispatcher.register(ClientCommands.literal("mmocpgvault").executes(context -> {
                LinkManager linkManager =
                    new LinkManager(FabricLoader.getInstance().getConfigDir(), DEBUG_VAULT_BASE_URL);
                linkManager.loadSavedToken();
                LOGGER.info("[mmocpg debug] opening VaultScreen, link state = {}", linkManager.getState());
                context.getSource().sendFeedback(Component.literal(
                    "[mmocpg debug] opening vault screen (state=" + linkManager.getState() + ")"));

                // Deferred to the next client tick on purpose. ChatScreen runs
                // the command and *then* closes itself with setScreen(null), so
                // a screen opened synchronously here would be torn down again
                // before it ever drew. Minecraft.execute() would not help:
                // ReentrantBlockableEventLoop only queues when it is not already
                // on the game thread, so it would run this inline. schedule()
                // always enqueues.
                Minecraft client = Minecraft.getInstance();
                client.schedule(() -> client.setScreenAndShow(new VaultScreen(linkManager)));
                return 1;
            })));
    }
}
