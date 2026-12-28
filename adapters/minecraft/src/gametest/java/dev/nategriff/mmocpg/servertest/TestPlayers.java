package dev.nategriff.mmocpg.servertest;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueInput;

import java.io.IOException;
import java.io.UncheckedIOException;

/** Stands in for a player joining again after a restart. */
final class TestPlayers {
    private TestPlayers() {}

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
