package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.net.Protocol;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameType;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** An import from a real inventory, off the server thread as in play. */
public class ImportGameTest {
    private static final String PREVIEW = "/api/players/me/items/import/preview";
    private static final String IMPORT = "/api/players/me/items/import";

    private static TestVault vault() throws IOException {
        return new TestVault(Map.of(PREVIEW, "{\"results\":[{\"index\":0,\"accepted\":true}]}",
            IMPORT, "{\"imported\":[{\"id\":\"i1\"}],\"rejected\":[]}"));
    }

    static ItemStack wornSword(ServerPlayer player) {
        ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        sword.setDamageValue(561);
        sword.enchant(player.registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
            .getOrThrow(Enchantments.SHARPNESS), 3);
        return sword;
    }

    /** Runs a flow and, once it has ended, the checks, and then takes the player out of the world. */
    static void check(
        GameTestHelper helper, ServerPlayer player, TestVault vault, Flow flow, Consumer<FlowResult> checks
    ) {
        CompletableFuture<FlowResult> running = CompletableFuture.supplyAsync(() -> {
            try {
                return flow.run(new MinecraftInventory(player), vault);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        AtomicBoolean checked = new AtomicBoolean();
        helper.onEachTick(() -> {
            if (running.isDone() && checked.compareAndSet(false, true)) {
                try {
                    checks.accept(running.join());
                } finally {
                    TestPlayers.leave(player);
                    vault.close();
                }
                helper.succeed();
            }
        });
    }

    interface Flow {
        FlowResult run(InventoryPort port, TestVault vault) throws InterruptedException;
    }

    private static FlowResult importSlot(InventoryPort port, TestVault vault, SlotPick pick) throws InterruptedException {
        return new ImportFlow(vault.client(TestVault.PLAYER), TestVault.PLAYER).run(port, List.of(pick));
    }

    @GameTest(maxTicks = 200)
    public void aWornEnchantedSwordIsImported(GameTestHelper helper) throws IOException {
        ServerPlayer player = TestPlayers.join(helper);
        player.getInventory().setItem(5, wornSword(player));
        check(helper, player, vault(),
            (port, vault) -> {
                FlowResult result = importSlot(port, vault, new SlotPick(5, "minecraft:diamond_sword", 1));
                String sent = vault.received.getOrDefault(IMPORT, "");
                // 1561 less the 561 it was worn.
                boolean complete = sent.contains("\"currentDurability\":1000") && sent.contains("\"maxDurability\":1561")
                    && sent.contains("{\"id\":\"sharpness\",\"level\":3}");
                return complete ? result : FlowResult.refused("sent: " + sent);
            },
            result -> {
                helper.assertValueEqual(result.result(), Protocol.Result.OK, String.valueOf(result.lines()));
                helper.assertTrue(player.getInventory().getItem(5).isEmpty(), "the sword is still there");
                helper.assertTrue(PlayerData.journal(player).isEmpty(), "the entry is still there");
            });
    }

    @GameTest(maxTicks = 200)
    public void aNamedSwordIsLeftAlone(GameTestHelper helper) throws IOException {
        ServerPlayer player = TestPlayers.join(helper);
        ItemStack sword = wornSword(player);
        sword.set(DataComponents.CUSTOM_NAME, Component.literal("Mine"));
        player.getInventory().setItem(5, sword);
        check(helper, player, vault(),
            (port, vault) -> importSlot(port, vault, new SlotPick(5, "minecraft:diamond_sword", 1)),
            result -> {
                helper.assertValueEqual(result.result(), Protocol.Result.REFUSED, String.valueOf(result.lines()));
                helper.assertFalse(player.getInventory().getItem(5).isEmpty(), "the sword is gone");
            });
    }

    @GameTest(maxTicks = 200)
    public void aCreativePlayerCannotImport(GameTestHelper helper) throws IOException {
        ServerPlayer player = TestPlayers.join(helper);
        player.setGameMode(GameType.CREATIVE);
        player.getInventory().setItem(5, new ItemStack(Items.COAL, 7));
        check(helper, player, vault(),
            (port, vault) -> importSlot(port, vault, new SlotPick(5, "minecraft:coal", 7)),
            result -> {
                helper.assertValueEqual(result.result(), Protocol.Result.REFUSED, String.valueOf(result.lines()));
                helper.assertValueEqual(player.getInventory().getItem(5).getCount(), 7, "coal");
            });
    }

    @GameTest
    public void slotsOutsideTheInventoryAreEmpty(GameTestHelper helper) {
        ServerPlayer player = TestPlayers.join(helper);
        InventoryPort port = new MinecraftInventory(player);
        for (int slot : new int[] {-1, 999, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            helper.assertTrue(port.stackAt(slot).isEmpty(), "slot " + slot);
        }
        TestPlayers.leave(player);
        helper.assertFalse(port.isPresent(), "a player who left still counts as present");
        helper.assertFalse(port.canAct(), "a player who left can still act");
        helper.succeed();
    }
}
