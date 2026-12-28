package dev.nategriff.mmocpg.net;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Decides whether a player's request may start. Each player has one action at a
 * time, shared with the background work that settles what an earlier action left
 * open, and a few reads. No player waits for another.
 */
public final class RequestGate {
    private static final int MAX_READS = 5;
    private static final long READ_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(1);

    public enum Decision {
        STARTED,
        /** Seen before. Whoever sent it is still owed the first answer, so this one gets none. */
        REPEATED,
        /** Another action of this player is running. */
        BUSY,
        TOO_FAST
    }

    private static final class Connection {
        private int lastRequestId;
        private int readsRunning;
        private final Deque<Long> recentReads = new ArrayDeque<>();
    }

    private final LongSupplier nanoClock;
    private final Map<UUID, Connection> connections = new HashMap<>();
    /** Kept across a disconnect: a flow that is still running owns its player's items. */
    private final Set<UUID> acting = new HashSet<>();

    public RequestGate() {
        this(System::nanoTime);
    }

    RequestGate(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /** If the answer is {@link Decision#STARTED}, follow with {@link #end}. */
    public synchronized Decision begin(UUID player, int requestId, boolean action) {
        Connection connection = connections.computeIfAbsent(player, id -> new Connection());
        // Ids only go up on one connection, so the last one is all there is to remember.
        if (requestId <= connection.lastRequestId) {
            return Decision.REPEATED;
        }
        connection.lastRequestId = requestId;
        if (action) {
            return acting.add(player) ? Decision.STARTED : Decision.BUSY;
        }
        long now = nanoClock.getAsLong();
        while (!connection.recentReads.isEmpty() && now - connection.recentReads.peekFirst() >= READ_WINDOW_NANOS) {
            connection.recentReads.removeFirst();
        }
        if (connection.recentReads.size() >= MAX_READS || connection.readsRunning >= MAX_READS) {
            return Decision.TOO_FAST;
        }
        connection.recentReads.addLast(now);
        connection.readsRunning++;
        return Decision.STARTED;
    }

    public boolean tryBegin(UUID player, int requestId, boolean action) {
        return begin(player, requestId, action) == Decision.STARTED;
    }

    /** Takes the player's action slot for recovery or a resend. Follow a true with {@code end(player, true)}. */
    public synchronized boolean tryBeginBackground(UUID player) {
        return acting.add(player);
    }

    public synchronized void end(UUID player, boolean action) {
        if (action) {
            acting.remove(player);
            return;
        }
        Connection connection = connections.get(player);
        if (connection != null && connection.readsRunning > 0) {
            connection.readsRunning--;
        }
    }

    /** The player left. A running action keeps its slot until {@link #end}. */
    public synchronized void disconnected(UUID player) {
        connections.remove(player);
    }
}
