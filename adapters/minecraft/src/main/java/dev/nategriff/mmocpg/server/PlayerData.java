package dev.nategriff.mmocpg.server;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.mojang.serialization.Codec;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.mixin.PlayerListAccessor;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The entries kept in a player's own data. One write saves them with the
 * inventory, so the file never holds a taken stack without its entry, or a given
 * item without its record. Use it on the server thread only.
 */
public final class PlayerData {
    private static final Gson GSON = new Gson();

    /** One JSON text for each entry. */
    private static final AttachmentType<List<String>> JOURNAL = AttachmentRegistry.create(
        Identifier.fromNamespaceAndPath(Log.MOD_ID, "journal"),
        builder -> builder.persistent(Codec.STRING.listOf()).copyOnDeath());

    private PlayerData() {}

    /** Registers the attachment. Without this, a player loaded first would lose the entries. */
    public static void init() {
        // Loading the class is what registers it.
    }

    public static List<PendingEntry> journal(ServerPlayer player) {
        return parse(player.getAttachedOrElse(JOURNAL, List.of()));
    }

    public static void setJournal(ServerPlayer player, List<PendingEntry> entries) {
        if (entries.isEmpty()) {
            player.removeAttached(JOURNAL);
            return;
        }
        player.setAttached(JOURNAL, entries.stream().map(GSON::toJson).toList());
    }

    /** Saves this player's file and reads it back. True if the file then holds the key. */
    public static boolean save(ServerPlayer player, String mustContainKey) {
        ((PlayerListAccessor) player.level().getServer().getPlayerList()).mmocpg$playerIo().save(player);
        try {
            return parse(savedJournal(player)).stream().anyMatch(entry -> mustContainKey.equals(entry.key()));
        } catch (IOException | RuntimeException e) {
            Log.LOGGER.error("could not read back the saved data of {}", player.getUUID(), e);
            return false;
        }
    }

    private static List<String> savedJournal(ServerPlayer player) throws IOException {
        Path file = player.level().getServer().getWorldPath(LevelResource.PLAYER_DATA_DIR)
            .resolve(player.getUUID() + ".dat");
        CompoundTag saved = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
        ListTag journal = saved.getCompoundOrEmpty(AttachmentTarget.NBT_ATTACHMENT_KEY)
            .getListOrEmpty(JOURNAL.identifier().toString());
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < journal.size(); i++) {
            journal.getString(i).ifPresent(entries::add);
        }
        return entries;
    }

    private static List<PendingEntry> parse(List<String> journal) {
        List<PendingEntry> entries = new ArrayList<>();
        for (String json : journal) {
            try {
                PendingEntry entry = GSON.fromJson(json, PendingEntry.class);
                if (entry != null && entry.isUsable()) {
                    entries.add(entry);
                    continue;
                }
            } catch (JsonParseException e) {
                Log.LOGGER.debug("unreadable entry", e);
            }
            Log.LOGGER.warn("skipped an unreadable entry in a player's data");
        }
        return entries;
    }
}
