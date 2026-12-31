package dev.nategriff.mmocpg.server;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * What {@link VaultService} needs from the game server it runs on.
 *
 * @param <C> one player's connection. A new join gets another.
 */
interface GameHost<C> {
    UUID id(C connection);

    /** The name the link page shows the player. */
    String name(C connection);

    /** The inventory and entries of the player on this connection. */
    InventoryPort inventory(C connection);

    String serverName();

    /** Whether the server itself checks that players are who they say they are. */
    boolean checksAccounts();

    /** Runs work on the server thread. */
    Executor serverThread();

    /**
     * The players online who are in {@code claiming}, or whose data still holds an
     * entry. Called on the server thread.
     */
    List<C> withOpenWork(Set<UUID> claiming);

    /**
     * Sends one of the {@code Payloads} records, from any thread. A player who has
     * gone, or whose client does not take it, gets nothing.
     */
    void send(C connection, Record message);
}
