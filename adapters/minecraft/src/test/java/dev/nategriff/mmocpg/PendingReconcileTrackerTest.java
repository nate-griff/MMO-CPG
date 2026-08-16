package dev.nategriff.mmocpg;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Covers {@link PendingReconcileTracker}'s record/lookup/clear behaviour —
 * issue #60's fix. A plain in-memory map with no thread, no executor and no
 * network call, so every case here is drivable with no live game at all.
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
}
