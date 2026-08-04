package dev.nategriff.mmocpg;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Collectors;

public class MmoCpgMod implements ClientModInitializer {
    public static final String MOD_ID = "mmocpg";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        LOGGER.info("MMO CPG vault mod initializing");
        // Task 16 wires LinkManager's saved-token load here.
        // Task 21 wires keybind/command registration here.
        registerDebugScanCommand();
    }

    // ---------------------------------------------------------------------
    // TEMPORARY / THROWAWAY — Task 17 Step 4 manual-test hook only.
    // Registers a client-side `/mmocpgscan` command that dumps what
    // InventoryScanner.scanForImport() produces to the game log so a human
    // can eyeball it. Delete this method (and its call above + the imports
    // it needs) once Task 17's manual checkpoint passes; the real UI entry
    // point is Task 19/21's job, not this.
    // ---------------------------------------------------------------------
    private static void registerDebugScanCommand() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            dispatcher.register(ClientCommands.literal("mmocpgscan").executes(context -> {
                LocalPlayer player = context.getSource().getPlayer();
                if (player == null) {
                    context.getSource().sendError(Component.literal("[mmocpg debug] no client player"));
                    return 0;
                }
                List<InventoryScanner.ScannedStack> items = InventoryScanner.scanForImport(player);
                LOGGER.info("[mmocpg debug] scanForImport found {} non-empty stack(s)", items.size());
                for (InventoryScanner.ScannedStack scanned : items) {
                    VaultApiClient.ImportItem item = scanned.item();
                    String enchants = item.enchantments().isEmpty()
                        ? "(none)"
                        : item.enchantments().stream()
                            .map(e -> e.id() + "=" + e.level())
                            .collect(Collectors.joining(", "));
                    LOGGER.info(
                        "[mmocpg debug]   slot={} nativeItemId={} quantity={} durability={}/{} enchantments=[{}]",
                        scanned.slotIndex(), item.nativeItemId(), item.quantity(),
                        item.currentDurability(), item.maxDurability(), enchants);
                }
                context.getSource().sendFeedback(Component.literal(
                    "[mmocpg debug] scanned " + items.size() + " stack(s) — see the game log for details"));
                return 1;
            })));
    }
}
