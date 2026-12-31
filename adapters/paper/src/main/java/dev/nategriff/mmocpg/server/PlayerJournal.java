package dev.nategriff.mmocpg.server;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.Log;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * The entries kept in a player's own data. One write saves them with the
 * inventory, so the file never holds a taken stack without its entry, or a given
 * item without its record. Use it on the server thread only.
 */
final class PlayerJournal {
    private static final Gson GSON = new Gson();
    /** Where the player files are under the world, in the current and the older layout. */
    private static final List<String> PLAYER_DATA_DIRS = List.of("players/data", "playerdata");

    private final NamespacedKey key;

    PlayerJournal(Plugin plugin) {
        this.key = new NamespacedKey(plugin, "journal");
    }

    List<PendingEntry> read(Player player) {
        List<PendingEntry> entries = new ArrayList<>();
        for (String json : player.getPersistentDataContainer()
                .getOrDefault(key, PersistentDataType.LIST.strings(), List.of())) {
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

    void write(Player player, List<PendingEntry> entries) {
        if (entries.isEmpty()) {
            player.getPersistentDataContainer().remove(key);
            return;
        }
        player.getPersistentDataContainer()
            .set(key, PersistentDataType.LIST.strings(), entries.stream().map(GSON::toJson).toList());
    }

    /**
     * Saves the player now and reads the file back. True only if the entry is in it:
     * the server logs a failed save and goes on, so the call alone says nothing.
     */
    boolean save(Player player, String mustContainKey) {
        player.saveData();
        // The key is new to this entry, and its JSON is stored as written, so it can
        // be looked for without reading the file's structure.
        String wanted = "\"key\":" + GSON.toJson(mustContainKey);
        for (Path file : playerFiles(player)) {
            try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
                if (new String(in.readAllBytes(), StandardCharsets.ISO_8859_1).contains(wanted)) {
                    return true;
                }
            } catch (IOException e) {
                Log.LOGGER.error("could not read back the saved data of {}", player.getUniqueId(), e);
            }
        }
        Log.LOGGER.error("the saved data of {} does not show the entry just written, so nothing was moved. "
            + "Is player data saving switched off?", player.getUniqueId());
        return false;
    }

    /** The player's data file, wherever this server version keeps it under its worlds. */
    private static List<Path> playerFiles(Player player) {
        String name = player.getUniqueId() + ".dat";
        Path container = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        List<Path> found = new ArrayList<>();
        World world = Bukkit.getWorlds().get(0);
        Path dir = world.getWorldFolder().toPath().toAbsolutePath().normalize();
        while (dir != null && !dir.equals(container)) {
            for (String data : PLAYER_DATA_DIRS) {
                Path file = dir.resolve(data).resolve(name);
                if (Files.isRegularFile(file)) {
                    found.add(file);
                }
            }
            dir = dir.getParent();
        }
        return found;
    }
}
