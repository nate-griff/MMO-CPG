package dev.nategriff.mmocpg.server;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.VaultAddress;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The buys and sells this server has no final answer for, at most one for each
 * player here. A trade is on disk before it is sent, so that neither a stop nor
 * a crash can forget it and let the player do it a second time.
 */
public final class TradeFile {
    private record Saved(String vaultUrl, UUID subject, TradeFlow.Open trade) {
        private boolean isUsable() {
            return vaultUrl != null && subject != null && trade != null && trade.key() != null
                && trade.playerId() != null && trade.subcategory() != null && trade.quantity() > 0;
        }
    }

    private static final class DiskState {
        List<Saved> trades = new ArrayList<>();
    }

    private final Gson gson = new Gson();
    private final Path file;
    private final String vaultUrl;
    private Map<UUID, Saved> trades = new LinkedHashMap<>();

    /**
     * @param vaultUrl the vault this server uses now. A trade saved for another one is not its to ask about.
     * @throws IOException if an existing file cannot be read. Going on without it could repeat a trade.
     */
    public TradeFile(Path file, String vaultUrl) throws IOException {
        this.file = file;
        this.vaultUrl = vaultUrl;
        if (!Files.exists(file)) {
            return;
        }
        DiskState read;
        try {
            read = gson.fromJson(Files.readString(file), DiskState.class);
        } catch (JsonParseException e) {
            throw new IOException(file + " is damaged", e);
        }
        if (read == null || read.trades == null) {
            throw new IOException(file + " is damaged");
        }
        for (Saved saved : read.trades) {
            if (saved == null || !saved.isUsable()) {
                throw new IOException(file + " holds a damaged trade");
            }
            trades.put(saved.subject(), saved);
        }
    }

    synchronized Optional<TradeFlow.Open> get(UUID subject) {
        return Optional.ofNullable(trades.get(subject))
            .filter(saved -> VaultAddress.sameVault(saved.vaultUrl(), vaultUrl))
            .map(Saved::trade);
    }

    /** Adds or replaces this player's trade. If it throws, nothing changed. */
    synchronized void put(UUID subject, TradeFlow.Open trade) throws IOException {
        Map<UUID, Saved> next = new LinkedHashMap<>(trades);
        next.put(subject, new Saved(vaultUrl, subject, trade));
        write(next);
        trades = next;
    }

    /** Forgets this player's trade. A failure is only logged: asking about an answered trade again changes nothing. */
    synchronized void remove(UUID subject) {
        Map<UUID, Saved> next = new LinkedHashMap<>(trades);
        if (next.remove(subject) == null) {
            return;
        }
        trades = next;
        try {
            write(next);
        } catch (IOException e) {
            Log.LOGGER.warn("could not write {}", file, e);
        }
    }

    private void write(Map<UUID, Saved> next) throws IOException {
        DiskState state = new DiskState();
        state.trades.addAll(next.values());
        DurableFile.write(file, gson.toJson(state));
    }
}
