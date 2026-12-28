package dev.nategriff.mmocpg;

import net.minecraft.world.item.ItemStack;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Judges the read-backs after one removal command. {@link #test} answers true
 * once there is nothing more to wait for, and {@link #outcome} then says what is
 * known. Use one per removal, on the render thread only.
 *
 * <p>A removal counts only if the slot looks as the command would leave it and
 * the player holds that much less of the item. An empty slot alone could be a
 * stack the player moved while the server ignored the command.
 */
public final class RemovalCheck implements Predicate<ItemStack> {
    public enum Outcome {
        /** The item left the inventory. It may be credited. */
        REMOVED,
        /** Nothing suggests the item was touched. */
        NOT_REMOVED,
        /** The player died or left, or the inventory changed some other way. The item may or may not be gone. */
        UNKNOWN,
        /**
         * As {@link #UNKNOWN}, but the slot was soon seen as the command would
         * leave it. Versions of the mod that could not hold an item credited it.
         */
        SLOT_ONLY
    }

    private final Predicate<ItemStack> slotMatches;
    private final LongSupplier heldNow;
    private final long heldBefore;
    private final long amount;
    private final BooleanSupplier playerHere;

    private int attempts;
    private boolean slotMatchedLate;
    private boolean slotMatchedSoon;
    private Outcome settled;

    /**
     * @param slotMatches whether the slot looks as the command would leave it
     * @param heldNow     how many of the item the player holds
     * @param heldBefore  what {@code heldNow} was before the command
     * @param amount      how many the command removes
     * @param playerHere  whether the same player is still in the world and alive
     */
    RemovalCheck(
        Predicate<ItemStack> slotMatches, LongSupplier heldNow, long heldBefore, long amount, BooleanSupplier playerHere
    ) {
        this.slotMatches = slotMatches;
        this.heldNow = heldNow;
        this.heldBefore = heldBefore;
        this.amount = amount;
        this.playerHere = playerHere;
    }

    @Override
    public boolean test(ItemStack slot) {
        attempts++;
        if (!playerHere.getAsBoolean()) {
            // A death empties the inventory too, and after leaving it no longer
            // updates, so no later read-back can tell.
            settled = Outcome.UNKNOWN;
            return true;
        }
        if (!slotMatches.test(slot)) {
            return false;
        }
        if (heldNow.getAsLong() <= heldBefore - amount) {
            settled = Outcome.REMOVED;
            return true;
        }
        if (attempts <= InventoryScanner.QUICK_CONFIRM_ATTEMPTS) {
            slotMatchedSoon = true;
        } else {
            slotMatchedLate = true;
        }
        return false;
    }

    /** Call after the last {@link #test}, in the same render-thread task. */
    public Outcome outcome() {
        if (settled != null) {
            return settled;
        }
        if (slotMatchedSoon) {
            return Outcome.SLOT_ONLY;
        }
        return slotMatchedLate || heldNow.getAsLong() < heldBefore ? Outcome.UNKNOWN : Outcome.NOT_REMOVED;
    }
}
