package dev.nategriff.mmocpg;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Keeps a claimed session that could not be closed alive until the player
 * retries, and returns an unclaimed session's items when they leave the world.
 *
 * <h2>What this is protecting against</h2>
 *
 * <p>The vault runs an abandon sweeper ({@code vault-worker/src/sweep.ts}, on a
 * 60s tick). A session that has
 * heartbeated or been claimed, and then goes quiet for 5 minutes, is flipped to
 * {@code Abandoned} and every item it holds is put into {@code Locked}, a state
 * only an administrator can release. A session that never did either returns
 * its items to {@code Stored} after an hour.
 *
 * <ul>
 *   <li><b>Claimed, but the closing reconcile failed.</b> The player holds the
 *       items, so the periodic heartbeat keeps the session {@code Active} until
 *       they press "Retry closing session". If contact is lost for so long
 *       that the vault gives the session up anyway, no tab shows it any more,
 *       so {@link #heartbeatTick} delivers the recorded report itself. The
 *       vault applies it to the items it still has {@code Locked}.</li>
 *   <li><b>Not claimed.</b> Never heartbeated: nothing is given without a claim
 *       the vault accepted, so returning the items after an hour is right, and
 *       a heartbeat would only turn a later crash into {@code Locked} items. A
 *       player who leaves the world gets the items back at once, because {@link
 *       #onDisconnect} reconciles the session.</li>
 * </ul>
 *
 * <h2>The third window: disconnecting mid-claim (issue #73)</h2>
 *
 * <p>The "instead of the claim" reasoning above assumes the session really
 * was never claimed — nothing was given to the player, so returning
 * everything to {@code Stored} is accurate. That assumption breaks the
 * instant a claim has actually started: {@code CheckoutTab.dispatchClaim}
 * (issue #83) sends every {@code /give} command up front and only reconciles
 * once its own read-back has confirmed which ones landed, a chain that runs
 * partly on a real-time delay and partly as tasks queued onto the render
 * thread. A disconnect landing inside that window — the player closes the
 * game or the connection drops in the second or so between the {@code
 * /give}s going out and {@code CheckoutTab.finishClaim} getting to call its
 * own {@code closeSession} — used to have {@link #reconcileActiveSession}
 * reconcile with an empty item list regardless, exactly as if nothing had
 * been claimed. The vault would return those items to {@code Stored} while
 * the player already held them physically: real duplication, not a
 * bookkeeping artifact.
 *
 * <p>That window has two distinct shapes, and {@link #reconcileActiveSession}
 * now covers both:
 *
 * <ul>
 *   <li><b>The claim is still being confirmed.</b> {@code finishClaim} has not
 *       run at all yet — {@code closeSession} has not even been attempted.
 *       {@link #reconcileActiveSession} checks {@link
 *       PendingReconcileTracker#isClaimInFlight} — the same static,
 *       cross-instance marker issue #83 built for its own close/reopen race —
 *       and skips the reconcile entirely when it reports true, since there is
 *       no confirmed item list yet to report instead.</li>
 *   <li><b>The claim was confirmed but its own close failed.</b> {@code
 *       finishClaim} ran {@code closeSession} with the real, read-back-confirmed
 *       item states, but that reconcile call itself failed (a timeout, a
 *       transient vault 5xx, ...). {@code finishClaim} clears {@code
 *       claimInFlight} unconditionally regardless of how {@code closeSession}
 *       went, so {@code isClaimInFlight} alone cannot see this case — it
 *       reads {@code false} here even though the session is exactly as
 *       unresolved as the case above. {@link #reconcileActiveSession} checks
 *       {@link PendingReconcileTracker#pendingClaimedStates} for this instead
 *       (the same failure record {@code addClaimButton}'s "Retry closing
 *       session" button already reads) and, when it is non-null, resends
 *       those exact recorded states rather than an empty list — completing
 *       what {@code closeSession} failed to do, using data already known
 *       correct, instead of merely avoiding corrupting it.</li>
 * </ul>
 *
 * <p>Either branch trades a duplication risk for a strictly safer one when it
 * cannot fully resolve the session: on a failure, the session is left {@code
 * Active} and un-reconciled, so the worst case is the abandon sweeper Locking
 * it five minutes later — a real but contained loss, recoverable only by
 * manual admin action in Phase 1's current scope, not an at-will duplication
 * vector. See {@link #onDisconnect}'s own javadoc for the honest limits of
 * whether {@code CheckoutTab}'s own reconcile gets a chance to run to
 * completion instead — it does when the player merely quits to the title
 * screen (the render thread keeps ticking), and it may not when the game
 * window itself closes (nothing drains the render-thread task queue once the
 * main loop stops).
 *
 * <p>The two new calls above ({@link PendingReconcileTracker#pendingClaimedStates}
 * and, on success, {@link PendingReconcileTracker#clear}) run on {@link
 * #reconcileActiveSession}'s disconnect-handling background thread, exactly
 * like {@link PendingReconcileTracker#isClaimInFlight} already does. {@code
 * PendingReconcileTracker}'s {@code pending} map (which both of these read
 * and write) is backed by a {@code ConcurrentHashMap} for exactly that
 * reason — the same fix already applied to {@code claimInFlight} in issue
 * #73's original fix, extended to cover this follow-up's own new cross-thread
 * access. See {@code PendingReconcileTracker}'s own "Threading" javadoc for
 * the full reasoning.
 *
 * <h2>Why both calls report an empty item list</h2>
 *
 * <p>{@code heartbeat} and {@code reconcile} both take a list of <em>live</em>
 * item states, which is how {@code CheckoutTab} tells the vault what a claim
 * actually handed over. Neither path here has any such state to report: nothing
 * has been given to the player yet, so there is nothing in the world whose
 * durability or quantity could have diverged from what the vault already
 * believes. The empty list is not a shortcut, it is the accurate report, and the
 * Go handlers read it as exactly that:
 *
 * <ul>
 *   <li>{@code Heartbeat} with {@code "items": []} — {@code validateSessionItemStates}
 *       passes trivially, {@code applyLiveState} is a no-op loop, and
 *       {@code UpdateCheckoutSessionHeartbeat} still bumps {@code last_heartbeat_at}.
 *       A content-free "still alive" ping, which is all this needs.</li>
 *   <li>{@code Reconcile} with {@code {"items": []}} — every item the session
 *       holds falls into the handler's "everything else" branch and is returned
 *       to {@code Stored}, and the session is marked {@code Reconciled}. That is
 *       the right answer for "the player quit, give back whatever was still
 *       checked out": the items never reached them, so they belong back in the
 *       vault, not consumed. It is the same call {@code CheckoutTab.claim} makes
 *       when every item was skipped, for the same reason.</li>
 * </ul>
 *
 * <h2>Threading</h2>
 *
 * <p>The heartbeat follows {@link LinkManager}'s precedent: a single-threaded,
 * daemon {@code ScheduledExecutorService} running entirely off the render
 * thread. That is appropriate here for the same reason it is there — these are
 * pure HTTP calls with no game-state interaction at all: no player inventory, no
 * rendering, no widgets, so there is nothing that has to be marshalled back.
 *
 * <p>Unlike {@code LinkManager}, there is deliberately <b>no generation epoch</b>
 * here. That guard exists there because a link attempt can be superseded — by
 * {@code unlink()} or a re-entrant {@code startLinking()} — and a stale poll task
 * holding a response could otherwise clobber the newer flow's state. This class
 * has no equivalent concept: it is started exactly once at mod init and runs for
 * the life of the process, it never restarts, and it writes no shared state for a
 * stale task to overwrite. Adding a generation counter would be machinery
 * guarding against a situation that cannot arise.
 */
public class CheckoutSessionKeeper {
    /** The only game this adapter speaks for; matches {@code CheckoutTab}/{@code ShopTab}. */
    private static final String GAME_ID = "minecraft";

    /**
     * Matches the vault's own sweep-check interval. There is no reason to ping
     * faster than the sweeper looks, and at 60s against a 5 minute abandon
     * threshold a missed tick — or three — still leaves the session comfortably
     * alive, which is what makes {@link #heartbeatTick}'s swallow-and-continue
     * failure handling a sound trade rather than a shrug.
     */
    private static final long HEARTBEAT_INTERVAL_SECONDS = 60;

    /**
     * Ceiling on how long a disconnect will wait for the vault before giving up
     * — see {@link #onDisconnect} for why the wait exists at all and why this
     * number rather than {@code VaultApiClient}'s own timeouts.
     */
    private static final long DISCONNECT_BUDGET_SECONDS = 5;

    /**
     * "No active session." The vault's {@code Active} handler 404s when the
     * player has nothing checked out, which is the ordinary case on nearly every
     * heartbeat tick and most disconnects — not an error, and specifically not
     * something to log about. Same status code {@code CheckoutTab.build} singles
     * out for the same reason.
     */
    private static final int HTTP_NOT_FOUND = 404;

    private final LinkManager linkManager;

    /**
     * Sessions whose report the linked vault will not take now: it does not know
     * them, another game holds the claim, or it calls the report wrong. The
     * reports are kept, because they may belong to another vault or account, but
     * not sent again until the game restarts.
     */
    private final Set<String> notSentAgain = ConcurrentHashMap.newKeySet();

    public CheckoutSessionKeeper(LinkManager linkManager) {
        this.linkManager = linkManager;
    }

    /**
     * Starts the heartbeat loop and registers the disconnect hook. Called once,
     * from {@code MmoCpgMod.onInitializeClient}.
     *
     * <p>The executor is created here rather than in the constructor so that
     * simply constructing a keeper — which is what the tests do — spawns no
     * thread and registers no Fabric event.
     *
     * <p>Daemon thread, so it cannot hold the JVM open after the player quits;
     * and there is no shutdown path because there is nothing to shut down for.
     * Unlike {@code LinkManager}'s per-attempt poll loop this is a start-once,
     * run-forever service, and the process ending is its only terminal event.
     */
    public void start() {
        ScheduledExecutorService heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mmocpg-session-heartbeat");
            t.setDaemon(true);
            return t;
        });
        heartbeatExecutor.scheduleAtFixedRate(
            this::heartbeatTick,
            HEARTBEAT_INTERVAL_SECONDS,
            HEARTBEAT_INTERVAL_SECONDS,
            TimeUnit.SECONDS);

        // Fires on leaving any world or server, the integrated singleplayer one
        // included — which is exactly the "player quit without claiming" case,
        // since in singleplayer the client still tears down a real connection.
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> onDisconnect());
    }

    /**
     * One heartbeat: pings the vault if, and only if, the open session is one
     * whose items this install has given out but not yet closed, i.e. {@link
     * PendingReconcileTracker#pendingClaimedStates} has a record for it, or one
     * whose claim the vault may have recorded without this process learning of
     * it ({@link PendingReconcileTracker#isClaimUnresolved}).
     *
     * <p>An unclaimed session is left alone (see the class javadoc). So is one
     * with a claim in flight: the claim itself counted as a heartbeat, and if
     * this process never finishes it, the sweeper has to be able to reclaim the
     * session.
     *
     * <p>Then it sends the report of every other session that has one (see
     * {@link #deliverLateReports}).
     *
     * <p><b>This method must not throw.</b> {@code scheduleAtFixedRate} cancels
     * all future executions of a task that throws, and does so silently: a single
     * transient failure would otherwise stop the heartbeat for the rest of the
     * session, which is precisely the outcome this class exists to prevent. Hence
     * the catch-all, and hence failures are logged at {@code debug} rather than
     * surfaced — a vault that is down produces one of these every 60 seconds, and
     * at any louder level that is log spam about a condition the player already
     * knows about from every other tab.
     *
     * <p>Package-private so {@code CheckoutSessionKeeperTest} can drive a tick
     * directly instead of waiting a real minute on a real scheduler. Same
     * testability concession {@code ShopTab}'s executor-injection constructor and
     * {@code CheckoutTab.buildGiveCommand}'s widened visibility take.
     */
    void heartbeatTick() {
        // The active session may be the server's, and its heartbeats are too.
        if (ServerGateway.active()) {
            return;
        }
        if (linkManager.getState() != LinkManager.State.LINKED) {
            // Not linked yet (or unlinked since): there is no token to
            // authenticate with, so there is nothing this could ask about.
            return;
        }
        // Built fresh per tick rather than cached, because the token can change
        // underneath us — an unlink/relink between ticks would leave a cached
        // client authenticating as nobody. Once a minute this costs nothing.
        VaultApiClient client = linkManager.buildClient();
        try {
            String activeId = null;
            try {
                VaultApiClient.SessionResponse session = client.getActiveSession(GAME_ID);
                if (!hasId(session)) {
                    // A 2xx with an unusable body: Gson hands back null for an empty
                    // body and leaves an absent field null, so the id is not assumed
                    // present just because the call did not throw. Same guard
                    // CheckoutTab.build applies to the same response.
                    return;
                }
                activeId = session.id();
                if (PendingReconcileTracker.INSTANCE.pendingClaimedStates(activeId) != null
                        || PendingReconcileTracker.INSTANCE.isClaimUnresolved(activeId)) {
                    client.heartbeat(activeId, List.of(), PendingReconcileTracker.INSTANCE.claimIdFor(activeId));
                }
            } catch (VaultApiClient.VaultApiException e) {
                // A refused heartbeat must not hold up the reports of other
                // sessions. A failed lookup must: the active one is unknown.
                if (activeId == null && e.statusCode != HTTP_NOT_FOUND) {
                    throw e;
                }
                if (activeId != null) {
                    MmoCpgMod.LOGGER.debug("checkout session heartbeat failed", e);
                }
            }
            deliverLateReports(client, activeId);
            releaseEarlierClaims(client);
        } catch (InterruptedException e) {
            // Re-assert rather than swallow, matching the rest of this package —
            // whatever owns this thread's interruption policy still needs it.
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            MmoCpgMod.LOGGER.debug("checkout session heartbeat failed", e);
        }
    }

    /**
     * Sends the recorded report of every session but the active one, which the
     * player retries from the Checkout tab. The vault either still has such a
     * session's items {@code Locked} and settles them from the report, or
     * answers that there is nothing left to settle. Only those two answers end
     * the record; after anything else it stays for the next tick. Sending a
     * report the vault already has is harmless.
     */
    private void deliverLateReports(VaultApiClient client, String activeId) throws InterruptedException {
        PendingReconcileTracker tracker = PendingReconcileTracker.INSTANCE;
        for (String sessionId : tracker.pendingSessionIds()) {
            List<VaultApiClient.LiveItemState> states = tracker.pendingClaimedStates(sessionId);
            if (sessionId.equals(activeId) || states == null || notSentAgain.contains(sessionId)) {
                continue;
            }
            try {
                client.reconcile(sessionId, states, tracker.claimIdFor(sessionId));
                tracker.clear(sessionId);
                MmoCpgMod.LOGGER.info("told the vault what arrived from checkout session {}", sessionId);
            } catch (VaultApiClient.VaultApiException e) {
                if (e.isAbandonedSession()) {
                    tracker.clear(sessionId);
                    MmoCpgMod.LOGGER.warn("the vault gave up checkout session {} and no longer accepts what arrived "
                        + "from it; an administrator can settle anything still locked", sessionId);
                } else {
                    // 409 here is "claimed by another game client": stop, as for 400 (CON-7).
                    if (e.statusCode == HTTP_NOT_FOUND || e.statusCode == 409 || e.statusCode == 400) {
                        notSentAgain.add(sessionId);
                    }
                    MmoCpgMod.LOGGER.debug("late report for checkout session {} failed", sessionId, e);
                }
            } catch (IOException e) {
                MmoCpgMod.LOGGER.debug("late report for checkout session {} failed", sessionId, e);
            }
        }
    }

    /**
     * Releases the claims an earlier run of the game asked for, or tried to
     * release, without hearing back. Nothing was given under them, so their
     * items go back to the vault, also if the vault has Locked them since.
     */
    private void releaseEarlierClaims(VaultApiClient client) throws InterruptedException {
        PendingReconcileTracker tracker = PendingReconcileTracker.INSTANCE;
        for (Map.Entry<String, String> claim : tracker.earlierClaims().entrySet()) {
            String sessionId = claim.getKey();
            // A report or a claim under way settles the session itself.
            if (tracker.pendingClaimedStates(sessionId) != null || tracker.isClaimInFlight(sessionId)
                    || notSentAgain.contains(sessionId)) {
                continue;
            }
            try {
                client.reconcile(sessionId, List.of(), claim.getValue());
                tracker.clear(sessionId);
                MmoCpgMod.LOGGER.info("returned the items of unfinished checkout session {}", sessionId);
            } catch (VaultApiClient.VaultApiException e) {
                // Abandoned under another claim id, or claimed by another game: nothing of ours is left.
                if (e.isAbandonedSession() || e.statusCode == 409) {
                    tracker.clear(sessionId);
                } else if (e.statusCode == HTTP_NOT_FOUND) {
                    notSentAgain.add(sessionId);
                }
            } catch (IOException e) {
                MmoCpgMod.LOGGER.debug("could not release checkout session {}", sessionId, e);
            }
        }
    }

    /**
     * Returns an unclaimed session's items to the vault as the player leaves.
     *
     * <p>This deliberately does a <em>fresh</em> active-session lookup rather
     * than reusing anything {@link #heartbeatTick} saw. The two paths share no
     * mutable state on purpose: a cached session id could be up to a minute stale
     * (already claimed through {@code CheckoutTab}, and so already
     * {@code Reconciled}), and coupling them would mean a bug in one could only
     * be reasoned about by reasoning about the other. One extra GET on an event
     * that happens a handful of times per play session is a cheap price for two
     * independently-correct code paths.
     *
     * <h2>Why this blocks the caller, and why only for so long</h2>
     *
     * <p>{@code DISCONNECT} fires on whichever thread wins Fabric's
     * {@code AbstractNetworkAddon} CAS gate — either a Netty event-loop thread
     * (the common case for a normal quit, since {@code Connection.disconnect}
     * closes the channel synchronously before the render-thread copy of the
     * hook would run) or the render thread itself, never both. Neither is a
     * thread this mod can afford to leave hanging: both are daemon threads
     * Minecraft itself depends on to keep tearing the connection down, and the
     * obvious alternative — dispatch the reconcile to a background thread and
     * return immediately — is wrong for the case that matters most regardless
     * of which one fires. Leaving a world usually returns the player to the
     * title screen, where a background thread would have all the time it
     * needs; but closing the game window from in-game disconnects and then
     * tears the JVM down directly behind it, and a daemon thread mid-request
     * there is simply killed. Fire-and-forget would therefore miss exactly the
     * players least likely to come back and fix it by hand.
     *
     * <p>So the work is waited on — but through a {@code Future} with an explicit
     * budget rather than inline, because the wait has to be bounded. The failure
     * mode that motivates this is a vault that has accepted the TCP connection
     * and then gone silent: {@code VaultApiClient}'s 3s connect timeout does not
     * apply to it (the connect succeeded), so {@code VaultApiClient.REQUEST_TIMEOUT}
     * is what would end it, twice over if the lookup is what hangs and again if
     * the reconcile does — a full minute of frozen client on the way out of a
     * world (issue #46 widened that budget from 15s to 30s once a real,
     * non-localhost deployment showed 15s was tight; see its javadoc), which is
     * indistinguishable from a crash either way. {@value #DISCONNECT_BUDGET_SECONDS}
     * seconds is three orders of magnitude above a healthy localhost round trip
     * and still above the connect timeout, so it never cuts short a call that was
     * going to succeed *on localhost*; when it does fire, the abandon sweeper
     * remains the fallback, which is the same safety net that covers an outright
     * unreachable vault. Issue #46 also found the vault is not always localhost
     * in practice (a reverse-proxied deployment with no connection reuse) — if a
     * disconnect-time reconcile is ever seen relying on the sweeper fallback more
     * than expected against such a deployment, this 5s figure, not just
     * {@code VaultApiClient}'s timeouts, is the other place sized against a
     * "localhost" assumption that may need revisiting.
     *
     * <p>The one-shot executor is created per disconnect rather than shared with
     * the heartbeat's, so a heartbeat tick already blocked on that same silent
     * vault cannot make the reconcile queue behind it and burn its whole budget
     * without ever being issued.
     *
     * <p>Package-private for the same reason as {@link #heartbeatTick}: so a test
     * can drive the disconnect path without a running game to fire the event.
     */
    void onDisconnect() {
        // The server closes its own sessions. Closing one from here could return items it has given out.
        if (ServerGateway.active()) {
            return;
        }
        if (linkManager.getState() != LinkManager.State.LINKED) {
            return;
        }
        ExecutorService oneShot = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mmocpg-session-disconnect");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<?> pending = oneShot.submit(this::reconcileActiveSession);
            pending.get(DISCONNECT_BUDGET_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            MmoCpgMod.LOGGER.debug("gave up waiting on the disconnect reconcile; the vault did not answer in time", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            MmoCpgMod.LOGGER.debug("disconnect reconcile failed", e);
        } finally {
            // Interrupts the task if the budget ran out. java.net.http's blocking
            // send() honours interruption promptly, so this actually releases the
            // thread rather than leaving it parked on a dead socket.
            oneShot.shutdownNow();
        }
    }

    /**
     * The disconnect path's actual work, run on the one-shot executor. Swallows
     * everything for the same reason {@code CheckoutTab.closeSession} does:
     * best-effort is all that is available here. If the vault is unreachable at
     * the moment the player quits there is nothing more this could do, and the
     * abandon sweeper still catches the session either way — five minutes later
     * and with a worse outcome, but caught.
     */
    private void reconcileActiveSession() {
        VaultApiClient client = linkManager.buildClient();
        try {
            VaultApiClient.SessionResponse session = client.getActiveSession(GAME_ID);
            if (!hasId(session)) {
                return;
            }
            String sessionId = session.id();

            // Issue #73 follow-up: a claim that already sent its /give commands
            // reaches this method through one of two, mutually exclusive
            // PendingReconcileTracker states (see that class's own javadoc for
            // why a session can never be in both at once) — checked in this
            // order for readability, not because the order affects correctness:
            //
            //   1. pendingClaimedStates(sessionId) != null: CheckoutTab.finishClaim
            //      already confirmed these items landed (a read-back, before
            //      closeSession was ever attempted) and tried to close the
            //      session with them, but that closeSession call itself failed
            //      (a timeout, a transient 5xx, ...) and recorded the confirmed
            //      states here instead — see PendingReconcileTracker.recordFailure.
            //      finishClaim always clears claimInFlight unconditionally, even
            //      on this failure path, so by the time a disconnect reaches
            //      this method the claim is no longer "in flight" by that
            //      flag's definition, even though it is exactly as unresolved as
            //      the in-flight case below. Resend the recorded, already-
            //      confirmed states rather than an empty list, which actually
            //      completes what closeSession failed to do instead of merely
            //      avoiding corrupting it.
            //   2. isClaimInFlight(sessionId): the claim's /give commands are
            //      still being confirmed and finishClaim/closeSession has not
            //      run yet at all.
            //
            // Both cases share the same underlying danger an empty-list
            // reconcile creates: the vault's Reconcile handler (sessions.go)
            // treats "reported nothing" as "return every item the session holds
            // to Stored," including items the player already has physically via
            // /give but that have not been (or could not be) reported yet — the
            // vault would believe those items are available again while a live
            // copy already sits in the player's inventory. Real duplication,
            // not a bookkeeping race.
            List<VaultApiClient.LiveItemState> failedCloseStates =
                PendingReconcileTracker.INSTANCE.pendingClaimedStates(sessionId);
            if (failedCloseStates != null) {
                // Same reconcile call closeSession itself would have made, with
                // the same known-correct (already read-back-confirmed) states —
                // this is not a guess at what to resend. If it succeeds, clear
                // the failure record: it is now stale (the session is Reconciled,
                // not merely retried) and leaving it would keep offering a
                // rebuilt CheckoutTab's "Retry closing session" button for a
                // session that no longer exists to retry against. If it throws,
                // control falls into the catch blocks below and the record is
                // deliberately left in place — the abandon sweeper remains the
                // fallback, same as any other disconnect-time reconcile failure.
                client.reconcile(sessionId, failedCloseStates, PendingReconcileTracker.INSTANCE.claimIdFor(sessionId));
                PendingReconcileTracker.INSTANCE.clear(sessionId);
                return;
            }
            if (PendingReconcileTracker.INSTANCE.isClaimInFlight(sessionId)) {
                // CheckoutTab.claim's confirm-then-reconcile chain (issue #83)
                // has already sent this session's /give commands and is still
                // waiting on its own read-back confirmation and closing
                // reconcile call — see PendingReconcileTracker's "What it
                // tracks" section for why that is exactly what this flag
                // means. Unlike the failedCloseStates case above,
                // there is no confirmed item list to resend yet — closeSession
                // has not even been attempted for this run — so the only safe
                // move is the same one that case falls back to on its own
                // failure: skip the reconcile entirely.
                //
                // Skipping this call leaves the session Active and
                // un-reconciled. That is a strictly safer failure mode: the
                // worst case is the abandon sweeper Locking this session's
                // items five minutes from now (a real but contained loss,
                // recoverable only by manual admin action in Phase 1's
                // current scope) rather than an at-will duplication vector.
                // The claim run's own finishClaim still reconciles this
                // session with the real, confirmed item states once its
                // chain completes — when it gets the chance to; see this
                // class's own onDisconnect javadoc and issue #73's report
                // for the honest limits of when that chance actually comes.
                MmoCpgMod.LOGGER.debug(
                    "skipping disconnect reconcile for session {} -- a claim is still in flight for it", sessionId);
                return;
            }
            // Without a claim id the vault refuses this if anyone has claimed
            // the session by the time it arrives: another game window, or this
            // one after rejoining. Only a claim whose answer was lost needs the
            // id, because the vault may have recorded it.
            String claimId = PendingReconcileTracker.INSTANCE.isClaimUnresolved(sessionId)
                ? PendingReconcileTracker.INSTANCE.claimIdFor(sessionId) : null;
            client.reconcile(sessionId, List.of(), claimId);
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode != HTTP_NOT_FOUND) {
                MmoCpgMod.LOGGER.debug("disconnect reconcile failed", e);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            MmoCpgMod.LOGGER.debug("disconnect reconcile failed", e);
        }
    }

    /** Gson leaves an omitted field null, so neither the envelope nor its id is trusted. */
    private static boolean hasId(VaultApiClient.SessionResponse session) {
        return session != null && session.id() != null && !session.id().isEmpty();
    }
}
