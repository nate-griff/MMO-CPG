package dev.nategriff.mmocpg;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
 * <p>Each test above this point builds its own instance with the plain
 * no-arg constructor rather than going through {@link
 * PendingReconcileTracker#INSTANCE}, so no test's recorded state can leak
 * into another's, and (as of issue #88's disk persistence) touches no file
 * either — see {@link PendingReconcileTracker#PendingReconcileTracker()}'s
 * own javadoc.
 *
 * <p>The "Issue #88" section further down covers the disk-backed
 * persistence itself, using {@link
 * PendingReconcileTracker#PendingReconcileTracker(Path)} against a JUnit
 * {@code @TempDir} instead.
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

    // ------------------------------------------------------------------
    // Issue #88: PendingReconcileTracker is now disk-backed, so it survives
    // the process restart that a full game close (Alt+F4) causes. Every
    // test below uses the package-private PendingReconcileTracker(Path)
    // constructor against a fresh JUnit @TempDir (never the real mod's
    // config directory), and simulates "the game relaunched" the same way
    // in every case: construct a *second*, completely independent instance
    // pointed at the *same* directory as the first. That second instance
    // shares no in-memory state with the first — it only ever sees what
    // got written to disk — which is exactly what a brand-new JVM process
    // reading PendingReconcileTracker.INSTANCE's real file would see.
    // ------------------------------------------------------------------

    /**
     * The core regression test for the actual reported bug: Alt+F4 shortly
     * after clicking Claim, then relaunching, must not present a fresh,
     * live Claim button for a session whose claim was already in flight —
     * that would resend {@code /give} for items the previous process
     * already handed out.
     */
    @Test
    void anInFlightMarkerSurvivesAFreshInstancePointedAtTheSameDirectory(@TempDir Path storageDir) {
        PendingReconcileTracker first = new PendingReconcileTracker(storageDir);
        first.markClaimInFlight("sess-1");

        PendingReconcileTracker second = new PendingReconcileTracker(storageDir);

        assertTrue(second.isClaimInFlight("sess-1"),
            "a fresh process must see a claim its predecessor marked in flight, "
                + "or a relaunch mid-claim re-offers a live Claim button for items already given out");
    }

    /**
     * The companion case for a claim whose closing reconcile had already
     * failed (rather than still being in flight) at the moment of the
     * Alt+F4 — the retry state must survive the restart too, with the exact
     * claimed-states list intact so a retry does not need to re-derive it.
     */
    @Test
    void aRecordedFailureSurvivesAFreshInstancePointedAtTheSameDirectory(@TempDir Path storageDir) {
        PendingReconcileTracker first = new PendingReconcileTracker(storageDir);
        List<VaultApiClient.LiveItemState> claimedStates = List.of(state("item-a"), state("item-b"));

        first.recordFailure("sess-1", claimedStates);

        PendingReconcileTracker second = new PendingReconcileTracker(storageDir);

        assertEquals(claimedStates, second.pendingClaimedStates("sess-1"),
            "a fresh process must see a failed reconcile its predecessor recorded, "
                + "with the same claimed-states list a retry needs");
    }

    /**
     * The other direction matters just as much: a marker cleared before the
     * process died must not resurrect itself on the next launch, or a
     * session that finished cleanly would wrongly look unresolved forever.
     */
    @Test
    void clearingAnInFlightMarkerPersistsAcrossARestart(@TempDir Path storageDir) {
        PendingReconcileTracker first = new PendingReconcileTracker(storageDir);
        first.markClaimInFlight("sess-1");
        first.clearClaimInFlight("sess-1");

        PendingReconcileTracker second = new PendingReconcileTracker(storageDir);

        assertFalse(second.isClaimInFlight("sess-1"),
            "a cleared in-flight marker must not resurrect itself for the next process");
    }

    /** {@link #clearingAnInFlightMarkerPersistsAcrossARestart}'s analogue for {@code recordFailure}/{@code clear}. */
    @Test
    void clearingARecordedFailurePersistsAcrossARestart(@TempDir Path storageDir) {
        PendingReconcileTracker first = new PendingReconcileTracker(storageDir);
        first.recordFailure("sess-1", List.of(state("item-a")));
        first.clear("sess-1");

        PendingReconcileTracker second = new PendingReconcileTracker(storageDir);

        assertNull(second.pendingClaimedStates("sess-1"),
            "a cleared failure record must not resurrect itself for the next process");
    }

    /**
     * The two on-disk maps must restore independently of each other, the
     * same "keyed per session, never conflated" guarantee the in-memory
     * tests above already cover for a single process — this confirms it
     * survives a restart too.
     */
    @Test
    void bothMapsSurviveARestartIndependently(@TempDir Path storageDir) {
        PendingReconcileTracker first = new PendingReconcileTracker(storageDir);
        first.markClaimInFlight("sess-in-flight");
        first.recordFailure("sess-failed", List.of(state("item-a")));

        PendingReconcileTracker second = new PendingReconcileTracker(storageDir);

        assertTrue(second.isClaimInFlight("sess-in-flight"));
        assertFalse(second.isClaimInFlight("sess-failed"),
            "a session recorded only as a failure must not also read as in flight");
        assertNull(second.pendingClaimedStates("sess-in-flight"),
            "a session marked only in flight must not also read as a pending failure");
        assertNotNull(second.pendingClaimedStates("sess-failed"));
    }

    // ------------------------------------------------------------------
    // Issue #88's stale-entry pruning: PendingReconcileTracker.MAX_ENTRY_AGE
    // — see that constant's own javadoc for why the threshold is
    // comfortably longer than the vault's own abandon-sweep window (a 5
    // minute staleness cutoff checked every 60 seconds).
    // ------------------------------------------------------------------

    private static String pendingEntryJson(String sessionId, long timestampMillis) {
        return "\"" + sessionId + "\":{\"timestampMillis\":" + timestampMillis
            + ",\"claimedStates\":[{\"itemId\":\"item-a\",\"durability\":null,\"quantity\":null}]}";
    }

    /** An entry older than {@code MAX_ENTRY_AGE} must be dropped on load, not restored as if the previous process had just set it. */
    @Test
    void loadFromDiskPrunesAnEntryOlderThanMaxEntryAge(@TempDir Path storageDir) throws Exception {
        long staleTimestamp = System.currentTimeMillis()
            - PendingReconcileTracker.MAX_ENTRY_AGE.toMillis()
            - Duration.ofMinutes(5).toMillis();
        Files.writeString(storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME),
            "{\"pending\":{" + pendingEntryJson("stale-sess", staleTimestamp) + "},"
                + "\"claimInFlight\":{\"stale-inflight-sess\":" + staleTimestamp + "}}");

        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);

        assertNull(tracker.pendingClaimedStates("stale-sess"),
            "a pending entry older than MAX_ENTRY_AGE must be dropped on load");
        assertFalse(tracker.isClaimInFlight("stale-inflight-sess"),
            "an in-flight marker older than MAX_ENTRY_AGE must be dropped on load too");
    }

    /** The pruning check must not be so aggressive it drops an entry that is still comfortably within {@code MAX_ENTRY_AGE}. */
    @Test
    void loadFromDiskKeepsAnEntryYoungerThanMaxEntryAge(@TempDir Path storageDir) throws Exception {
        long freshTimestamp = System.currentTimeMillis() - Duration.ofMinutes(1).toMillis();
        Files.writeString(storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME),
            "{\"pending\":{" + pendingEntryJson("fresh-sess", freshTimestamp) + "},"
                + "\"claimInFlight\":{\"fresh-inflight-sess\":" + freshTimestamp + "}}");

        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);

        assertNotNull(tracker.pendingClaimedStates("fresh-sess"),
            "an entry well within MAX_ENTRY_AGE must survive a restart");
        assertTrue(tracker.isClaimInFlight("fresh-inflight-sess"),
            "an in-flight marker well within MAX_ENTRY_AGE must survive a restart too");
    }
}
