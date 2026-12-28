package dev.nategriff.mmocpg;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One stack of 5 is removed from a player who holds 8 in all. The slot is a flag, as only its match matters. */
class RemovalCheckTest {
    private boolean slotMatches;
    private long held = 8;
    private boolean playerHere = true;
    private final RemovalCheck check = new RemovalCheck(slot -> slotMatches, () -> held, 8, 5, () -> playerHere);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private boolean readBack() {
        return check.test(ItemStack.EMPTY);
    }

    @Test
    void anEmptiedSlotAndASmallerTotalConfirmAtOnce() {
        slotMatches = true;
        held = 3;
        assertTrue(readBack());
        assertEquals(RemovalCheck.Outcome.REMOVED, check.outcome());
    }

    @Test
    void aLateRemovalStillConfirms() {
        for (int i = 0; i < InventoryScanner.QUICK_CONFIRM_ATTEMPTS + 1; i++) {
            assertFalse(readBack());
        }
        slotMatches = true;
        held = 3;
        assertTrue(readBack());
        assertEquals(RemovalCheck.Outcome.REMOVED, check.outcome());
    }

    @Test
    void anEmptiedSlotWithTheSameTotalIsNotTakenAtItsWord() {
        slotMatches = true;
        for (int i = 0; i < InventoryScanner.CONFIRM_MAX_ATTEMPTS; i++) {
            assertFalse(readBack(), "attempt " + (i + 1));
        }
        assertEquals(RemovalCheck.Outcome.SLOT_ONLY, check.outcome());
    }

    @Test
    void aSlotEmptiedOnlyLateIsUnknown() {
        for (int i = 0; i < InventoryScanner.QUICK_CONFIRM_ATTEMPTS; i++) {
            assertFalse(readBack());
        }
        slotMatches = true;
        assertFalse(readBack());
        assertEquals(RemovalCheck.Outcome.UNKNOWN, check.outcome());
    }

    @Test
    void anUntouchedStackIsNotRemoved() {
        assertFalse(readBack());
        assertEquals(RemovalCheck.Outcome.NOT_REMOVED, check.outcome());
    }

    @Test
    void aSmallerTotalWithAnotherStackInTheSlotIsUnknown() {
        held = 3;
        assertFalse(readBack());
        assertEquals(RemovalCheck.Outcome.UNKNOWN, check.outcome());
    }

    @Test
    void dyingOrLeavingEndsTheWaitWithoutAnAnswer() {
        slotMatches = true;
        held = 0;
        playerHere = false;
        assertTrue(readBack(), "no later read-back can tell, so there is nothing to wait for");
        assertEquals(RemovalCheck.Outcome.UNKNOWN, check.outcome());
    }
}
