package dev.nategriff.mmocpg;

import com.google.gson.Gson;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Imports and sales whose items have left the game but whose answer from the
 * vault has not arrived (issue #104). Each is kept on disk under its request
 * key and sent again until the vault gives a final answer. The vault acts on a
 * key once, so sending again cannot pay or import twice.
 *
 * <p>An entry may only be made once the removal is saved in the world. Without
 * that, a restart could bring the item back and the entry would still import it.
 */
public final class PendingRequests {
    static final String STORAGE_FILE_NAME = "pending-requests.json";

    private static final String GAME_ID = "minecraft";
    private static final long FIRST_RESEND_SECONDS = 10;
    private static final long RESEND_INTERVAL_SECONDS = 60;

    public enum Kind { IMPORT, SELL }

    /**
     * @param playerId who the request was made for
     * @param item     what left the game; a sale uses only its id and quantity
     */
    public record Request(
        String key, Kind kind, String vaultUrl, String playerId, VaultApiClient.ImportItem item
    ) {}

    public static final PendingRequests INSTANCE = new PendingRequests(resolveStorageDir());

    private final Path storageFile;
    private final Gson gson = new Gson();
    private final Map<String, Request> waiting = new LinkedHashMap<>();
    /** Keys some thread is sending right now, which a resend leaves alone. */
    private final Set<String> sending = new HashSet<>();

    private static final class DiskState {
        List<Request> requests = new ArrayList<>();
    }

    PendingRequests(Path storageDir) {
        this.storageFile = storageDir == null ? null : storageDir.resolve(STORAGE_FILE_NAME);
        load();
    }

    private static Path resolveStorageDir() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve("mmocpg");
        } catch (Exception e) {
            // Unit tests have no game directory; they keep entries in memory.
            MmoCpgMod.LOGGER.warn("unanswered imports and sales will not survive a restart", e);
            return null;
        }
    }

    /**
     * Records a request before it is first sent, and marks it as being sent.
     * The caller follows with {@link #settle} or {@link #release}. Does network
     * I/O, so never call it on the render thread.
     *
     * <p>Nothing is kept if the vault is not known to honour request keys, if
     * the player cannot be told, or if it cannot be written to disk. Sending
     * such a request later could act twice, pay the wrong player, or not
     * happen.
     */
    public void keep(VaultApiClient client, Kind kind, VaultApiClient.ImportItem item, String key)
            throws InterruptedException {
        String playerId = client.playerId();
        if (playerId == null || !client.honoursRequestKeys()) {
            return;
        }
        synchronized (this) {
            waiting.put(key, new Request(key, kind, client.baseUrl(), playerId, item));
            sending.add(key);
            if (!persist()) {
                waiting.remove(key);
                sending.remove(key);
            }
        }
    }

    /** The vault gave a final answer. */
    public synchronized void settle(String key) {
        sending.remove(key);
        if (waiting.remove(key) != null) {
            persist();
        }
    }

    /** No final answer. Returns true if the request is kept and will be sent again. */
    public synchronized boolean release(String key) {
        sending.remove(key);
        return waiting.containsKey(key);
    }

    /** How many kept requests are not being sent right now. */
    public synchronized int waitingCount() {
        return waiting.size() - sending.size();
    }

    /** Whether a failed request can never succeed however often it is sent. */
    public static boolean isFinalRefusal(VaultApiClient.VaultApiException e) {
        return e.statusCode == 400 || e.statusCode == 409;
    }

    /** Sends every entry belonging to this vault and player, oldest first. */
    public void resend(VaultApiClient client) throws InterruptedException {
        List<Request> due = new ArrayList<>();
        synchronized (this) {
            for (Request request : waiting.values()) {
                if (!sending.contains(request.key()) && VaultAddress.sameVault(request.vaultUrl(), client.baseUrl())) {
                    due.add(request);
                }
            }
        }
        if (due.isEmpty()) {
            return;
        }
        // Asked afresh: the vault may have been replaced by an older one, which
        // would act a second time.
        String playerId = client.refreshPlayerId();
        if (playerId == null || !client.honoursRequestKeys()) {
            return;
        }
        for (Request request : due) {
            if (!playerId.equals(request.playerId())) {
                continue;
            }
            synchronized (this) {
                if (!waiting.containsKey(request.key()) || !sending.add(request.key())) {
                    continue;
                }
            }
            boolean reachable = send(client, request);
            if (!reachable) {
                return;
            }
        }
    }

    /** Returns false if the vault could not be reached or refused the link, so the rest should wait. */
    private boolean send(VaultApiClient client, Request request) throws InterruptedException {
        VaultApiClient.ImportItem item = request.item();
        boolean done = false;
        try {
            if (request.kind() == Kind.IMPORT) {
                VaultApiClient.ImportResult result = client.importItems(List.of(item), request.key());
                if (result == null) {
                    return true;
                }
                // A full vault can make room later, so that one waits.
                boolean full = result.rejected() != null
                    && result.rejected().stream().anyMatch(r -> "vault full".equals(r.reason()));
                done = !full;
                if (done && result.rejected() != null && !result.rejected().isEmpty()) {
                    MmoCpgMod.LOGGER.warn("the vault refused a waiting import of {} x{}: {}",
                        item.nativeItemId(), item.quantity(), result.rejected().get(0).reason());
                } else if (done) {
                    MmoCpgMod.LOGGER.info("sent a waiting import of {} x{}", item.nativeItemId(), item.quantity());
                }
            } else {
                client.sellDirectItem(GAME_ID, item.nativeItemId(), item.quantity(), request.key());
                done = true;
                MmoCpgMod.LOGGER.info("sent a waiting sale of {} x{}", item.nativeItemId(), item.quantity());
            }
            return true;
        } catch (VaultApiClient.VaultApiException e) {
            done = isFinalRefusal(e);
            if (done) {
                MmoCpgMod.LOGGER.warn("the vault refused a waiting request for {} x{}: {}",
                    item.nativeItemId(), item.quantity(), e.getMessage());
            }
            // One request the vault cannot handle must not hold up the rest.
            return e.statusCode != 401;
        } catch (IOException e) {
            return false;
        } catch (RuntimeException e) {
            MmoCpgMod.LOGGER.warn("a waiting request got an unreadable answer", e);
            return true;
        } finally {
            if (done) {
                settle(request.key());
            } else {
                release(request.key());
            }
        }
    }

    /** Resends in the background for the life of the game, while linked. */
    public void start(LinkManager linkManager) {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mmocpg-resend");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(() -> {
            if (ServerGateway.active() || linkManager.getState() != LinkManager.State.LINKED) {
                return;
            }
            try {
                VaultApiClient client = linkManager.buildClient();
                // Learned ahead of need, so an entry made while the vault is
                // down still records whose it is.
                client.playerId();
                resend(client);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                MmoCpgMod.LOGGER.warn("could not resend waiting requests", e);
            }
        }, FIRST_RESEND_SECONDS, RESEND_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private synchronized void load() {
        if (storageFile == null || !Files.exists(storageFile)) {
            return;
        }
        try {
            DiskState state = gson.fromJson(Files.readString(storageFile), DiskState.class);
            if (state == null || state.requests == null) {
                return;
            }
            for (Request r : state.requests) {
                if (r != null && r.key() != null && r.kind() != null && r.vaultUrl() != null
                        && r.playerId() != null && r.item() != null && r.item().nativeItemId() != null) {
                    waiting.put(r.key(), r);
                }
            }
        } catch (Exception e) {
            // Set the file aside so the next write does not destroy it.
            MmoCpgMod.LOGGER.warn("could not read " + storageFile + "; keeping a copy beside it", e);
            try {
                Files.move(storageFile, storageFile.resolveSibling(STORAGE_FILE_NAME + ".unreadable"),
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveFailure) {
                MmoCpgMod.LOGGER.warn("could not keep the unreadable file", moveFailure);
            }
        }
    }

    private boolean persist() {
        if (storageFile == null) {
            return false;
        }
        DiskState state = new DiskState();
        state.requests.addAll(waiting.values());
        try {
            Files.createDirectories(storageFile.getParent());
            Path tmp = storageFile.resolveSibling(STORAGE_FILE_NAME + ".tmp");
            Files.writeString(tmp, gson.toJson(state));
            Files.move(tmp, storageFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException e) {
            MmoCpgMod.LOGGER.warn("could not save " + storageFile + "; waiting requests will not survive a restart", e);
            return false;
        }
    }
}
