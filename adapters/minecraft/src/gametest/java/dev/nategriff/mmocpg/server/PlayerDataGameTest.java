package dev.nategriff.mmocpg.server;

import com.mojang.authlib.GameProfile;
import dev.nategriff.mmocpg.StackRules;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** The entry and the inventory change it describes are saved by one write. */
public class PlayerDataGameTest {
    private static ServerPlayer newPlayer(GameTestHelper helper) {
        UUID id = UUID.randomUUID();
        return FakePlayer.get(helper.getLevel(), new GameProfile(id, "t" + id.toString().substring(0, 8)));
    }

    private static String savedFile(ServerPlayer player) throws IOException {
        CompoundTag saved = NbtIo.readCompressed(player.level().getServer()
            .getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(player.getUUID() + ".dat"),
            NbtAccounter.unlimitedHeap());
        return saved.toString();
    }

    private static PendingEntry entry(String key, ItemStack stack) {
        return new PendingEntry(key, PendingEntry.Kind.IMPORT, "player-1", "http://localhost:1", null,
            StackRules.toImportItem(stack), null);
    }

    @GameTest
    public void entryAndMissingStackAreSavedTogether(GameTestHelper helper) throws IOException {
        ServerPlayer player = newPlayer(helper);
        ItemStack coal = new ItemStack(Items.COAL, 7);
        player.getInventory().setItem(3, coal);
        player.getInventory().setItem(4, new ItemStack(Items.DIAMOND, 2));
        String key = UUID.randomUUID().toString();
        PendingEntry entry = entry(key, coal);

        helper.assertFalse(PlayerData.save(player, key), "a key that was never recorded was found");
        helper.assertTrue(savedFile(player).contains("minecraft:coal"), "the stack was not saved to begin with");

        PlayerData.setJournal(player, List.of(entry));
        player.getInventory().setItem(3, ItemStack.EMPTY);
        helper.assertTrue(PlayerData.save(player, key), "the entry is not in the saved file");
        String inventory = savedFile(player).replaceAll("fabric:attachments.*?mmocpg:journal[^\\]]*]", "");
        helper.assertTrue(inventory.contains("minecraft:diamond"), "the rest of the inventory is not in the file");
        helper.assertFalse(inventory.contains("id:\"minecraft:coal\""), "the taken stack is still in the file");
        helper.assertValueEqual(PlayerData.journal(player), List.of(entry), "entries");
        helper.succeed();
    }

    @GameTest
    public void entrySurvivesDeath(GameTestHelper helper) {
        ServerPlayer dead = helper.makeMockServerPlayerInLevel();
        PendingEntry entry = entry(UUID.randomUUID().toString(), new ItemStack(Items.COAL, 7));
        PlayerData.setJournal(dead, List.of(entry));

        ServerPlayer respawned = TestPlayers.respawn(dead);
        helper.assertTrue(respawned != dead, "the same player came back");
        helper.assertValueEqual(PlayerData.journal(respawned), List.of(entry), "entries");
        TestPlayers.leave(respawned);
        helper.succeed();
    }

    @GameTest
    public void entryIsReadBackFromTheFile(GameTestHelper helper) {
        ServerPlayer player = newPlayer(helper);
        PendingEntry entry = entry(UUID.randomUUID().toString(), new ItemStack(Items.COAL, 7));
        PlayerData.setJournal(player, List.of(entry));
        helper.assertTrue(PlayerData.save(player, entry.key()), "not saved");

        ServerPlayer joined = newPlayer(helper);
        TestPlayers.loadFile(player, joined);
        helper.assertValueEqual(PlayerData.journal(joined), List.of(entry), "entries");
        helper.succeed();
    }
}
