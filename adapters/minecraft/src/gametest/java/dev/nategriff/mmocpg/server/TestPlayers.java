package dev.nategriff.mmocpg.server;

import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueInput;

import java.io.IOException;
import java.io.UncheckedIOException;

/** Stands in for a player joining again after a restart. */
final class TestPlayers {
    private TestPlayers() {}

    /** A player in the world, in survival mode, with an empty inventory. Follow with {@link #leave}. */
    static ServerPlayer join(GameTestHelper helper) {
        // The mock player is always in creative mode. The one that respawns is an ordinary one.
        ServerPlayer player = respawn(helper.makeMockServerPlayerInLevel());
        player.setGameMode(GameType.SURVIVAL);
        player.getInventory().clearContent();
        return player;
    }

    static ServerPlayer respawn(ServerPlayer player) {
        return player.level().getServer().getPlayerList().respawn(player, false, Entity.RemovalReason.KILLED);
    }

    static void leave(ServerPlayer player) {
        player.level().getServer().getPlayerList().remove(player);
    }

    /** Loads the file saved for {@code saved} into {@code joined}, as a join does. */
    static void loadFile(ServerPlayer saved, ServerPlayer joined) {
        try {
            CompoundTag tag = NbtIo.readCompressed(saved.level().getServer()
                .getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(saved.getUUID() + ".dat"),
                NbtAccounter.unlimitedHeap());
            joined.load(TagValueInput.create(ProblemReporter.DISCARDING, joined.registryAccess(), tag));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
