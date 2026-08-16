package dev.nategriff.mmocpg;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Remembers which checkout sessions had their items successfully claimed
 * (at least one {@code /give} sent) but whose closing {@code reconcile} call
 * then failed, so a rebuilt {@code CheckoutTab} — the same {@code
 * VaultScreen} instance on a tab switch, or a brand new one on a full
 * screen close/reopen — can offer a retry of the reconcile instead of a
 * fresh, enabled Claim button that would resend every {@code /give} against
 * a session whose items the player already has. See issue #60.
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
 * building cross-restart persistence for what this needs to cover.
 *
 * <h2>Threading</h2>
 *
 * <p>Not synchronized. Every call site this mod has — {@code
 * CheckoutTab.claim}, the tab's own button-build path, and the retry
 * button's handler — runs on the render thread, the same "no second thread,
 * no edge to establish" reasoning the rest of the checkout flow's
 * render-thread-only state already relies on.
 */
public final class PendingReconcileTracker {
    /**
     * Reached from anywhere this mod's client code runs, the same way
     * {@code MmoCpgMod.LOGGER} is a plain static field rather than something
     * threaded through every constructor that might need it.
     */
    public static final PendingReconcileTracker INSTANCE = new PendingReconcileTracker();

    private final Map<String, List<VaultApiClient.LiveItemState>> pending = new HashMap<>();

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
}
