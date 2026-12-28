package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.RemovalCheck;
import dev.nategriff.mmocpg.VaultApiClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HeldRemovalsTest {
    private static final VaultApiClient.ImportItem COAL =
        new VaultApiClient.ImportItem("minecraft:coal", 5, null, null, List.of());

    private final List<VaultApiClient.ImportItem> asked = new ArrayList<>();
    private final List<Boolean> answers = new ArrayList<>();

    @BeforeEach
    void clearNotes() {
        HeldRemovals.takeUnseen();
    }

    private HeldRemovals answering(HeldRemovals.HoldCall call) {
        return new HeldRemovals(item -> {
            asked.add(item);
            return call.hold(item);
        }, Runnable::run, Runnable::run);
    }

    private static VaultApiClient.HoldResult heldOne() {
        List<VaultApiClient.CanonicalItem> held = new ArrayList<>();
        held.add(null);
        return new VaultApiClient.HoldResult(held, List.of());
    }

    private static VaultApiClient.HoldResult tooOld() throws IOException {
        throw new VaultApiClient.VaultApiException(404, "404 page not found");
    }

    @Test
    void aClearOutcomeNeverAsksTheVaultToHoldAnything() {
        HeldRemovals held = answering(item -> heldOne());
        held.settle(RemovalCheck.Outcome.REMOVED, COAL, answers::add);
        held.settle(RemovalCheck.Outcome.NOT_REMOVED, COAL, answers::add);

        assertEquals(List.of(true, false), answers);
        assertEquals(List.of(), asked);
        assertNull(held.note());
        assertNull(HeldRemovals.takeUnseen());
    }

    @Test
    void anUnclearRemovalIsHeldAndNotCredited() {
        for (RemovalCheck.Outcome outcome : List.of(RemovalCheck.Outcome.UNKNOWN, RemovalCheck.Outcome.SLOT_ONLY)) {
            HeldRemovals held = answering(item -> heldOne());
            held.settle(outcome, COAL, answers::add);
            assertTrue(held.note().contains("holding it as Locked"), held.note());
            assertEquals(held.note(), HeldRemovals.takeUnseen(), "also shown when the vault screen is next opened");
        }
        assertEquals(List.of(false, false), answers);
        assertEquals(List.of(COAL, COAL), asked);
    }

    @Test
    void anOlderVaultKeepsTheOldBehaviourAndThePlayerIsTold() {
        HeldRemovals held = answering(item -> tooOld());
        held.settle(RemovalCheck.Outcome.SLOT_ONLY, COAL, answers::add);
        assertNull(held.note(), "it is credited, so the run reports it as usual");
        assertTrue(HeldRemovals.takeUnseen().contains("too old to hold it"));

        held.settle(RemovalCheck.Outcome.UNKNOWN, COAL, answers::add);
        assertTrue(held.note().contains("too old to hold it"), held.note());
        assertEquals(List.of(true, false), answers);
    }

    @Test
    void aFailedOrRefusedHoldIsReportedAndNeverCredited() {
        HeldRemovals unreachable = answering(item -> {
            throw new IOException("connection refused");
        });
        unreachable.settle(RemovalCheck.Outcome.SLOT_ONLY, COAL, answers::add);
        assertTrue(unreachable.note().contains("connection refused"), unreachable.note());

        HeldRemovals refused = answering(item -> new VaultApiClient.HoldResult(List.of(),
            List.of(new VaultApiClient.ImportRejection("minecraft:coal", "too many locked items"))));
        refused.settle(RemovalCheck.Outcome.UNKNOWN, COAL, answers::add);
        assertTrue(refused.note().contains("too many locked items"), refused.note());

        HeldRemovals empty = answering(item -> null);
        empty.settle(RemovalCheck.Outcome.UNKNOWN, COAL, answers::add);
        assertTrue(empty.note().contains("unexpected answer"), empty.note());
        assertEquals(List.of(false, false, false), answers);
        assertEquals(3, asked.size(), "a hold is never sent twice");
    }

    @Test
    void theNoteOfOneStackIsNotRepeatedForTheNext() {
        HeldRemovals held = answering(item -> heldOne());
        held.settle(RemovalCheck.Outcome.UNKNOWN, COAL, answers::add);
        held.notRemoved(answers::add);
        assertNull(held.note());
    }

    @Test
    void aPartialRemovalHoldsOnlyWhatWasTaken() {
        VaultApiClient.ImportItem part = HeldRemovals.withQuantity(COAL, 2);
        assertEquals(new VaultApiClient.ImportItem("minecraft:coal", 2, null, null, List.of()), part);
    }
}
