package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.VaultApiClient;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * One player's inventory and entries, as the item flows use them. Everything but
 * {@link #subject} and {@link #inTick} is called from inside {@code inTick}.
 */
public interface InventoryPort {
    UUID subject();

    /**
     * Runs {@code work} on the server thread and waits for it, however long that
     * takes. Giving up early would leave it unknown whether the work still runs.
     */
    <T> T inTick(Supplier<T> work);

    /** Whether this is still the player in the world, with their data loaded. */
    boolean isPresent();

    /** Whether the player may move items now: present, alive, and in survival or adventure mode. */
    boolean canAct();

    /** Empty for an empty slot, and for one that does not exist. */
    Optional<StackView> stackAt(int slot);

    void remove(int slot);

    /** Puts back what {@link #remove} took from this slot in the same tick. */
    void restore(StackView taken);

    /**
     * Gives as much of a session item as fits, and drops nothing on the ground.
     * Returns the quantity not given: all of it for an item or an enchantment
     * this game does not have.
     */
    long give(VaultApiClient.SessionItem item);

    /** Saves the player's file and reads it back. True if the file then holds the key. */
    boolean save(String key);

    List<PendingEntry> pending();

    void putPending(PendingEntry entry);

    void dropPending(String key);
}
