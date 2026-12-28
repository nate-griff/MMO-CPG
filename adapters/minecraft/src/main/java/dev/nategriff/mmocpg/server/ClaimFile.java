package dev.nategriff.mmocpg.server;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.VaultApiClient;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The claims this server has started and not yet closed. Each change is on disk
 * before the call returns, because what a claim may do next depends on what a
 * restart would find.
 */
public final class ClaimFile {
    public enum State {
        /** Nothing has been given. */
        CLAIMING,
        /** Items may have been given. The player's data says which. */
        GIVING
    }

    /**
     * @param items     every item of the session, with the quantity it had
     * @param createdAt in milliseconds since 1970
     */
    public record ClaimRecord(
        String vaultUrl, String sessionId, String playerId, UUID subject, String claimId,
        List<VaultApiClient.LiveItemState> items, long createdAt, State state
    ) {
        ClaimRecord in(State next) {
            return new ClaimRecord(vaultUrl, sessionId, playerId, subject, claimId, items, createdAt, next);
        }

        private boolean isUsable() {
            return vaultUrl != null && sessionId != null && playerId != null && subject != null && claimId != null
                && items != null && state != null;
        }
    }

    private static final class DiskState {
        List<ClaimRecord> claims = new ArrayList<>();
    }

    private final Gson gson = new Gson();
    private final Path file;
    private Map<String, ClaimRecord> claims = new LinkedHashMap<>();

    /** @throws IOException if an existing file cannot be read. Going on without it could settle a claim wrongly. */
    public ClaimFile(Path file) throws IOException {
        this.file = file;
        if (!Files.exists(file)) {
            return;
        }
        DiskState read;
        try {
            read = gson.fromJson(Files.readString(file), DiskState.class);
        } catch (JsonParseException e) {
            throw new IOException(file + " is damaged", e);
        }
        if (read == null || read.claims == null) {
            throw new IOException(file + " is damaged");
        }
        for (ClaimRecord claim : read.claims) {
            if (claim == null || !claim.isUsable()) {
                throw new IOException(file + " holds a damaged claim");
            }
            claims.put(claim.claimId(), claim);
        }
    }

    /** Adds or replaces a claim. If it throws, the claim counts as unchanged. */
    public synchronized void put(ClaimRecord claim) throws IOException {
        Map<String, ClaimRecord> next = new LinkedHashMap<>(claims);
        next.put(claim.claimId(), claim);
        write(next);
        claims = next;
    }

    /** Forgets a claim. A failure is only logged: settling a closed claim again changes nothing. */
    public synchronized void remove(String claimId) {
        Map<String, ClaimRecord> next = new LinkedHashMap<>(claims);
        if (next.remove(claimId) == null) {
            return;
        }
        claims = next;
        try {
            write(next);
        } catch (IOException e) {
            Log.LOGGER.warn("could not write {}", file, e);
        }
    }

    public synchronized List<ClaimRecord> all() {
        return List.copyOf(claims.values());
    }

    private void write(Map<String, ClaimRecord> next) throws IOException {
        DiskState state = new DiskState();
        state.claims.addAll(next.values());
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer bytes = ByteBuffer.wrap(gson.toJson(state).getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) {
                out.write(bytes);
            }
            out.force(true);
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        // The move itself also has to reach the disk. Windows cannot open a directory, and does without.
        try (FileChannel directory = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            directory.force(true);
        } catch (IOException e) {
            Log.LOGGER.debug("could not sync {}", file.getParent(), e);
        }
    }
}
