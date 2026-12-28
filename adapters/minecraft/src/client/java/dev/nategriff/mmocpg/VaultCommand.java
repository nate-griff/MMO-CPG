package dev.nategriff.mmocpg;

import dev.nategriff.mmocpg.gui.VaultScreen;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.client.Minecraft;

/**
 * Registers the client-side {@code /vault} command, the chat-typed twin of the
 * {@code V} keybind in {@link ModKeybindings}.
 */
public class VaultCommand {
    private VaultCommand() {
    }

    public static void register(LinkManager linkManager, WalletHud walletHud) {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            dispatcher.register(ClientCommands.literal("vault").executes(context -> {
                openScreen(linkManager, walletHud);
                return 1;
            })));
    }

    private static void openScreen(LinkManager linkManager, WalletHud walletHud) {
        // Deferred to the next client tick on purpose. ChatScreen runs the
        // command and *then* closes itself with setScreen(null), so a screen
        // opened synchronously here would be torn down again before it ever
        // drew. Minecraft.execute() would not help: ReentrantBlockableEventLoop
        // only queues when it is not already on the game thread, so it would run
        // this inline. schedule() always enqueues.
        Minecraft client = Minecraft.getInstance();
        client.schedule(() -> client.setScreenAndShow(new VaultScreen(linkManager, walletHud)));
    }
}
