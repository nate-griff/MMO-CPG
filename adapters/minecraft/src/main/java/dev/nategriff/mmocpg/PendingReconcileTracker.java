package dev.nategriff.mmocpg;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
 * <h2>Lifetime</h2>
 *
 * <p>Deliberately process-lifetime only: held in memory, never written to
 * disk. The issue this closes scopes surviving a same-screen tab switch and
 * a full screen close/reopen (Escape, then {@code V} again) as in scope, and
 * a full game relaunch as explicitly out of scope — a relaunch getting a
 * fresh view, and in the rare case the reconcile genuinely never landed,
 * re-attempting it once more from a clean slate, is accepted as simpler than
 * building cross-restart persistence for what this needs to cover. The same
 * reasoning applies unchanged to {@link #markClaimInFlight}'s in-flight set:
 * a relaunch clears it along with everything else, which only matters if a
 * claim's confirmation was genuinely still pending at the exact moment of a
 * game crash or force-quit — an already-accepted edge case, not a new one
 * this follow-up needs to solve.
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
 */
public final class PendingReconcileTracker {
    /**
     * Reached from anywhere this mod's client code runs, the same way
     * {@code MmoCpgMod.LOGGER} is a plain static field rather than something
     * threaded through every constructor that might need it.
     */
    public static final PendingReconcileTracker INSTANCE = new PendingReconcileTracker();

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
     * Package-private: production code reaches this class through {@link
     * #INSTANCE}. A test builds its own instance instead, so a record/clear
     * in one test can never leak into another through shared static state.
     */
    PendingReconcileTracker() {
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
     */
    public void recordFailure(String sessionId, List<VaultApiClient.LiveItemState> claimedStates) {
        if (sessionId == null) {
            return;
        }
        pending.put(sessionId, claimedStates);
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
     * later retry. A no-op when there was nothing recorded (including a
     * {@code null} id), so a caller never has to check {@link
     * #pendingClaimedStates} first just to clear safely.
     */
    public void clear(String sessionId) {
        if (sessionId == null) {
            return;
        }
        pending.remove(sessionId);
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
     */
    public void markClaimInFlight(String sessionId) {
        if (sessionId == null) {
            return;
        }
        claimInFlight.add(sessionId);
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
     */
    public void clearClaimInFlight(String sessionId) {
        if (sessionId == null) {
            return;
        }
        claimInFlight.remove(sessionId);
    }
}
