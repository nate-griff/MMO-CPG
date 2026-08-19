package dev.nategriff.mmocpg;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link PendingReconcileTracker}'s record/lookup/clear behaviour —
 * issue #60's fix — and its {@code markClaimInFlight}/{@code
 * isClaimInFlight}/{@code clearClaimInFlight} trio — the issue #83
 * close/reopen follow-up. A plain in-memory map plus set, no thread, no
 * executor and no network call, so every case here is drivable with no live
 * game at all.
 *
 * <p>Each test builds its own instance rather than going through {@link
 * PendingReconcileTracker#INSTANCE}, so no test's recorded state can leak
 * into another's.
 */
class PendingReconcileTrackerTest {

    private static VaultApiClient.LiveItemState state(String itemId) {
        return new VaultApiClient.LiveItemState(itemId, null, 0L);
    }

    /** The common case: a session that never had a failed reconcile has nothing pending. */
    @Test
    void aSessionWithNoRecordedFailureHasNothingPending() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        assertNull(tracker.pendingClaimedStates("sess-1"));
    }

    @Test
    void aRecordedFailureIsReturnedByLookup() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();
        List<VaultApiClient.LiveItemState> claimedStates = List.of(state("item-a"), state("item-b"));

        tracker.recordFailure("sess-1", claimedStates);

        assertSame(claimedStates, tracker.pendingClaimedStates("sess-1"),
            "the retry needs the exact list claim() built, not a copy or a derived one");
    }

    /** Two different sessions must not clobber each other's entries. */
    @Test
    void recordingIsKeyedPerSession() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();
        List<VaultApiClient.LiveItemState> first = List.of(state("item-a"));
        List<VaultApiClient.LiveItemState> second = List.of(state("item-b"));

        tracker.recordFailure("sess-1", first);
        tracker.recordFailure("sess-2", second);

        assertSame(first, tracker.pendingClaimedStates("sess-1"));
        assertSame(second, tracker.pendingClaimedStates("sess-2"));
    }

    @Test
    void clearingARecordedFailureMakesItNoLongerPending() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();
        tracker.recordFailure("sess-1", List.of(state("item-a")));

        tracker.clear("sess-1");

        assertNull(tracker.pendingClaimedStates("sess-1"));
    }

    /** Clearing a session nothing was ever recorded for must not throw. */
    @Test
    void clearingAnUnrecordedSessionIsANoOp() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        tracker.clear("never-recorded");

        assertNull(tracker.pendingClaimedStates("never-recorded"));
    }

    /**
     * A retry that fails again re-records against the same id rather than
     * accumulating — the tracker holds "the most recent failure's state,"
     * not a history.
     */
    @Test
    void recordingTwiceForTheSameSessionOverwritesRatherThanStacking() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();
        tracker.recordFailure("sess-1", List.of(state("item-a")));
        List<VaultApiClient.LiveItemState> secondAttempt = List.of(state("item-a"));

        tracker.recordFailure("sess-1", secondAttempt);

        assertSame(secondAttempt, tracker.pendingClaimedStates("sess-1"));
    }

    /** Null ids are tolerated as no-ops in every direction, never an exception. */
    @Test
    void nullSessionIdsAreToleratedAsNoOps() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        tracker.recordFailure(null, List.of(state("item-a")));
        tracker.clear(null);

        assertNull(tracker.pendingClaimedStates(null));
    }

    /** {@link PendingReconcileTracker#INSTANCE} is the one production access point — a real, usable instance. */
    @Test
    void theSharedInstanceStartsWithNothingPending() {
        assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates("some-session-no-test-should-have-touched"));
    }

    // ------------------------------------------------------------------
    // Issue #83's close/reopen follow-up: markClaimInFlight/isClaimInFlight/
    // clearClaimInFlight. Deliberately mirrors the record/lookup/clear
    // coverage above one for one, since the two tries share the same shape
    // (a session-id-keyed fact, null-tolerant in every direction) even
    // though they are backed by a separate Set rather than the existing
    // Map — see the class javadoc's "Also tracks a claim genuinely in
    // flight" section for why they are kept separate.
    // ------------------------------------------------------------------

    /** The common case: a session with no claim dispatched against it is not in flight. */
    @Test
    void aSessionNeverMarkedIsNotInFlight() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        assertFalse(tracker.isClaimInFlight("sess-1"));
    }

    @Test
    void aMarkedSessionReadsAsInFlight() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        tracker.markClaimInFlight("sess-1");

        assertTrue(tracker.isClaimInFlight("sess-1"));
    }

    /** Two different sessions must not clobber each other's in-flight marker, same as {@link #recordingIsKeyedPerSession}. */
    @Test
    void inFlightMarkingIsKeyedPerSession() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        tracker.markClaimInFlight("sess-1");

        assertTrue(tracker.isClaimInFlight("sess-1"));
        assertFalse(tracker.isClaimInFlight("sess-2"), "marking one session must never mark a different one");
    }

    @Test
    void clearingAnInFlightMarkerMakesItNoLongerInFlight() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();
        tracker.markClaimInFlight("sess-1");

        tracker.clearClaimInFlight("sess-1");

        assertFalse(tracker.isClaimInFlight("sess-1"));
    }

    /** Clearing a session that was never marked must not throw — same no-op-is-safe contract as {@link #clear}. */
    @Test
    void clearingAnUnmarkedSessionIsANoOp() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        tracker.clearClaimInFlight("never-marked");

        assertFalse(tracker.isClaimInFlight("never-marked"));
    }

    /** Marking twice (e.g. a defensive double-check somewhere) must not throw, and the session stays simply "in flight." */
    @Test
    void markingTwiceForTheSameSessionIsIdempotent() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        tracker.markClaimInFlight("sess-1");
        tracker.markClaimInFlight("sess-1");

        assertTrue(tracker.isClaimInFlight("sess-1"));
    }

    /** Null ids are tolerated as no-ops in every direction, never an exception — same contract as {@link #nullSessionIdsAreToleratedAsNoOps}. */
    @Test
    void nullSessionIdsAreToleratedAsNoOpsForInFlightTracking() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();

        tracker.markClaimInFlight(null);
        tracker.clearClaimInFlight(null);

        assertFalse(tracker.isClaimInFlight(null));
    }

    /**
     * The composition guarantee {@code CheckoutTab.finishClaim} relies on
     * (see {@link PendingReconcileTracker#clearClaimInFlight}'s own
     * javadoc): a run whose reconcile ultimately fails ends up recorded as a
     * pending failure <em>and</em> no longer in flight, at the same time —
     * never both "in flight" and "failed," and never neither.
     */
    @Test
    void aFailedReconcileEndsUpPendingButNoLongerInFlight() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();
        tracker.markClaimInFlight("sess-1");

        // The exact sequence finishClaim runs: record the failure, then
        // unconditionally clear the in-flight marker.
        List<VaultApiClient.LiveItemState> claimedStates = List.of(state("item-a"));
        tracker.recordFailure("sess-1", claimedStates);
        tracker.clearClaimInFlight("sess-1");

        assertSame(claimedStates, tracker.pendingClaimedStates("sess-1"),
            "a failed reconcile must still be recorded for retry");
        assertFalse(tracker.isClaimInFlight("sess-1"),
            "a finished run must never still read as in flight, even though it failed");
    }

    /**
     * The success-path composition guarantee: a run that finishes cleanly
     * ends up with nothing pending and nothing in flight — the same "nothing
     * to see here" state {@link #clear} already produces on its own.
     */
    @Test
    void aSuccessfulReconcileEndsUpWithNothingPendingAndNotInFlight() {
        PendingReconcileTracker tracker = new PendingReconcileTracker();
        tracker.markClaimInFlight("sess-1");

        // The exact sequence finishClaim runs on success: clear (a no-op
        // here, since nothing had previously failed), then unconditionally
        // clear the in-flight marker.
        tracker.clear("sess-1");
        tracker.clearClaimInFlight("sess-1");

        assertNull(tracker.pendingClaimedStates("sess-1"));
        assertFalse(tracker.isClaimInFlight("sess-1"));
    }

    /** {@link PendingReconcileTracker#INSTANCE} starts with nothing in flight either, mirroring {@link #theSharedInstanceStartsWithNothingPending}. */
    @Test
    void theSharedInstanceStartsWithNothingInFlight() {
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight("some-session-no-test-should-have-touched"));
    }
}
