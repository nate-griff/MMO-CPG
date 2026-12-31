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
 * open, and a few reads. Greetings are limited too, since each one asks the
 * vault about the player. No player waits for another.
 */
public final class RequestGate {
    private static final int MAX_READS = 5;
    private static final long READ_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int MAX_HELLOS = 3;
    private static final long HELLO_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(10);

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
        private final Deque<Long> recentHellos = new ArrayDeque<>();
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
        return start(player, connection, action);
    }

    /** As {@link #begin}, for a request the server itself makes for a player, which has no id. */
    public synchronized Decision beginLocal(UUID player, boolean action) {
        return start(player, connections.computeIfAbsent(player, id -> new Connection()), action);
    }

    private Decision start(UUID player, Connection connection, boolean action) {
        if (action) {
            return acting.add(player) ? Decision.STARTED : Decision.BUSY;
        }
        if (connection.readsRunning >= MAX_READS || !take(connection.recentReads, MAX_READS, READ_WINDOW_NANOS)) {
            return Decision.TOO_FAST;
        }
        connection.readsRunning++;
        return Decision.STARTED;
    }

    /** Whether to answer this greeting. A client sends one when it joins. */
    public synchronized boolean tryHello(UUID player) {
        Connection connection = connections.computeIfAbsent(player, id -> new Connection());
        return take(connection.recentHellos, MAX_HELLOS, HELLO_WINDOW_NANOS);
    }

    /** Records one more use now, unless the window already holds {@code max}. */
    private boolean take(Deque<Long> recent, int max, long windowNanos) {
        long now = nanoClock.getAsLong();
        while (!recent.isEmpty() && now - recent.peekFirst() >= windowNanos) {
            recent.removeFirst();
        }
        if (recent.size() >= max) {
            return false;
        }
        recent.addLast(now);
        return true;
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
