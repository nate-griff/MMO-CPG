package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.VaultApiClient.CanonicalItem;
import dev.nategriff.mmocpg.VaultApiClient.SessionItem;
import dev.nategriff.mmocpg.net.Protocol;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Session items arriving in a real inventory. */
public class GiveGameTest {
    private static SessionItem item(String nativeItemId, long quantity, Double durability, String... tags) {
        return new SessionItem(new CanonicalItem("i1", "Weapon", "Sword", 3, "Diamond", List.of(tags), quantity, "CheckedOut"),
            nativeItemId, durability);
    }

    private static void fill(ServerPlayer player, ItemStack with) {
        for (int slot = 0; slot < Inventory.INVENTORY_SIZE; slot++) {
            player.getInventory().setItem(slot, with.copy());
        }
    }

    private static void assertNothingDropped(GameTestHelper helper, ServerPlayer player) {
        helper.assertTrue(player.level().getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(8)).isEmpty(),
            "something was dropped");
    }

    @GameTest
    public void aHalfWornEnchantedSwordArrivesAsItWas(GameTestHelper helper) {
        ServerPlayer player = TestPlayers.join(helper);
        InventoryPort port = new MinecraftInventory(player);
        helper.assertValueEqual(port.give(item("minecraft:diamond_sword", 1, 0.5, "enchant:sharpness:3")), 0L, "left over");

        StackView sword = port.stackAt(0).orElseThrow();
        helper.assertValueEqual(sword.nativeItemId(), "minecraft:diamond_sword", "item");
        // Half of 1561, rounded as the client's give command does.
        helper.assertValueEqual(sword.item().currentDurability(), 781L, "durability");
        helper.assertValueEqual(sword.item().enchantments().toString(),
            "[EnchantmentReport[id=sharpness, level=3]]", "enchantments");
        helper.assertTrue(sword.dataKept(), "the vault could not take it back");
        TestPlayers.leave(player);
        helper.succeed();
    }

    @GameTest
    public void aFullInventoryGetsNothing(GameTestHelper helper) {
        ServerPlayer player = TestPlayers.join(helper);
        fill(player, new ItemStack(Items.DIRT, 64));
        InventoryPort port = new MinecraftInventory(player);
        helper.assertValueEqual(port.give(item("minecraft:diamond_sword", 1, 0.5)), 1L, "left over");
        helper.assertValueEqual(port.give(item("minecraft:dirt", 5, null)), 5L, "left over");
        helper.assertTrue(player.getOffhandItem().isEmpty(), "it went to the offhand");
        assertNothingDropped(helper, player);
        TestPlayers.leave(player);
        helper.succeed();
    }

    @GameTest
    public void aStackFillsTheRoomThereIs(GameTestHelper helper) {
        ServerPlayer player = TestPlayers.join(helper);
        fill(player, new ItemStack(Items.DIRT, 64));
        player.getInventory().setItem(7, new ItemStack(Items.COAL, 60));
        player.getInventory().setItem(8, ItemStack.EMPTY);
        InventoryPort port = new MinecraftInventory(player);
        helper.assertValueEqual(port.give(item("minecraft:coal", 100, null)), 32L, "left over");
        helper.assertValueEqual(player.getInventory().getItem(7).getCount(), 64, "topped up");
        helper.assertValueEqual(player.getInventory().getItem(8).getCount(), 64, "new stack");
        assertNothingDropped(helper, player);
        TestPlayers.leave(player);
        helper.succeed();
    }

    @GameTest
    public void whatThisGameLacksStaysInTheVault(GameTestHelper helper) {
        ServerPlayer player = TestPlayers.join(helper);
        InventoryPort port = new MinecraftInventory(player);
        helper.assertValueEqual(port.give(item("minecraft:no_such_item", 3, null)), 3L, "unknown item");
        helper.assertValueEqual(port.give(item("not an id", 3, null)), 3L, "malformed item");
        helper.assertValueEqual(port.give(item("minecraft:air", 3, null)), 3L, "air");
        helper.assertValueEqual(port.give(item("minecraft:diamond_sword", 1, 1.0, "enchant:no_such:1")), 1L, "enchantment");
        helper.assertTrue(player.getInventory().isEmpty(), "something was given");
        TestPlayers.leave(player);
        helper.succeed();
    }

    @GameTest(maxTicks = 200)
    public void aSessionIsClaimedAndReported(GameTestHelper helper) throws IOException {
        ServerPlayer player = TestPlayers.join(helper);
        Path claims = Files.createTempDirectory("mmocpg-claims").resolve("claims.json");
        TestVault vault = new TestVault(Map.of(
            "/api/sessions/s1", "{\"id\":\"s1\",\"gameId\":\"minecraft\",\"status\":\"Active\",\"items\":[{\"item\":"
                + "{\"id\":\"i1\",\"quantity\":1,\"tags\":[\"enchant:sharpness:3\"]},"
                + "\"nativeItemId\":\"minecraft:diamond_sword\",\"durabilityFraction\":0.5}]}",
            "/api/sessions/s1/claim", "{\"claimed\":true}",
            "/api/sessions/s1/reconcile", "{}"));
        ImportGameTest.check(helper, player, vault,
            (port, v) -> {
                ClaimFile file;
                try {
                    file = new ClaimFile(claims);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                FlowResult result = new ClaimFlow(v.url(), v::client, file, System::currentTimeMillis)
                    .run(port, TestVault.PLAYER, "s1");
                boolean reported = v.received.getOrDefault("/api/sessions/s1/reconcile", "")
                    .contains("{\"itemId\":\"i1\",\"quantity\":0}");
                return reported && file.all().isEmpty() ? result : FlowResult.refused("not reported or not closed");
            },
            result -> {
                helper.assertValueEqual(result.result(), Protocol.Result.OK, String.valueOf(result.lines()));
                helper.assertValueEqual(new MinecraftInventory(player).stackAt(0).orElseThrow().item().currentDurability(),
                    781L, "durability");
                helper.assertTrue(PlayerData.journal(player).isEmpty(), "the record is still there");
            });
    }
}
