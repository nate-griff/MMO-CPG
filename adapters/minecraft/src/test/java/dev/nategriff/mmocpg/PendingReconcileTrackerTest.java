package dev.nategriff.mmocpg;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Covers {@link PendingReconcileTracker}'s record/lookup/clear behaviour —
 * issue #60's fix — and its {@code markClaimInFlight}/{@code
 * isClaimInFlight}/{@code clearClaimInFlight} trio — the issue #83
 * close/reopen follow-up. The tracker holds plain concurrent collections and
 * (optionally) a JSON file, with no thread of its own, no executor and no
 * network call, so every case here is drivable with no live game at all.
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
    // Map — see the class javadoc's "What it tracks" section for why they
    // are kept separate.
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
    // Claim ids: the vault only accepts a reconcile with the id the session was
    // claimed with, so a retry after a restart must send the earlier process's.
    // ------------------------------------------------------------------

    @Test
    void theClaimIdOfTheProcessThatClaimedSurvivesARestart(@TempDir Path storageDir) throws Exception {
        long now = System.currentTimeMillis();
        Files.writeString(storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME),
            "{\"pending\":{" + pendingEntryJson("sess-failed", now) + "},"
                + "\"claimInFlight\":{\"sess-in-flight\":" + now + "},"
                + "\"claimIds\":{\"sess-failed\":\"earlier-a\",\"sess-in-flight\":\"earlier-b\",\"sess-gone\":\"earlier-c\"}}");

        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);

        assertEquals("earlier-a", tracker.claimIdFor("sess-failed"));
        assertEquals("earlier-b", tracker.claimIdFor("sess-in-flight"));
        assertEquals(tracker.claimIdFor("sess-new"), tracker.claimIdFor("sess-gone"),
            "an id with no record behind it is not kept");

        // Any later write must keep them.
        tracker.markClaimInFlight("sess-new");
        assertEquals("earlier-a", new PendingReconcileTracker(storageDir).claimIdFor("sess-failed"));
    }

    /** A file from a mod version without claim ids still loads. */
    @Test
    void aFileWithoutClaimIdsStillLoads(@TempDir Path storageDir) throws Exception {
        Files.writeString(storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME),
            "{\"pending\":{" + pendingEntryJson("sess-1", System.currentTimeMillis()) + "},\"claimInFlight\":{}}");

        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);

        assertNotNull(tracker.pendingClaimedStates("sess-1"));
        assertNotNull(tracker.claimIdFor("sess-1"));
    }

    /** {@code finishClaim} records the failure and then clears the in-flight marker. */
    @Test
    void theClaimIdIsKeptUntilNeitherRecordNeedsIt(@TempDir Path storageDir) throws Exception {
        Path file = storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME);
        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);
        String claimId = tracker.claimIdFor("sess-1");
        assertTrue(claimId.length() <= 64, "the vault's limit");

        tracker.markClaimInFlight("sess-1");
        tracker.recordFailure("sess-1", List.of(state("item-a")));
        tracker.clearClaimInFlight("sess-1");
        assertTrue(Files.readString(file).contains(claimId));

        tracker.clear("sess-1");
        assertFalse(Files.readString(file).contains(claimId));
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

    /**
     * An in-flight marker older than {@code MAX_ENTRY_AGE} is dropped on load. A
     * failed reconcile is kept however old, because its session is kept alive
     * for the retry (issue #116).
     */
    @Test
    void loadFromDiskPrunesOnlyAnOldInFlightMarker(@TempDir Path storageDir) throws Exception {
        long staleTimestamp = System.currentTimeMillis()
            - PendingReconcileTracker.MAX_ENTRY_AGE.toMillis()
            - Duration.ofMinutes(5).toMillis();
        Files.writeString(storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME),
            "{\"pending\":{" + pendingEntryJson("stale-sess", staleTimestamp) + "},"
                + "\"claimInFlight\":{\"stale-inflight-sess\":" + staleTimestamp + "}}");

        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);

        assertNotNull(tracker.pendingClaimedStates("stale-sess"),
            "a failed reconcile must survive however old it is");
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

    // ------------------------------------------------------------------
    // B1: INSTANCE's own static-init path. Every test above this point
    // (including the "Issue #88" restart-survival section) constructs a
    // PendingReconcileTracker with `new PendingReconcileTracker(tempDir)`
    // directly, which — as the class javadoc's ordering note explains — runs
    // strictly *after* this class has already finished static
    // initialisation, by which point MAX_ENTRY_AGE (wherever it is declared)
    // already holds its real value regardless of field order. That is
    // exactly why every one of those tests kept passing while B1 shipped
    // broken: none of them could ever exercise the one window where the bug
    // actually lived — INSTANCE's own field initialiser, which runs
    // `loadFromDisk()` from *inside* this class's <clinit>, before any
    // later-declared static field's own initialiser has run.
    //
    // resolveRealStorageDir() returns null in this test JVM (confirmed
    // empirically: FabricLoader.getInstance() succeeds, but
    // getConfigDir() throws an NPE — the game directory was never set,
    // since no real Fabric launch happened here), which is why INSTANCE
    // itself can never be driven through a real file from a normal test —
    // its `storageFile` is permanently null the moment its <clinit> runs, in
    // this or any other headless JVM, so `loadFromDisk` always short-circuits
    // before ever reaching MAX_ENTRY_AGE regardless of whether this bug is
    // fixed.
    //
    // The test below closes that gap the only way available without a live
    // launched game: it loads a completely fresh copy of
    // PendingReconcileTracker under a throwaway child ClassLoader (so its
    // own <clinit> — INSTANCE's field initialiser included — has never run
    // and is not shared with the copy every other test in this class
    // already touched), and reflectively points the real, shared
    // FabricLoaderImpl singleton's private `configDir` field at a real
    // @TempDir *before* triggering that fresh class's first active use. That
    // makes resolveRealStorageDir() succeed for this one, isolated class
    // object, so INSTANCE's field initialiser runs with a genuinely non-null
    // storageFile — the exact condition needed to reach the
    // MAX_ENTRY_AGE.toMillis() line inside loadFromDisk(), through the exact
    // same code path (`INSTANCE = new PendingReconcileTracker(resolveRealStorageDir())`)
    // production runs, not a stand-in for it.
    // ------------------------------------------------------------------

    /**
     * The real, shared {@code net.fabricmc.loader.impl.FabricLoaderImpl}
     * singleton's {@code configDir} field, hijacked for the duration of one
     * test so {@link PendingReconcileTracker#resolveRealStorageDir()} — real
     * production code, never faked — resolves to a real directory instead of
     * throwing. Restored in {@link #restoreFabricLoaderConfigDir()} so this
     * never leaks into whatever other test happens to share this JVM.
     */
    private Object fabricLoaderImplInstance;
    private Field fabricLoaderConfigDirField;
    private Object previousFabricLoaderConfigDir;

    @AfterEach
    void restoreFabricLoaderConfigDir() throws Exception {
        if (fabricLoaderConfigDirField != null) {
            fabricLoaderConfigDirField.set(fabricLoaderImplInstance, previousFabricLoaderConfigDir);
            fabricLoaderConfigDirField = null;
        }
    }

    /**
     * Loads exactly one class name fresh, from its {@code .class} bytes,
     * regardless of whether the same-named class has already been loaded
     * (and initialised) by {@code parent} — every other class it references
     * (including {@code MmoCpgMod}, {@code VaultApiClient}, {@code Gson} and
     * {@code FabricLoader} itself) still resolves through {@code parent} as
     * normal, so this fresh copy shares the real, process-wide {@code
     * FabricLoaderImpl} singleton with everything else in this JVM — which
     * is exactly what lets hijacking that singleton's {@code configDir}
     * affect this fresh class's own, independent static initialisation
     * without needing a fake {@code FabricLoader} implementation of its own.
     */
    private static final class SingleClassReloadingClassLoader extends ClassLoader {
        private final String targetClassName;
        private final String nestedPrefix;
        private final Map<String, Class<?>> loaded = new HashMap<>();

        SingleClassReloadingClassLoader(ClassLoader parent, String targetClassName) {
            super(parent);
            this.targetClassName = targetClassName;
            // Nested classes (PendingReconcileTracker$DiskState, $PendingEntry)
            // must be reloaded fresh too, alongside the outer class: the JVM's
            // nestmate private-access check (Java 11+) compares actual runtime
            // Class objects, not just names, so a nested private class loaded
            // by the PARENT while its outer class is loaded by THIS loader
            // would fail with IllegalAccessError the instant the outer class's
            // own code tries to construct or touch it -- confirmed by hand: an
            // earlier version of this loader that only intercepted the exact
            // top-level name hit exactly that error the moment INSTANCE's own
            // field initialiser reached loadFromDisk's `new DiskState()`.
            this.nestedPrefix = targetClassName + "$";
        }

        private boolean isTarget(String name) {
            return name.equals(targetClassName) || name.startsWith(nestedPrefix);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!isTarget(name)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> found = loaded.get(name);
                if (found == null) {
                    String resource = name.replace('.', '/') + ".class";
                    byte[] bytes;
                    try (InputStream in = getParent().getResourceAsStream(resource)) {
                        if (in == null) {
                            throw new ClassNotFoundException(name);
                        }
                        bytes = in.readAllBytes();
                    } catch (IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                    found = defineClass(name, bytes, 0, bytes.length);
                    loaded.put(name, found);
                }
                if (resolve) {
                    resolveClass(found);
                }
                return found;
            }
        }
    }

    /**
     * The B1 regression test: an in-flight marker written by a "previous
     * process" must survive into a freshly-initialised {@code
     * PendingReconcileTracker.INSTANCE} the same way {@link
     * #anInFlightMarkerSurvivesAFreshInstancePointedAtTheSameDirectory}
     * already proves it does for a plain, post-class-init construction — but
     * this time driven through {@code INSTANCE}'s own static field
     * initialiser, the one place the original bug actually lived.
     *
     * <p>Confirmed (by hand, before this fix) to fail with the field order
     * this bug shipped with — {@code INSTANCE} declared ahead of {@code
     * MAX_ENTRY_AGE} — where the fresh class's {@code loadFromDisk()} NPEs
     * on {@code MAX_ENTRY_AGE.toMillis()} while {@code MAX_ENTRY_AGE} is
     * still {@code null}, the exception is swallowed by {@code
     * loadFromDisk}'s own catch-all, and {@code isClaimInFlight} below reads
     * {@code false} instead of {@code true}. See this task's report for the
     * exact RED command and output.
     */
    @Test
    void freshlyInitialisedInstanceLoadsAnInFlightMarkerAPreviousProcessWrote(@TempDir Path configDir) throws Exception {
        // resolveRealStorageDir() always appends "mmocpg" to whatever
        // FabricLoader reports as the config directory, so the file a
        // "previous process" wrote has to live at
        // <configDir>/mmocpg/pending-reconcile.json for INSTANCE's own
        // resolution of that same path to find it.
        Path mmocpgDir = configDir.resolve("mmocpg");
        Files.createDirectories(mmocpgDir);
        // Simulates "a previous process already wrote this file" -- the
        // exact shape persistToDisk itself produces, with a timestamp
        // comfortably inside MAX_ENTRY_AGE so pruning is not what is under
        // test here.
        long freshTimestamp = System.currentTimeMillis() - Duration.ofMinutes(1).toMillis();
        Files.writeString(mmocpgDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME),
            "{\"pending\":{},\"claimInFlight\":{\"sess-1\":" + freshTimestamp + "}}");

        Class<?> fabricLoaderImplClass = Class.forName("net.fabricmc.loader.impl.FabricLoaderImpl");
        fabricLoaderImplInstance = fabricLoaderImplClass.getField("INSTANCE").get(null);
        fabricLoaderConfigDirField = fabricLoaderImplClass.getDeclaredField("configDir");
        fabricLoaderConfigDirField.setAccessible(true);
        previousFabricLoaderConfigDir = fabricLoaderConfigDirField.get(fabricLoaderImplInstance);
        fabricLoaderConfigDirField.set(fabricLoaderImplInstance, configDir);

        SingleClassReloadingClassLoader isolatedLoader = new SingleClassReloadingClassLoader(
            PendingReconcileTrackerTest.class.getClassLoader(), "dev.nategriff.mmocpg.PendingReconcileTracker");
        // Loaded but deliberately NOT initialised yet (`initialize=false`):
        // <clinit> -- and with it INSTANCE's own field initialiser -- must
        // not run until AFTER the FabricLoader hijack above is already in
        // place.
        Class<?> freshClass = Class.forName(
            "dev.nategriff.mmocpg.PendingReconcileTracker", false, isolatedLoader);

        // Reading a static field via reflection is an active use and forces
        // <clinit> to run now, per JLS 12.4.1/12.4.2 -- this is the actual
        // moment production's own `INSTANCE = new
        // PendingReconcileTracker(resolveRealStorageDir())` field
        // initialiser executes, for the very first time, for this
        // (isolated) copy of the class.
        Object freshInstance;
        try {
            freshInstance = freshClass.getField("INSTANCE").get(null);
        } catch (ExceptionInInitializerError e) {
            fail("PendingReconcileTracker's own static initialiser threw -- INSTANCE's field initialiser must "
                + "never propagate an exception, only degrade gracefully (see loadFromDisk's own javadoc): " + e.getCause());
            return;
        }

        Method isClaimInFlight = freshClass.getMethod("isClaimInFlight", String.class);
        boolean inFlight;
        try {
            inFlight = (boolean) isClaimInFlight.invoke(freshInstance, "sess-1");
        } catch (InvocationTargetException e) {
            throw new AssertionError("isClaimInFlight must never throw", e.getCause());
        }

        assertTrue(inFlight,
            "PendingReconcileTracker.INSTANCE's own field initialiser -- the real static-init path production "
                + "uses, not a test-only bypass -- must load a claimInFlight marker a previous process left on "
                + "disk. Before B1's fix, MAX_ENTRY_AGE (declared after INSTANCE) read null inside INSTANCE's own "
                + "constructor's loadFromDisk() call, NPE'd, was silently swallowed, and left this false -- "
                + "exactly issue #88's fix shipping inert.");
    }

    // ------------------------------------------------------------------
    // Should-fix #5: both halves of the tracker's disk persistence used to
    // fail completely silently -- no log, no failing test -- which is
    // exactly how B1 above shipped broken in the first place (a code
    // defect, not a corrupt file, went unnoticed). Both catch blocks now log
    // at warn with the throwable, and the write side additionally retries a
    // transient Files.move failure a bounded number of times before giving
    // up. CapturingAppender hooks the real Log4j2 backend (log4j-slf4j2-impl
    // is on this module's own runtime classpath -- see build.gradle) at the
    // "mmocpg" logger name MmoCpgMod.LOGGER actually uses, rather than
    // asserting on some stand-in logger a production code path never
    // touches.
    // ------------------------------------------------------------------

    /**
     * A minimal Log4j2 {@link AbstractAppender} that just remembers every
     * {@link LogEvent} handed to it. Registered directly on the
     * {@value MmoCpgMod#MOD_ID} logger — the same one {@link
     * MmoCpgMod#LOGGER} is — for the duration of one test, via {@link
     * #captureWarnings()}/{@link #stopCapturing()}, so a test can assert
     * that a specific call actually logged something, not merely that it
     * did not throw.
     */
    private static final class CapturingAppender extends AbstractAppender {
        private final List<LogEvent> events = new CopyOnWriteArrayList<>();

        CapturingAppender() {
            super("PendingReconcileTrackerTest-capture", null, null, false, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }

        boolean loggedWarnWithThrowable(String messageFragment) {
            return events.stream().anyMatch(e ->
                e.getLevel() == Level.WARN
                    && e.getThrown() != null
                    && e.getMessage().getFormattedMessage().contains(messageFragment));
        }
    }

    private CapturingAppender capturingAppender;
    private Logger capturedLogger;

    private CapturingAppender captureWarnings() {
        LoggerContext context = (LoggerContext) LogManager.getContext(false);
        capturedLogger = context.getLogger(MmoCpgMod.MOD_ID);
        capturingAppender = new CapturingAppender();
        capturingAppender.start();
        capturedLogger.addAppender(capturingAppender);
        return capturingAppender;
    }

    @AfterEach
    void stopCapturingWarnings() {
        if (capturedLogger != null) {
            capturedLogger.removeAppender(capturingAppender);
            capturingAppender.stop();
            capturedLogger = null;
        }
    }

    /**
     * The read side: a file that exists but fails to parse must both
     * degrade gracefully (unchanged behaviour) <em>and</em> now log at warn
     * with the throwable — before this fix, this exact case (a code defect,
     * not a corrupt file — see B1) was hidden with no log and no failing
     * test, which is precisely how it shipped broken.
     */
    @Test
    void loadFromDiskLogsAWarningWhenAnExistingFileFailsToParse(@TempDir Path storageDir) throws Exception {
        Files.writeString(storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME), "{ not valid json ]");
        CapturingAppender appender = captureWarnings();

        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);

        assertNull(tracker.pendingClaimedStates("sess-1"), "a malformed file must still degrade to nothing pending");
        assertFalse(tracker.isClaimInFlight("sess-1"), "a malformed file must still degrade to nothing in flight");
        assertTrue(appender.loggedWarnWithThrowable("failed to load"),
            "a file that exists but fails to load must be logged at warn with its throwable, not swallowed silently");
    }

    /**
     * The companion "ordinary, expected" case: a file that simply does not
     * exist yet (nothing has ever failed or been left in flight) must
     * <em>not</em> log anything — {@link
     * PendingReconcileTracker#loadFromDisk}'s early return for this case
     * happens before the try/catch the new logging lives in, so this also
     * guards against a future change accidentally moving the log statement
     * somewhere that fires on every ordinary, log-spam-free startup.
     */
    @Test
    void loadFromDiskLogsNothingWhenTheFileSimplyDoesNotExistYet(@TempDir Path storageDir) {
        CapturingAppender appender = captureWarnings();

        new PendingReconcileTracker(storageDir);

        assertTrue(appender.events.isEmpty(), "the ordinary 'nothing recorded yet' case must not log anything");
    }

    /**
     * The write side: {@link PendingReconcileTracker#moveIntoPlace} retries
     * a transient {@link Files#move} failure rather than giving up on the
     * first attempt. {@code storageFile} is made to point at a
     * <em>non-empty directory</em> — a target no {@link Files#move} call
     * with {@code ATOMIC_MOVE}/{@code REPLACE_EXISTING} can ever succeed
     * against, portably across filesystems, standing in for a real
     * transient lock (an AV scanner briefly holding the file open, the
     * reported real-world trigger) without needing to reproduce one — so
     * this proves the <em>bounded</em> half of the fix: it must eventually
     * give up and rethrow, in roughly {@link
     * PendingReconcileTracker#MOVE_RETRY_ATTEMPTS} {@code - 1} retry delays'
     * worth of time, not hang forever and not fail after a single attempt
     * either.
     */
    @Test
    void moveIntoPlaceRetriesABoundedNumberOfTimesBeforeGivingUp(@TempDir Path storageDir) throws Exception {
        // Constructed against a clean (nonexistent-file) directory first, so
        // this test's own obstruction below is not also mistaken by
        // loadFromDisk for something worth logging about.
        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);
        Path storageFile = storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME);
        Files.createDirectory(storageFile);
        Files.writeString(storageFile.resolve("not-empty.txt"), "x");
        Path tmp = storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME + ".tmp");
        Files.writeString(tmp, "{}");

        long start = System.nanoTime();
        try {
            tracker.moveIntoPlace(tmp);
            fail("moving onto a non-empty directory must never succeed");
        } catch (IOException expected) {
            // The exact failure reason is filesystem-specific (FileSystemException,
            // DirectoryNotEmptyException, ...); only that it is an IOException,
            // and that it is the one moveIntoPlace itself surfaces, matters here.
        }
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        // MOVE_RETRY_DELAY_MILLIS itself is private -- 20 is duplicated from
        // production here deliberately, the same way other tests in this
        // suite pin a production constant's current value rather than
        // reading it back, so a change to the delay is a visible, deliberate
        // edit to this assertion too, not a silent, unnoticed drift.
        long minExpectedMillis = (PendingReconcileTracker.MOVE_RETRY_ATTEMPTS - 1) * 20L;
        assertTrue(elapsedMillis >= minExpectedMillis,
            "with MOVE_RETRY_ATTEMPTS (" + PendingReconcileTracker.MOVE_RETRY_ATTEMPTS + ") attempts there must be "
                + "at least (attempts - 1) real retry delays between them, or this never actually retried at "
                + "all: elapsed " + elapsedMillis + "ms, expected >= " + minExpectedMillis + "ms");
        assertTrue(elapsedMillis < 5_000,
            "must give up within a small, bounded number of attempts, not retry indefinitely: elapsed "
                + elapsedMillis + "ms");
    }

    /**
     * The recovery half: a failure that clears <em>within</em> the retry
     * budget must let the write actually succeed, not merely fail slower.
     * The source file this test's {@code tmp} names does not exist for the
     * first attempt (guaranteeing {@link Files#move} throws {@code
     * NoSuchFileException}, an {@link IOException}), and a background
     * thread creates it a few milliseconds later — comfortably inside the
     * first retry delay — so the second attempt finds it and succeeds.
     */
    @Test
    void moveIntoPlaceSucceedsOnceATransientFailureClearsWithinTheRetryBudget(@TempDir Path storageDir) throws Exception {
        Path storageFile = storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME);
        Path tmp = storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME + ".tmp");
        // tmp deliberately does not exist yet -- the first Files.move
        // attempt (source missing) throws NoSuchFileException.
        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);

        Thread delayedCreate = new Thread(() -> {
            try {
                Thread.sleep(5);
                Files.writeString(tmp, "{}");
            } catch (Exception ignored) {
                // Best-effort for this test's own fixture thread; a failure
                // here shows up as the assertion below failing instead.
            }
        }, "moveIntoPlace-test-delayed-create");
        delayedCreate.setDaemon(true);
        delayedCreate.start();

        tracker.moveIntoPlace(tmp);

        assertTrue(Files.exists(storageFile), "the move must have succeeded once the source file appeared");
        assertEquals("{}", Files.readString(storageFile));
        delayedCreate.join();
    }

    /**
     * End-to-end through the real mutating-method path (not {@code
     * moveIntoPlace} directly): a write that fails every attempt must still
     * leave the in-memory state correct (best-effort, matching {@code
     * markClaimInFlight}'s existing contract) <em>and</em> now log at warn
     * with the throwable, instead of vanishing with no trace the way it did
     * before this fix — the AV-scanner-holds-the-file-open scenario the
     * brief describes.
     */
    @Test
    void persistToDiskLogsAWarningWhenEveryMoveAttemptFails(@TempDir Path storageDir) throws Exception {
        // Constructed against a clean directory first, for the same reason
        // as moveIntoPlaceRetriesABoundedNumberOfTimesBeforeGivingUp above.
        PendingReconcileTracker tracker = new PendingReconcileTracker(storageDir);
        Path storageFile = storageDir.resolve(PendingReconcileTracker.STORAGE_FILE_NAME);
        Files.createDirectory(storageFile);
        Files.writeString(storageFile.resolve("not-empty.txt"), "x");
        CapturingAppender appender = captureWarnings();

        tracker.markClaimInFlight("sess-1");

        assertTrue(tracker.isClaimInFlight("sess-1"),
            "the in-memory state must still be correct even though persisting it to disk failed");
        assertTrue(appender.loggedWarnWithThrowable("failed to persist"),
            "a write that fails every attempt must be logged at warn with its throwable, not swallowed silently");
    }

    @Test
    void anUnresolvedClaimIsLeftForTheNextRunToReleaseNotToClaimAgain(@TempDir Path storageDir) {
        PendingReconcileTracker first = new PendingReconcileTracker(storageDir);
        first.markClaimInFlight("sess-1");
        String claimId = first.claimIdFor("sess-1");
        first.markClaimUnresolved("sess-1");
        first.clearClaimInFlight("sess-1");

        PendingReconcileTracker second = new PendingReconcileTracker(storageDir);

        assertEquals(java.util.Map.of("sess-1", claimId), second.earlierClaims());
        assertFalse(second.isClaimUnresolved("sess-1"));

        second.clear("sess-1");
        assertTrue(new PendingReconcileTracker(storageDir).earlierClaims().isEmpty());
    }

    @Test
    void claimingAgainInTheSameRunLeavesNothingToRelease(@TempDir Path storageDir) {
        PendingReconcileTracker first = new PendingReconcileTracker(storageDir);
        first.markClaimUnresolved("sess-1");
        first.markClaimInFlight("sess-1");

        assertTrue(new PendingReconcileTracker(storageDir).earlierClaims().isEmpty());
    }

    @Test
    void aClaimThatCannotBeWrittenDownIsReported(@TempDir Path dir) throws java.io.IOException {
        // A file where the directory should be, so that nothing can be written under it.
        Path blocked = java.nio.file.Files.writeString(dir.resolve("blocked"), "");

        assertFalse(new PendingReconcileTracker(blocked).markClaimInFlight("sess-1"));
        assertTrue(new PendingReconcileTracker(dir).markClaimInFlight("sess-1"));
    }
}
