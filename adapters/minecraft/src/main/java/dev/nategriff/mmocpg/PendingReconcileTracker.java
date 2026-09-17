package dev.nategriff.mmocpg;

import com.google.gson.Gson;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Remembers which checkout sessions had their items successfully claimed
 * (at least one {@code /give} sent) but whose closing {@code reconcile} call
 * then failed, so a rebuilt {@code CheckoutTab} — the same {@code
 * VaultScreen} instance on a tab switch, or a brand new one on a full
 * screen close/reopen — can offer a retry of the reconcile instead of a
 * fresh, enabled Claim button that would resend every {@code /give} against
 * a session whose items the player already has. See issue #60.
 *
 * <h2>Also tracks a claim genuinely in flight (issue #83 close/reopen follow-up)</h2>
 *
 * <p>The failure-tracking above only starts to help once a reconcile has
 * actually <em>failed</em>. It says nothing about the window <em>before</em>
 * that — while a claim's {@code give}s have been sent and its confirmation
 * read-back is still pending, the session is still {@code Active} and this
 * tracker has no entry for it at all. {@code CheckoutTab.claimRunInFlight}
 * closes that window for a rebuild of the <em>same</em> {@code CheckoutTab}
 * instance (a tab switch away and back), but a full screen close/reopen
 * constructs a genuinely new instance with its own fresh, {@code false}
 * {@code claimRunInFlight} — unaware that a <em>different</em> instance's
 * claim is still being confirmed against the same session id. Left
 * unclosed, that fresh instance's Claim button would render enabled, and
 * pressing it would dispatch a second, independent round of {@code /give}
 * commands for the same session — real item duplication, not a bookkeeping
 * artifact.
 *
 * <p>{@link #markClaimInFlight}/{@link #isClaimInFlight}/{@link
 * #clearClaimInFlight} close this the same way the failure-tracking above
 * already closes the analogous "reconcile failed" case: a small, static,
 * session-id-keyed set that survives instance boundaries because it is
 * reached through {@link #INSTANCE} rather than held as instance state.
 * Kept in this class rather than a new one for the same reason the class
 * javadoc above already gives — this is exactly the kind of small,
 * in-memory, process-lifetime tracking this class already exists for, just
 * one more fact about a session id instead of a second class with the same
 * shape.
 *
 * <p>Deliberately a <em>separate</em> {@link Set} rather than folding "in
 * flight" into the existing {@code pending} map's value (e.g. a richer
 * per-session state object unifying both facts): {@link #recordFailure},
 * {@link #pendingClaimedStates} and {@link #clear} are called from
 * call sites (issue #60's original ones) that this follow-up must not
 * disturb, and their existing signatures and return types already commit to
 * "a {@code null} list means nothing failed" as the whole contract. Adding a
 * new, independent map avoids touching any of that — {@code
 * CheckoutTab.dispatchClaim}/{@code finishClaim}/{@code addClaimButton} gain
 * three new, narrowly-scoped calls instead of the existing three methods
 * gaining new meanings or a wider return type every existing caller would
 * have to be re-checked against.
 *
 * <h2>Why a new class instead of extending {@code CheckoutSessionKeeper}</h2>
 *
 * <p>{@code CheckoutSessionKeeper} is constructed and started fire-and-forget
 * from {@code MmoCpgMod.onInitializeClient} ({@code new
 * CheckoutSessionKeeper(linkManager).start();}), with no reference kept
 * anywhere {@code CheckoutTab} could reach it. Threading one through would
 * mean touching {@code MmoCpgMod}'s initialization and {@code VaultScreen}'s
 * construction just to carry a new dependency down to the one tab that
 * needs it — a lot of blast radius for what this is: a small, in-memory
 * map with no thread, no executor and no network call of its own. A
 * dedicated class reached through a static field — the same way {@code
 * MmoCpgMod.LOGGER} is reached from anywhere in this mod — is simpler to
 * review and trivially unit-testable in isolation, which a map keyed off
 * {@code CheckoutSessionKeeper}'s constructor-injected state would not be.
 *
 * <h2>Lifetime (issue #88: disk-backed across a process restart)</h2>
 *
 * <p>Originally deliberately process-lifetime only — held in memory, never
 * written to disk — on the reasoning that a full game relaunch getting a
 * fresh view was an accepted edge case, simpler than building cross-restart
 * persistence. Issue #88 found that reasoning did not hold up: <b>any</b>
 * Alt+F4 (or crash) between a claim's {@code /give}s landing and its closing
 * reconcile finishing kills the JVM before either {@link #markClaimInFlight}
 * or a later {@link #recordFailure} can protect the *next* process — the
 * fresh instance's in-memory maps start empty, so {@code
 * CheckoutTab.addClaimButton} sees no in-flight marker and no failure
 * record, and renders a live, enabled Claim button for a session whose items
 * were already handed out. That is not a bookkeeping artifact, it is real
 * item duplication.
 *
 * <p>Both {@link #pending} and {@link #claimInFlight} are now mirrored to a
 * small Gson-serialized JSON file — {@value #STORAGE_FILE_NAME} — under the
 * same {@code <configDir>/mmocpg} directory {@link VaultConfig} and {@link
 * LinkManager} already use, one JSON object per session id per map, each
 * carrying the timestamp it was recorded at. {@link #INSTANCE} points this
 * at the real Fabric config directory; a test-constructed instance (see the
 * package-private constructors below) either stays purely in-memory (the
 * no-arg constructor, matching the historical behaviour every existing test
 * in {@code PendingReconcileTrackerTest} already relies on) or points at an
 * explicit directory of its own (typically a JUnit {@code @TempDir}) so the
 * restart-survival behaviour itself is testable without ever touching the
 * real mod's file or another test's state.
 *
 * <p>Every mutating method ({@link #markClaimInFlight}, {@link
 * #clearClaimInFlight}, {@link #recordFailure}, {@link #clear}) writes the
 * full current snapshot to disk synchronously, before returning — see
 * {@link #persistToDisk} — specifically so an Alt+F4 landing at literally
 * any instant after one of those calls returns can never lose the write:
 * there is no buffering, debouncing, or background flush to race against.
 * The write itself is temp-file-then-{@link StandardCopyOption#ATOMIC_MOVE
 * atomic move}, so a crash mid-write leaves whatever was durably persisted
 * by the *previous* successful call intact rather than a half-written,
 * corrupt file.
 *
 * <p>On construction, {@link #loadFromDisk} prunes any entry older than
 * {@link #MAX_ENTRY_AGE} rather than loading it — see that constant's own
 * javadoc for why that threshold was chosen. Without this, a session the
 * vault's own abandon sweeper already flipped to {@code Abandoned}/{@code
 * Locked} out from under this mod (which this class never learns about,
 * since nothing here talks to the vault) would otherwise sit in this file
 * forever, never looked at again by anything.
 *
 * <p>Does not protect against a wiped config directory, a different
 * machine, or a fresh mod install — those are unrelated to the reported
 * Alt+F4-then-relaunch-on-the-same-install scenario this closes. A durable,
 * vault-side "claim started" state was considered as a more bulletproof
 * alternative and explicitly deferred as a heavier future option; see the
 * issue for the tradeoff.
 *
 * <h2>Threading</h2>
 *
 * <p>Every call site for {@link #pending} and {@link #claimInFlight} used to
 * be {@code CheckoutTab.claim}/{@code dispatchClaim}/{@code finishClaim}, the
 * tab's own button-build path, and the retry button's handler — all render
 * thread, the same "no second thread, no edge to establish" reasoning the
 * rest of the checkout flow's render-thread-only state already relies on.
 * That stopped being true for both fields as of issue #73: {@code
 * CheckoutSessionKeeper.reconcileActiveSession} reads {@link
 * #isClaimInFlight} and (as of that issue's own follow-up) {@link
 * #pendingClaimedStates}/{@link #clear} from its own disconnect-handling
 * background thread, a genuine second thread with no ordering relationship to
 * the render thread that every write to either field comes from. Both are
 * backed by a concurrent collection rather than a plain one for exactly the
 * same reason — see {@link #pending} and {@link #claimInFlight}'s own javadoc
 * for the field-specific detail.
 *
 * <p>Issue #88's disk persistence adds a second shared resource — the file
 * itself — that the in-memory maps' own concurrency does nothing to protect:
 * two threads each reading the maps, building a snapshot and writing it out
 * without coordination could interleave their writes (corrupting or losing
 * one write under the other) or race two temp-file-then-move sequences
 * against the same temp filename. {@link #diskLock} closes that gap: every
 * mutating method holds it across its entire read-modify-write-to-disk
 * sequence (mutate the in-memory maps, then {@link #persistToDisk}), so the
 * two background-thread call sites named above (both of which can reach a
 * mutating method — {@link #clear} and {@link #clearClaimInFlight}) and any
 * render-thread call are never interleaved against the file.
 */
public final class PendingReconcileTracker {
    /**
     * Lives under the same {@code <configDir>/mmocpg} directory {@link
     * VaultConfig}'s {@code vault-config.json} and {@link LinkManager}'s
     * token file already use — see {@link #resolveRealStorageDir()}.
     *
     * <p>Declared here, ahead of {@link #INSTANCE}, rather than in this
     * class's otherwise-natural "on-disk shape" grouping further down —
     * see {@link #MAX_ENTRY_AGE}'s own javadoc for why the ordering itself
     * is load-bearing. This one is a compile-time constant (a {@code static
     * final String} with a constant initialiser), so the JLS inlines it at
     * every use site regardless of where it sits textually — its position
     * here is purely to keep it beside {@link #MAX_ENTRY_AGE}, which does
     * have to sit here, rather than because it needs to.
     */
    static final String STORAGE_FILE_NAME = "pending-reconcile.json";

    /**
     * How old a disk-persisted entry can be before {@link #loadFromDisk}
     * drops it instead of restoring it. Chosen comfortably longer than the
     * vault's own abandon-sweep window — {@code SweepAbandonedSessions} runs
     * every 60 seconds and flips a session to {@code Abandoned}/{@code
     * Locked} once it has been stale for 5 minutes (see {@code
     * cmd/vault/main.go}'s {@code StartAbandonSweeper} call and {@code
     * CheckoutSessionKeeper}'s own {@code HEARTBEAT_INTERVAL_SECONDS}
     * javadoc, which documents that same "60s against a 5 minute abandon
     * threshold" relationship) — so by 30 minutes any session this tracker
     * still has a {@link #claimInFlight} entry for has certainly already
     * been swept server-side one way or another, now that {@code
     * CheckoutSessionKeeper.heartbeatTick} stops heartbeating a session
     * while {@link #isClaimInFlight} reports it in flight (see that
     * method's own javadoc) rather than pinning it {@code Active}
     * indefinitely. Not tied precisely to that 5-minute figure on purpose: a
     * wide margin costs nothing (a stale file entry is harmless clutter, not
     * a correctness problem) and avoids ever pruning something a slow but
     * still-legitimate retry needs.
     *
     * <p><b>That reasoning does <em>not</em> extend to a {@link #pending}
     * (recordFailure) entry, and this threshold's application to that map
     * is a known, tracked gap (issue #116), not a second safe case.</b>
     * {@code heartbeatTick} deliberately keeps heartbeating <em>that</em>
     * session for as long as the player might still come back and press
     * "Retry closing session" (issue #60) — so a session this tracker still
     * has a {@code pending} entry for is <em>not</em> guaranteed swept
     * server-side by 30 minutes, only by however much longer the player
     * leaves it un-retried, which can easily exceed this threshold. If a
     * player leaves a failed reconcile un-retried for 30+ minutes and then
     * relaunches, this same prune drops the {@code pending} entry while the
     * session is still genuinely {@code Active} server-side with the player
     * already holding the confirmed items — and unlike an ordinary claim,
     * {@code CheckoutTab.retryReconcile} has no way to re-derive a pruned
     * entry (it reads {@link #pendingClaimedStates} as its only source),
     * so a rebuild's {@code addClaimButton} is left with neither a pending
     * entry nor an in-flight marker to justify anything but a fresh,
     * enabled Claim button — the same class of duplication {@link
     * #claimInFlight}'s own case above closes, via a longer, ordinary-play
     * window instead of a crash-timing race. This one-size-fits-both
     * threshold was kept anyway for this pass rather than given its own,
     * longer (or absent) value for {@code pending} specifically, because
     * that split is a design choice for its own task, not a one-line
     * follow-on to the {@code claimInFlight} fix above — see issue #116 for
     * the options considered. The javadoc here previously overclaimed that
     * both maps' entries were equally covered by the 30-minute reasoning,
     * which was only true by accident while {@link #isClaimInFlight} was
     * itself dead code (see this class's own commit history around issue
     * #88's fix landing broken) — that overclaim is corrected here, not
     * the underlying gap it was hiding.
     *
     * <p><b>Declared, and initialised, ahead of {@link #INSTANCE} for a
     * reason that is not merely stylistic:</b> static initialisers run in
     * textual order (JLS 12.4.2), and {@link #INSTANCE}'s own initialiser
     * calls this class's constructor, which calls {@link #loadFromDisk},
     * which reads {@link #MAX_ENTRY_AGE}. Before this field moved here (it
     * used to sit well below {@code INSTANCE} in an "on-disk shape"
     * grouping), {@code INSTANCE}'s construction ran to completion while
     * this field's own initialiser had not yet executed, so {@link
     * #loadFromDisk} read a {@code null} {@code Duration} and NPE'd on
     * {@code MAX_ENTRY_AGE.toMillis()} — silently, since {@link
     * #loadFromDisk}'s catch-all swallowed it — which meant {@link
     * #INSTANCE} could never actually load anything a previous process had
     * written, making issue #88's entire disk-persistence fix inert in a
     * real, launched game despite passing every existing disk-backed test
     * (every one of which constructs {@code new PendingReconcileTracker(tempDir)}
     * directly, entirely after class initialisation has already finished,
     * so none of them could ever have caught this). Moving this field (and
     * {@link #STORAGE_FILE_NAME} alongside it, to keep the pair together)
     * above {@link #INSTANCE} is the fix: by the time {@code INSTANCE}'s own
     * initialiser runs, this field is already populated, so {@link
     * #loadFromDisk} sees the real 30-minute value instead of {@code null}.
     * A lazy-holder indirection for {@link #INSTANCE} was considered and
     * rejected as a larger diff for the same fix — the actual bug is
     * exactly this ordering, so fixing the ordering directly is the
     * smaller, clearer change.
     */
    static final Duration MAX_ENTRY_AGE = Duration.ofMinutes(30);

    /**
     * Reached from anywhere this mod's client code runs, the same way
     * {@code MmoCpgMod.LOGGER} is a plain static field rather than something
     * threaded through every constructor that might need it.
     *
     * <p>Built through {@link #resolveRealStorageDir()} rather than the
     * plain no-arg constructor, so this one instance — and only this one —
     * is backed by the real, on-disk file (see the class javadoc's
     * "Lifetime" section). Every test-constructed instance stays exactly as
     * decoupled from disk as it always was.
     *
     * <p>Declared, and initialised, after {@link #STORAGE_FILE_NAME} and
     * {@link #MAX_ENTRY_AGE} rather than at the top of the class where a
     * reader would otherwise expect the "main" field to sit — see {@link
     * #MAX_ENTRY_AGE}'s own javadoc for why that ordering is load-bearing,
     * not cosmetic.
     */
    public static final PendingReconcileTracker INSTANCE = new PendingReconcileTracker(resolveRealStorageDir());

    /**
     * Backed by {@link ConcurrentHashMap} rather than a plain {@code HashMap}
     * — originally safe as a plain map (every call site was render-thread
     * only), but issue #73's disconnect-race follow-up added a second reader
     * and writer on {@code CheckoutSessionKeeper.reconcileActiveSession}'s own
     * background thread ({@link #pendingClaimedStates} and, on a successful
     * resend, {@link #clear}), with no ordering relationship to the render
     * thread that {@link #recordFailure} still writes from. A plain {@code
     * HashMap} gives no happens-before guarantee between those two threads —
     * a stale or, worse, structurally corrupt read under concurrent
     * modification is not merely unlikely, it is unspecified by the JLS —
     * while {@code ConcurrentHashMap} establishes one by contract, at the
     * cost of nothing behaviourally different for this class's existing
     * render-thread-only callers. Never stores a {@code null} value (the only
     * caller, {@code CheckoutTab.finishClaim}, always passes a freshly built
     * {@code ArrayList}), so {@code ConcurrentHashMap}'s null-value
     * restriction is not a concern here.
     */
    private final Map<String, List<VaultApiClient.LiveItemState>> pending = new ConcurrentHashMap<>();

    /**
     * Session ids with a claim genuinely in flight right now — see the class
     * javadoc's "Also tracks a claim genuinely in flight" section. A
     * separate {@link Set}, not folded into {@link #pending}: see that same
     * section for why.
     *
     * <p>Backed by {@link ConcurrentHashMap#newKeySet()} for the same
     * cross-thread reason {@link #pending} above now is — see that field's
     * own javadoc for the shared reasoning; this field was the first to need
     * it, in issue #73's original fix.
     */
    private final Set<String> claimInFlight = ConcurrentHashMap.newKeySet();

    /**
     * When each {@link #pending} entry was recorded ({@link
     * System#currentTimeMillis()}), mirrored to disk alongside it purely for
     * {@link #loadFromDisk}'s pruning check on a future restart — nothing in
     * this class's own in-process behaviour reads this. Kept as a companion
     * map rather than folded into {@link #pending}'s value type so {@link
     * #pending}'s existing {@code Map<String, List<VaultApiClient.LiveItemState>>}
     * shape — and therefore {@link #recordFailure}/{@link
     * #pendingClaimedStates}'s existing signatures — never has to change.
     * {@link ConcurrentHashMap} for the same cross-thread reason as {@link
     * #pending} itself.
     */
    private final Map<String, Long> pendingTimestamps = new ConcurrentHashMap<>();

    /** {@link #claimInFlight}'s analogue of {@link #pendingTimestamps} — see that field's javadoc. */
    private final Map<String, Long> claimInFlightTimestamps = new ConcurrentHashMap<>();

    /**
     * The file this instance mirrors {@link #pending}/{@link #claimInFlight}
     * to, or {@code null} if this instance is purely in-memory (the plain
     * no-arg constructor, or {@link #resolveRealStorageDir()} coming back
     * empty). Never reassigned after construction, so a null-check is a
     * one-time, immutable fact about an instance rather than something that
     * could change underneath a concurrent reader.
     */
    private final Path storageFile;

    /**
     * Guards every read-modify-write-to-disk sequence in the four mutating
     * methods below — see the class javadoc's "Threading" section for why a
     * lock is needed at all now that a second shared resource (the file)
     * exists alongside the already-concurrent {@link #pending}/{@link
     * #claimInFlight} maps.
     */
    private final ReentrantLock diskLock = new ReentrantLock();

    /** Gson is documented thread-safe for concurrent {@code toJson}/{@code fromJson} calls, so one shared instance is fine under {@link #diskLock}. */
    private final Gson gson = new Gson();

    /**
     * On-disk shape of the whole {@link #STORAGE_FILE_NAME} file — a Gson
     * round-trip of exactly {@link #pending}/{@link #pendingTimestamps} and
     * {@link #claimInFlight}/{@link #claimInFlightTimestamps}, nothing more.
     * A plain mutable holder rather than a record: {@link #persistToDisk}
     * builds one field at a time from two separate maps per side, which a
     * record's single all-args constructor makes no easier.
     */
    private static final class DiskState {
        Map<String, PendingEntry> pending = new LinkedHashMap<>();
        Map<String, Long> claimInFlight = new LinkedHashMap<>();
    }

    /** One {@link #pending} entry: {@link #recordFailure}'s exact list, plus when it was recorded (for {@link #MAX_ENTRY_AGE} pruning). */
    private static final class PendingEntry {
        long timestampMillis;
        List<VaultApiClient.LiveItemState> claimedStates;
    }

    /**
     * Package-private: production code reaches this class through {@link
     * #INSTANCE}. A test builds its own instance instead, so a record/clear
     * in one test can never leak into another through shared static state.
     *
     * <p>Delegates to {@link #PendingReconcileTracker(Path)} with a {@code
     * null} directory — purely in-memory, touching no file at all — so
     * every existing test built with this constructor keeps behaving exactly
     * as it did before issue #88's disk persistence existed.
     */
    PendingReconcileTracker() {
        this((Path) null);
    }

    /**
     * Package-private, like the no-arg constructor above, for the same
     * reason: reached directly by tests, never by production code (which
     * goes through {@link #INSTANCE}). Lets a test point a fresh instance at
     * an explicit directory — typically a JUnit {@code @TempDir} — so the
     * disk-backed restart-survival behaviour itself is testable: construct
     * one instance against a temp directory, mutate it, then construct a
     * *second*, independent instance against that same directory and confirm
     * it sees what the first one persisted. That second construction is
     * exactly what a relaunched JVM does against {@link #INSTANCE}'s real
     * directory — a fresh instance, no shared in-memory state, reading only
     * what the previous process left on disk.
     *
     * @param storageDir directory the {@link #STORAGE_FILE_NAME} file lives
     *                    (or will be created) in, or {@code null} for a
     *                    purely in-memory instance that never touches disk —
     *                    matching {@link #PendingReconcileTracker()}'s
     *                    contract exactly, since that constructor delegates
     *                    here with {@code null}.
     */
    PendingReconcileTracker(Path storageDir) {
        this.storageFile = storageDir == null ? null : storageDir.resolve(STORAGE_FILE_NAME);
        loadFromDisk();
    }

    /**
     * Resolves {@link #INSTANCE}'s real, on-disk directory — {@code
     * <configDir>/mmocpg}, the same subdirectory {@link VaultConfig} and
     * {@link LinkManager} use, via {@link FabricLoader#getConfigDir()} the
     * same way {@code MmoCpgMod.onInitializeClient} does.
     *
     * <p>Wrapped in a catch-all rather than left to throw: {@link #INSTANCE}
     * is a static field, so this runs the moment this class is first
     * touched at all — including by this class's own unit tests, which
     * (deliberately, like every other test in this suite) never bootstrap a
     * live Fabric game. {@code FabricLoader.getInstance()} itself does not
     * throw in that environment, but {@code getConfigDir()} does (the game
     * directory was never set) — caught here and degraded to {@code null},
     * i.e. {@link #INSTANCE} silently falls back to the exact same
     * process-lifetime-only, in-memory behaviour this class had before this
     * persistence layer existed, matching this mod's established
     * best-effort file-handling philosophy elsewhere ({@link
     * VaultConfig#load}, {@code LinkManager.loadSavedToken}) rather than
     * crashing class initialization outright.
     *
     * <p>The warning logged here is expected, routine noise in this class's
     * own unit tests (every one of them hits this branch, since none
     * bootstrap a real game) — but in a real, launched game this branch
     * should never fire at all. If it ever does there, it means this
     * process has silently reverted to the exact pre-#88 vulnerability
     * (a relaunch losing all memory of an in-flight or unresolved claim),
     * with no other symptom until a player hits it — so this is logged
     * rather than swallowed a second time, unlike the {@code null} return
     * itself, which still degrades gracefully rather than throwing.
     */
    private static Path resolveRealStorageDir() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve("mmocpg");
        } catch (Exception e) {
            MmoCpgMod.LOGGER.warn(
                "PendingReconcileTracker could not resolve its on-disk storage directory -- "
                    + "falling back to in-memory-only tracking for this process. If this is a real, "
                    + "launched game (not a test run), claim-in-flight/failed-reconcile state will NOT "
                    + "survive a relaunch, reopening issue #88's item-duplication risk.",
                e);
            return null;
        }
    }

    /**
     * Loads whatever {@link #persistToDisk} last wrote for {@link
     * #storageFile}, pruning any entry older than {@link #MAX_ENTRY_AGE}
     * rather than restoring it. Called once, from both constructors, before
     * either returns — so by the time {@code new PendingReconcileTracker(...)}
     * hands back an instance, that instance already reflects whatever the
     * previous process (or, for a test, a previously-constructed instance
     * pointed at the same directory) left behind.
     *
     * <p>A no-op — not an exception — when {@link #storageFile} is {@code
     * null}, the file does not exist yet (the ordinary case: nothing has
     * ever failed or been left in flight), or the file is unreadable or
     * malformed, matching {@link VaultConfig#load}'s same best-effort
     * degrade-to-empty handling for exactly the same reason: a corrupt or
     * unreadable persistence file must not prevent the mod from starting,
     * and "nothing pending, nothing in flight" is always a safe state to
     * start from — a real dupe risk needs a *false* "not in flight" to bite,
     * and this only ever degrades in that direction if the file itself is
     * already unreadable, which means whatever was in it is unrecoverable
     * either way.
     */
    private void loadFromDisk() {
        if (storageFile == null || !Files.exists(storageFile)) {
            return;
        }
        try {
            String json = Files.readString(storageFile);
            DiskState state = gson.fromJson(json, DiskState.class);
            if (state == null) {
                return;
            }
            long now = System.currentTimeMillis();
            long maxAgeMillis = MAX_ENTRY_AGE.toMillis();
            if (state.pending != null) {
                for (Map.Entry<String, PendingEntry> e : state.pending.entrySet()) {
                    PendingEntry entry = e.getValue();
                    if (entry == null || entry.claimedStates == null) {
                        continue;
                    }
                    if (now - entry.timestampMillis <= maxAgeMillis) {
                        pending.put(e.getKey(), entry.claimedStates);
                        pendingTimestamps.put(e.getKey(), entry.timestampMillis);
                    }
                }
            }
            if (state.claimInFlight != null) {
                for (Map.Entry<String, Long> e : state.claimInFlight.entrySet()) {
                    Long timestampMillis = e.getValue();
                    if (timestampMillis == null) {
                        continue;
                    }
                    if (now - timestampMillis <= maxAgeMillis) {
                        claimInFlight.add(e.getKey());
                        claimInFlightTimestamps.put(e.getKey(), timestampMillis);
                    }
                }
            }
        } catch (Exception e) {
            // Best-effort, matching VaultConfig.load: a missing, unreadable
            // or malformed file degrades to "nothing recorded" rather than
            // preventing the mod from starting. Covers IOException and
            // Gson's JsonSyntaxException alike. The file's mere absence
            // (the ordinary, expected case) is checked for above and never
            // reaches this catch at all -- so anything that does land here
            // means a file that DOES exist still failed to load, which is
            // unusual enough to be worth a warning rather than a second
            // silent swallow. Should-fix #5: this exact silence is how
            // issue #88's own fix shipped broken -- a code defect (see
            // MAX_ENTRY_AGE's javadoc), not a corrupt file, NPE'd here and
            // was never seen by anyone until live play caught it. Logged so
            // a future regression here fails loudly instead of repeating
            // that history.
            MmoCpgMod.LOGGER.warn(
                "PendingReconcileTracker failed to load " + storageFile + " -- degrading to nothing "
                    + "pending/in-flight for this process. If a claim was genuinely in flight or a "
                    + "reconcile genuinely failed before this process started, that protection is now "
                    + "lost for this session.",
                e);
        }
    }

    /**
     * Writes the full current snapshot of {@link #pending}/{@link
     * #claimInFlight} (plus their timestamp companions) to {@link
     * #storageFile}, synchronously, or does nothing at all if {@link
     * #storageFile} is {@code null}. Called by every mutating method, under
     * {@link #diskLock}, as the very last thing it does before returning —
     * see the class javadoc's "Lifetime" section for why this must be
     * synchronous rather than buffered.
     *
     * <p>Writes to a sibling {@code .tmp} file first, then {@link
     * Files#move} with {@link StandardCopyOption#ATOMIC_MOVE} into place:
     * both files live in the same directory, so the move is atomic, and a
     * process death between the temp write and the move leaves whichever
     * file {@link #storageFile} last durably held completely untouched —
     * never a half-written, corrupt one.
     *
     * <p>An {@link IOException} here (e.g. the config directory is
     * unwritable) is swallowed rather than propagated, matching this mod's
     * established file-write handling ({@link VaultConfig#writeDefault}):
     * the in-memory state this call already applied is correct and still
     * governs this process's own behaviour regardless, so a disk failure
     * degrades only a *future* restart's protection, not this run's. Unlike
     * that established handling, it is now logged at {@code warn} rather
     * than silently swallowed a second time (Should-fix #5) — this is the
     * write-side half of {@link #loadFromDisk}'s own reasoning: a
     * genuinely-durable-looking {@link #markClaimInFlight} that actually
     * never reached disk (e.g. an AV scanner briefly holding {@link
     * #storageFile} open on Windows, which surfaces as {@link
     * Files#move} throwing {@code AccessDeniedException}) is exactly
     * issue #88's vulnerability reopened, with no other symptom until a
     * relaunch loses it. {@link #moveIntoPlace} retries the specific
     * step most likely to hit a transient lock like that before this catch
     * ever sees it — see that method's own javadoc for why {@code
     * ATOMIC_MOVE} itself is never dropped as part of the retry.
     */
    private void persistToDisk() {
        if (storageFile == null) {
            return;
        }
        DiskState state = new DiskState();
        for (Map.Entry<String, List<VaultApiClient.LiveItemState>> e : pending.entrySet()) {
            PendingEntry entry = new PendingEntry();
            Long timestamp = pendingTimestamps.get(e.getKey());
            entry.timestampMillis = timestamp != null ? timestamp : System.currentTimeMillis();
            entry.claimedStates = e.getValue();
            state.pending.put(e.getKey(), entry);
        }
        for (String sessionId : claimInFlight) {
            Long timestamp = claimInFlightTimestamps.get(sessionId);
            state.claimInFlight.put(sessionId, timestamp != null ? timestamp : System.currentTimeMillis());
        }

        try {
            Path parent = storageFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = storageFile.resolveSibling(storageFile.getFileName().toString() + ".tmp");
            Files.writeString(tmp, gson.toJson(state));
            moveIntoPlace(tmp);
        } catch (IOException e) {
            MmoCpgMod.LOGGER.warn(
                "PendingReconcileTracker failed to persist " + storageFile + " after "
                    + MOVE_RETRY_ATTEMPTS + " attempt(s) -- this process's own in-memory state is still "
                    + "correct and governs its own behaviour, but a future relaunch will not see this "
                    + "write. If this keeps happening, claim-in-flight/failed-reconcile protection across "
                    + "a relaunch is degraded.",
                e);
        }
    }

    /**
     * How many times {@link #moveIntoPlace} retries a transient {@link
     * Files#move} failure before giving up. Package-private so {@code
     * PendingReconcileTrackerTest} can assert the exact bound rather than a
     * hardcoded number that could silently drift out of sync with
     * production — same convention {@code ShopTab.TRADE_POOL_SIZE} uses.
     * Three, matching {@link InventoryScanner#CONFIRM_MAX_ATTEMPTS}'s own
     * "a couple of retries, not an unbounded loop" sizing for the same kind
     * of transient-external-condition problem, chosen small on purpose: this
     * runs synchronously on whichever thread called the mutating method
     * (potentially the render thread — see the class javadoc's "Threading"
     * section), so it must stay a brief, bounded delay rather than a real
     * wait for an external condition to clear.
     */
    static final int MOVE_RETRY_ATTEMPTS = 3;

    /** Delay between {@link #moveIntoPlace} retries — see {@link #MOVE_RETRY_ATTEMPTS}'s javadoc for the render-thread constraint this is sized against. */
    private static final long MOVE_RETRY_DELAY_MILLIS = 20;

    /**
     * Moves {@code tmp} into {@link #storageFile}'s place, retrying up to
     * {@link #MOVE_RETRY_ATTEMPTS} times on an {@link IOException} before
     * giving up and rethrowing the last failure to {@link #persistToDisk}'s
     * own catch. Should-fix #5's mitigation for a transient external lock on
     * the destination — an AV scanner or a file indexer briefly holding
     * {@link #storageFile} open on Windows is the reported real-world
     * trigger, surfacing as {@code AccessDeniedException} — clearing on its
     * own within a handful of milliseconds, which an immediate retry has a
     * real chance of outlasting where a single attempt does not.
     *
     * <p><b>Always retries the same {@link StandardCopyOption#ATOMIC_MOVE}
     * move, never a non-atomic fallback (e.g. copy-then-delete).</b> The
     * whole point of the atomic move (see this class's own "Lifetime"
     * javadoc) is that a process death mid-write can never leave {@link
     * #storageFile} half-written — only ever the previous, fully-valid
     * write or the new one, nothing in between. A non-atomic fallback would
     * trade a rare, already-mitigated transient-lock failure for a
     * genuinely dangerous one: a crash mid-copy leaving a torn, malformed
     * file that {@link #loadFromDisk} would then have to fail *open* on
     * (see that method's own "safe to start from" reasoning) — silently
     * discarding a real in-flight marker or failed-reconcile record instead
     * of merely failing to persist a new one. A bounded number of retries of
     * the same safe operation is worth it; a different, unsafe operation is
     * not, no matter how rare the write side's own failure is.
     *
     * <p>Package-private, taking the already-written {@code tmp} path
     * rather than reading {@link #persistToDisk}'s own locals, so {@code
     * PendingReconcileTrackerTest} can drive the retry loop in isolation —
     * with a source/destination pair engineered to fail a known number of
     * times before succeeding, or to fail every time — without needing to
     * reproduce a real OS-level file lock, which is not portable across the
     * platforms this test suite runs on.
     */
    void moveIntoPlace(Path tmp) throws IOException {
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= MOVE_RETRY_ATTEMPTS; attempt++) {
            try {
                Files.move(tmp, storageFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (IOException e) {
                lastFailure = e;
                if (attempt == MOVE_RETRY_ATTEMPTS) {
                    break;
                }
                try {
                    Thread.sleep(MOVE_RETRY_DELAY_MILLIS);
                } catch (InterruptedException interrupted) {
                    // Re-assert rather than swallow, matching the rest of this
                    // codebase's interruption handling -- whatever owns this
                    // thread's interruption policy still needs to see it. Gives
                    // up on the retry rather than looping through an interrupt.
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw lastFailure;
    }

    /**
     * Records that {@code sessionId}'s claim sent at least one {@code /give}
     * but the closing reconcile call failed, together with the exact {@code
     * claimedStates} list {@code claim()} built for that run — a retry needs
     * that list to close the session out without re-deriving it from
     * scratch, and re-deriving it would mean re-reading {@code
     * sessionDetail}, which a failed reconcile leaves exactly as it was.
     *
     * <p>Overwrites any existing entry for the same id. That is correct, not
     * lossy: the only way to reach this method twice for one id is a retry
     * that itself fails again, and the retry always resends the same
     * recorded {@code claimedStates} rather than deriving a new list — so
     * the "new" entry is either identical to the old one or, if the caller
     * passes something else, is what should replace it, not stack behind it.
     *
     * <p>A {@code null} {@code sessionId} is a no-op rather than an
     * exception: nothing meaningful could be looked up or cleared later
     * against a key that was never valid in the first place.
     *
     * <p>Flushes to disk (see {@link #persistToDisk}) synchronously before
     * returning, under {@link #diskLock} — issue #88: a process death right
     * after this call returns must not lose the record.
     */
    public void recordFailure(String sessionId, List<VaultApiClient.LiveItemState> claimedStates) {
        if (sessionId == null) {
            return;
        }
        diskLock.lock();
        try {
            pending.put(sessionId, claimedStates);
            pendingTimestamps.put(sessionId, System.currentTimeMillis());
            persistToDisk();
        } finally {
            diskLock.unlock();
        }
    }

    /**
     * Whatever {@link #recordFailure} last recorded for {@code sessionId},
     * or {@code null} if there is nothing pending for it. {@code null} is
     * the common case: it covers both "this session's claim never failed a
     * reconcile" and "it did, but a later attempt already succeeded and
     * cleared it" — callers do not need to distinguish the two, since both
     * mean the same thing here: render the ordinary Claim button, not a
     * retry.
     */
    public List<VaultApiClient.LiveItemState> pendingClaimedStates(String sessionId) {
        return sessionId == null ? null : pending.get(sessionId);
    }

    /**
     * Removes any pending entry for {@code sessionId} — called once the
     * reconcile for it finally succeeds, whether on the original claim or a
     * later retry, <em>or</em> once the vault has told {@code CheckoutTab}
     * that no future retry could ever succeed either (Should-fix batch C,
     * #106): a reconcile answer of 409 (swept to {@code Abandoned}, items
     * already back in {@code Stored}) or 404 (the session record itself no
     * longer exists) is just as final as an outright success from this
     * tracker's point of view — in both cases there is nothing left to keep
     * pending, so {@code retryReconcile} clears the entry the same way a 200
     * would. A no-op when there was nothing recorded (including a {@code
     * null} id), so a caller never has to check {@link #pendingClaimedStates}
     * first just to clear safely.
     *
     * <p>Flushes to disk synchronously before returning, under {@link
     * #diskLock} — see {@link #recordFailure}'s matching javadoc. Removing
     * the on-disk record here matters just as much as writing one in {@link
     * #recordFailure}: a session cleared here and then re-persisted stale on
     * a later, unrelated write would otherwise look like an unresolved
     * failure again after a restart.
     */
    public void clear(String sessionId) {
        if (sessionId == null) {
            return;
        }
        diskLock.lock();
        try {
            pending.remove(sessionId);
            pendingTimestamps.remove(sessionId);
            persistToDisk();
        } finally {
            diskLock.unlock();
        }
    }

    /**
     * Records that {@code sessionId} has a claim genuinely in flight —
     * called by {@code CheckoutTab.dispatchClaim} at the exact same instant
     * it sets its own, per-instance {@code claimRunInFlight}, before the
     * first {@code /give} is sent. A {@code null} {@code sessionId} is a
     * no-op, matching {@link #recordFailure}'s reasoning: there is no key to
     * later query or clear it against.
     *
     * <p>Idempotent by construction ({@link Set#add}): the only way this
     * could be called twice for the same id without a {@link
     * #clearClaimInFlight} in between would be two independent {@code
     * CheckoutTab} instances both getting past this point for the same
     * session, which is exactly what this method exists to make
     * unreachable — {@code dispatchClaim} checks {@link #isClaimInFlight}
     * first and refuses before ever reaching this call.
     *
     * <p>Flushes to disk synchronously before returning, under {@link
     * #diskLock} — this is the call issue #88 exists for: it is the one
     * made right before the first {@code /give} is dispatched, so it must be
     * durable on disk before that {@code /give} can possibly land, not just
     * in memory.
     */
    public void markClaimInFlight(String sessionId) {
        if (sessionId == null) {
            return;
        }
        diskLock.lock();
        try {
            claimInFlight.add(sessionId);
            claimInFlightTimestamps.put(sessionId, System.currentTimeMillis());
            persistToDisk();
        } finally {
            diskLock.unlock();
        }
    }

    /**
     * Whether {@code sessionId} has a claim genuinely in flight right now —
     * checked by {@code CheckoutTab.dispatchClaim} (before dispatching, so a
     * second, independent instance cannot start a second round of {@code
     * /give}s) and by {@code addClaimButton} (before deciding what button to
     * build, so a fresh instance from a close/reopen offers a disabled,
     * honestly-worded button instead of an enabled one). {@code false} for a
     * {@code null} {@code sessionId} — never a valid key, so never "in
     * flight" — matching {@link #pendingClaimedStates}' same null handling.
     */
    public boolean isClaimInFlight(String sessionId) {
        return sessionId != null && claimInFlight.contains(sessionId);
    }

    /**
     * Removes {@code sessionId} from the in-flight set — called by {@code
     * CheckoutTab.finishClaim} unconditionally, at the same point {@code
     * claimRunInFlight} itself is unconditionally cleared, regardless of
     * whether the run's reconcile succeeded or failed. Composes correctly
     * with {@link #recordFailure}/{@link #clear} by construction: {@code
     * finishClaim} calls one of those <em>before</em> this method, so a run
     * that failed its reconcile leaves {@code sessionId} present in {@link
     * #pending} (read by {@link #pendingClaimedStates} as "needs a retry")
     * and absent from {@link #claimInFlight} (read by {@link
     * #isClaimInFlight} as "not in flight anymore") at the same time —
     * exactly the "failed, here's what to retry" state {@link
     * #recordFailure} already produces on its own, not a third, conflicting
     * state. A run that succeeded leaves {@code sessionId} absent from both
     * sets — nothing pending, nothing in flight, exactly {@link #clear}'s
     * existing "nothing to see here" state. A no-op when {@code sessionId}
     * was never marked (including a {@code null} id), matching {@link
     * #clear}'s same no-op-is-safe reasoning.
     *
     * <p>Flushes to disk synchronously before returning, under {@link
     * #diskLock} — see {@link #markClaimInFlight}'s matching javadoc.
     */
    public void clearClaimInFlight(String sessionId) {
        if (sessionId == null) {
            return;
        }
        diskLock.lock();
        try {
            claimInFlight.remove(sessionId);
            claimInFlightTimestamps.remove(sessionId);
            persistToDisk();
        } finally {
            diskLock.unlock();
        }
    }
}
