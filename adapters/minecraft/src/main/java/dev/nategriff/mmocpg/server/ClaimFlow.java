package dev.nategriff.mmocpg.server;

import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.VaultAddress;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.VaultApiClient.LiveItemState;
import dev.nategriff.mmocpg.VaultApiClient.SessionItem;
import dev.nategriff.mmocpg.VaultApiClient.VaultApiException;
import dev.nategriff.mmocpg.net.Protocol.Result;
import dev.nategriff.mmocpg.server.ClaimFile.ClaimRecord;
import dev.nategriff.mmocpg.server.ClaimFile.State;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Hands a checked-out session to its player, once. The vault confirms the claim
 * before anything is given, and hears afterwards what was. A claim that ends in
 * between is settled by {@link #recover}, which only reports and never gives.
 *
 * <p>The caller holds the player's action slot throughout, so recovery never sees
 * a claim whose own flow is still running.
 */
final class ClaimFlow {
    /** After this long the vault stops hearing about an open claim, and locks its items for an admin. */
    private static final long MAX_HEARTBEAT_AGE_MILLIS = TimeUnit.HOURS.toMillis(24);
    /** What one entry in a player's data can describe. A larger session goes home in part. */
    static final int MAX_ITEMS_GIVEN = 500;

    private final String vaultUrl;
    private final Function<String, VaultApiClient> clientFor;
    private final ClaimFile file;
    private final LongSupplier clock;

    /** @param clientFor makes a client that acts for a vault player */
    ClaimFlow(String vaultUrl, Function<String, VaultApiClient> clientFor, ClaimFile file, LongSupplier clock) {
        this.vaultUrl = vaultUrl;
        this.clientFor = clientFor;
        this.file = file;
        this.clock = clock;
    }

    /** What one tick gave: the entry that says so, and whether it is on disk. */
    private record Given(PendingEntry entry, boolean saved, List<String> lines, int whole) {}

    FlowResult run(InventoryPort port, String playerId, String sessionId) throws InterruptedException {
        if (file.all().stream().anyMatch(claim -> claim.sessionId().equals(sessionId))) {
            return FlowResult.of(Result.UNRESOLVED, "An earlier claim of this checkout is still being settled.");
        }
        VaultApiClient client = clientFor.apply(playerId);
        VaultApiClient.SessionResponse session;
        try {
            session = client.getSession(sessionId);
        } catch (VaultApiException e) {
            return FlowResult.refused(switch (e.statusCode) {
                case 403 -> Text.LINK_AGAIN;
                case 404 -> "The vault does not know this checkout.";
                default -> Text.NO_VAULT;
            });
        } catch (IOException | JsonParseException e) {
            return FlowResult.refused(Text.NO_VAULT);
        }
        if (session == null || !"Active".equals(session.status()) || !PendingSender.GAME_ID.equals(session.gameId())) {
            return FlowResult.refused("This checkout cannot be claimed here.");
        }
        List<SessionItem> items = usableItems(session);
        if (items.isEmpty()) {
            return FlowResult.refused("This checkout holds nothing this game knows.");
        }
        if (!port.inTick(port::canAct)) {
            return FlowResult.refused("You must be alive and in survival or adventure mode.");
        }

        ClaimRecord claim = new ClaimRecord(vaultUrl, sessionId, playerId, port.subject(), UUID.randomUUID().toString(),
            items.stream().map(item -> new LiveItemState(item.item().id(), null, item.item().quantity())).toList(),
            clock.getAsLong(), State.CLAIMING);
        if (!write(claim)) {
            return FlowResult.refused("This server cannot save claims right now.");
        }
        try {
            client.claimSession(sessionId, claim.claimId());
        } catch (VaultApiException e) {
            if (isClaimRefusal(e)) {
                file.remove(claim.claimId());
                return FlowResult.refused(e.statusCode == 409
                    ? "Another game has already claimed this checkout." : "This checkout is no longer open.");
            }
            return unanswered();
        } catch (IOException e) {
            return unanswered();
        }

        if (!port.inTick(port::canAct) || !write(claim.in(State.GIVING))) {
            return giveNothing(client, claim);
        }
        Given given = port.inTick(() -> port.canAct() ? give(port, claim, items) : null);
        if (given == null) {
            // Known for certain here, so a restart must not have to guess.
            write(claim);
            return giveNothing(client, claim);
        }
        boolean closed = given.saved() && close(client, claim.sessionId(), given.entry().states(), claim.claimId());
        if (closed) {
            forget(port, claim.claimId());
        }
        List<String> lines = new ArrayList<>(given.lines());
        if (!closed) {
            lines.add("The vault will hear about it as soon as it answers.");
        }
        Result result = given.whole() == items.size() ? Result.OK
            : given.entry().states().isEmpty() ? Result.REFUSED : Result.PARTIAL;
        return new FlowResult(result, List.copyOf(lines));
    }

    private static List<SessionItem> usableItems(VaultApiClient.SessionResponse session) {
        if (session.items() == null) {
            return List.of();
        }
        return session.items().stream()
            .filter(item -> item != null && item.item() != null && item.item().id() != null && item.item().quantity() > 0)
            .toList();
    }

    /**
     * Gives what fits and records it in the same tick, so that no save can hold one
     * without the other. If the record itself fails, this throws, and the claim is
     * left to an admin.
     */
    private static Given give(InventoryPort port, ClaimRecord claim, List<SessionItem> items) {
        List<LiveItemState> states = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        int whole = 0;
        for (SessionItem item : items) {
            String id = item.item().id();
            long quantity = item.item().quantity();
            String name = PendingSender.name(item.nativeItemId(), quantity);
            if (states.size() >= MAX_ITEMS_GIVEN) {
                lines.add(name + " went back to your vault.");
                continue;
            }
            long left;
            try {
                left = port.give(item);
            } catch (RuntimeException e) {
                // Part of it may be in the inventory, so an admin decides about this one.
                Log.LOGGER.error("could not give item {}", id, e);
                states.add(LiveItemState.unconfirmedItem(id));
                lines.add(name + " could not be given. An admin of the vault has to look at it.");
                continue;
            }
            if (left >= quantity) {
                lines.add(name + " did not fit, or this server does not have it. It went back to your vault.");
                continue;
            }
            states.add(new LiveItemState(id, null, left));
            if (left == 0) {
                whole++;
                lines.add("Received " + name + ".");
            } else {
                lines.add("Received " + (quantity - left) + " of " + name + ". The rest went back to your vault.");
            }
        }
        PendingEntry entry = new PendingEntry(claim.claimId(), PendingEntry.Kind.DELIVERY, claim.playerId(),
            claim.vaultUrl(), claim.sessionId(), null, List.copyOf(states));
        port.putPending(entry);
        return new Given(entry, saved(port, entry.key()), lines, whole);
    }

    private static boolean saved(InventoryPort port, String key) {
        try {
            return port.save(key);
        } catch (RuntimeException e) {
            Log.LOGGER.error("could not save a delivery", e);
            return false;
        }
    }

    private FlowResult giveNothing(VaultApiClient client, ClaimRecord claim) throws InterruptedException {
        if (close(client, claim.sessionId(), List.of(), claim.claimId())) {
            file.remove(claim.claimId());
        }
        return FlowResult.refused("Stopped: you must be alive and in survival or adventure mode. "
            + "Everything goes back to your vault.");
    }

    private static FlowResult unanswered() {
        return FlowResult.of(Result.UNRESOLVED,
            "The vault has not answered. Nothing was given, and everything goes back to your vault.");
    }

    private boolean write(ClaimRecord claim) {
        try {
            file.put(claim);
            return true;
        } catch (IOException e) {
            Log.LOGGER.error("could not save a claim", e);
            return false;
        }
    }

    private void forget(InventoryPort port, String claimId) {
        port.inTick(() -> {
            port.dropPending(claimId);
            return null;
        });
        file.remove(claimId);
    }

    /**
     * Whether the vault itself said that this claim did not happen. Another 404,
     * from a proxy or without a confirmation, may hide one that did.
     */
    private static boolean isClaimRefusal(VaultApiException e) {
        return e.statusCode == 409
            || e.statusCode == 404 && e.body != null && e.body.strip().equals("session not found or not active");
    }

    /** Closes a session with what was given. True if the vault's answer is final. */
    private static boolean close(VaultApiClient client, String sessionId, List<LiveItemState> states, String claimId)
            throws InterruptedException {
        try {
            client.reconcile(sessionId, states, claimId);
            return true;
        } catch (VaultApiException e) {
            boolean gone = e.statusCode == 404 && e.body != null && e.body.strip().equals("session not found");
            if (gone || e.isAbandonedSession()) {
                Log.LOGGER.warn("the vault had already given up session {}", sessionId);
                return true;
            }
            Log.LOGGER.warn("the vault did not close session {}: {}", sessionId, e.getMessage());
            return false;
        } catch (IOException e) {
            Log.LOGGER.debug("no answer about session {}", sessionId, e);
            return false;
        }
    }

    // ---- Settling claims whose flow has ended ----

    /** Settles this player's open claims. Gives nothing. Returns a line for each that is closed. */
    List<String> recover(InventoryPort port) throws InterruptedException {
        List<String> lines = new ArrayList<>();
        Set<String> known = new HashSet<>();
        for (ClaimRecord claim : claimsOf(port.subject())) {
            known.add(claim.claimId());
            Optional<List<LiveItemState>> states = statesOf(port, claim);
            if (states.isPresent()
                    && close(clientFor.apply(claim.playerId()), claim.sessionId(), states.get(), claim.claimId())) {
                forget(port, claim.claimId());
                lines.add("Settled an earlier claim with the vault.");
            }
        }
        // A delivery outlives its claim record when the player left, or the server
        // stopped, right after the vault's answer. Reporting it again changes nothing.
        for (PendingEntry entry : deliveries(port)) {
            if (known.contains(entry.key()) || !VaultAddress.sameVault(entry.vaultUrl(), vaultUrl)) {
                continue;
            }
            if (saveAgain(port, entry)
                    && close(clientFor.apply(entry.playerId()), entry.sessionId(), entry.states(), entry.key())) {
                forget(port, entry.key());
            }
        }
        return lines;
    }

    /** Settles the claims that need no player data: nothing was given for those. */
    void recoverOffline(UUID subject) throws InterruptedException {
        for (ClaimRecord claim : claimsOf(subject)) {
            if (claim.state() == State.CLAIMING
                    && close(clientFor.apply(claim.playerId()), claim.sessionId(), List.of(), claim.claimId())) {
                file.remove(claim.claimId());
            }
        }
    }

    /** What to tell the vault about an open claim, or empty if that cannot be known yet. */
    private Optional<List<LiveItemState>> statesOf(InventoryPort port, ClaimRecord claim) {
        return port.inTick(() -> {
            if (!port.isPresent()) {
                return claim.state() == State.CLAIMING ? Optional.of(List.of()) : Optional.empty();
            }
            for (PendingEntry entry : port.pending()) {
                if (entry.kind() == PendingEntry.Kind.DELIVERY && entry.key().equals(claim.claimId())) {
                    return saved(port, entry.key()) ? Optional.of(entry.states()) : Optional.empty();
                }
            }
            if (claim.state() == State.CLAIMING) {
                return Optional.of(List.of());
            }
            // The server stopped between the two. The items may be in the world, so
            // the vault locks them. The claim's own list is used, because a session
            // read leaves out items whose catalog entry has gone.
            return Optional.of(claim.items().stream()
                .map(item -> LiveItemState.unconfirmedItem(item.itemId())).toList());
        });
    }

    private static List<PendingEntry> deliveries(InventoryPort port) {
        return port.inTick(() -> port.isPresent()
            ? port.pending().stream().filter(entry -> entry.kind() == PendingEntry.Kind.DELIVERY).toList()
            : List.<PendingEntry>of());
    }

    private static boolean saveAgain(InventoryPort port, PendingEntry entry) {
        return port.inTick(() -> port.isPresent() && saved(port, entry.key()));
    }

    private List<ClaimRecord> claimsOf(UUID subject) {
        return file.all().stream()
            .filter(claim -> claim.subject().equals(subject) && VaultAddress.sameVault(claim.vaultUrl(), vaultUrl))
            .toList();
    }

    /** Everyone with an open claim. */
    Set<UUID> subjects() {
        Set<UUID> subjects = new HashSet<>();
        file.all().forEach(claim -> subjects.add(claim.subject()));
        return subjects;
    }

    /**
     * Keeps claims that may have given something from being taken for abandoned,
     * whether or not their player is here.
     */
    void heartbeat() throws InterruptedException {
        for (ClaimRecord claim : file.all()) {
            if (claim.state() != State.GIVING || !VaultAddress.sameVault(claim.vaultUrl(), vaultUrl)
                    || clock.getAsLong() - claim.createdAt() > MAX_HEARTBEAT_AGE_MILLIS) {
                continue;
            }
            try {
                clientFor.apply(claim.playerId()).heartbeat(claim.sessionId(), List.of(), claim.claimId());
            } catch (IOException e) {
                Log.LOGGER.debug("no heartbeat for session {}", claim.sessionId(), e);
            }
        }
    }
}
