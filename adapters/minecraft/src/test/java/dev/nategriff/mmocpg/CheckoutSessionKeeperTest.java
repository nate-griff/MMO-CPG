package dev.nategriff.mmocpg;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the two halves of {@link CheckoutSessionKeeper}: the periodic
 * heartbeat that stops the vault's abandon sweeper from Locking a claimed session
 * whose close failed, and the disconnect reconcile that hands an
 * unclaimed session's items back when they quit instead.
 *
 * <p>Nothing here is mocked. The keeper talks to a real {@link HttpServer}
 * standing in for the vault, the same fake-server pattern {@code LinkManagerTest}
 * uses — which matters more than usual for this class, because the properties
 * under test are about what actually goes on the wire (an <em>empty</em> items
 * list, to the right route, exactly once) and about behaviour under a vault that
 * misbehaves at the transport level, neither of which a mocked client can
 * demonstrate.
 *
 * <p>The scheduler itself is not exercised. {@code start()} would spawn a real
 * 60s-interval executor and register a Fabric event that needs a running game, so
 * the tests drive {@code heartbeatTick()} and {@code onDisconnect()} through the
 * package-private seam instead — the same accommodation {@code ShopTab} makes for
 * its executors.
 */
class CheckoutSessionKeeperTest {
    private static final String ACTIVE_PATH = "/api/players/me/sessions/active";
    private static final String SESSION_ID = "sess-abc123";
    private static final String ACTIVE_BODY =
        "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}";

    private HttpServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** A keeper wired to the fake vault, already linked (so it has a token to use). */
    private CheckoutSessionKeeper linkedKeeper(Path configDir, String baseUrl) throws IOException {
        LinkManager linkManager = new LinkManager(configDir, baseUrl);
        linkManager.saveToken("test-adapter-token");
        assertEquals(LinkManager.State.LINKED, linkManager.getState());
        return new CheckoutSessionKeeper(linkManager);
    }

    private void respond(String path, int status, String json) {
        server.createContext(path, exchange -> {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
    }

    /** Records every request body sent to {@code path} and how many arrived. */
    private AtomicInteger recordAt(String path, AtomicReference<String> lastBody) {
        AtomicInteger hits = new AtomicInteger();
        server.createContext(path, exchange -> {
            hits.incrementAndGet();
            try (InputStream in = exchange.getRequestBody()) {
                lastBody.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        return hits;
    }

    private AtomicInteger countAt(String path, int status, String json) {
        AtomicInteger hits = new AtomicInteger();
        server.createContext(path, exchange -> {
            hits.incrementAndGet();
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        return hits;
    }

    /** Nothing was given, and no claim id: the vault refuses it if anyone has claimed the session by then. */
    private static void assertEmptyReconcile(String body) {
        assertTrue(body.contains("\"items\":[]"), body);
        assertFalse(body.contains("claimId"), body);
    }

    // --- heartbeat ------------------------------------------------------------

    /**
     * A heartbeat would turn an unclaimed session into one the sweeper Locks when
     * the game crashes. Without one, its items go back to the vault.
     */
    @Test
    void heartbeatTickLeavesAnUnclaimedSessionAlone(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> heartbeatBody = new AtomicReference<>();
        AtomicInteger heartbeats = recordAt("/api/sessions/" + SESSION_ID + "/heartbeat", heartbeatBody);

        linkedKeeper(configDir, baseUrl()).heartbeatTick();

        assertEquals(0, heartbeats.get());
    }

    /**
     * The common case: the player has nothing checked out, the vault's
     * {@code Active} handler 404s, and that is not an error. A tick that treated
     * it as one would throw out of the scheduled task and — since
     * {@code scheduleAtFixedRate} silently cancels a task that throws — stop the
     * heartbeat for the rest of the session.
     */
    @Test
    void heartbeatTickIsANoOpWhenThereIsNoActiveSession(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 404, "no active session");
        AtomicReference<String> heartbeatBody = new AtomicReference<>();
        AtomicInteger heartbeats = recordAt("/api/sessions/" + SESSION_ID + "/heartbeat", heartbeatBody);

        CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
        assertDoesNotThrow(keeper::heartbeatTick);

        assertEquals(0, heartbeats.get());
    }

    /** Before linking there is no token to authenticate with, so nothing should be asked. */
    @Test
    void heartbeatTickDoesNotCallTheVaultBeforeLinking(@TempDir Path configDir) {
        AtomicInteger activeLookups = countAt(ACTIVE_PATH, 200, ACTIVE_BODY);
        LinkManager notLinked = new LinkManager(configDir, baseUrl());
        assertEquals(LinkManager.State.NOT_LINKED, notLinked.getState());

        assertDoesNotThrow(new CheckoutSessionKeeper(notLinked)::heartbeatTick);

        assertEquals(0, activeLookups.get(), "an unlinked keeper must not call the vault at all");
    }

    /**
     * A 5xx must be swallowed, not thrown: the scheduler cancels a task that
     * throws, so one transient vault blip would otherwise silently disable the
     * heartbeat permanently — the exact failure this class exists to prevent,
     * reintroduced by its own error handling.
     */
    @Test
    void heartbeatTickSwallowsAVaultErrorRatherThanKillingTheScheduledTask(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 500, "boom");

        CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
        assertDoesNotThrow(keeper::heartbeatTick);
        // ...and the next tick still runs, which is the property that matters.
        assertDoesNotThrow(keeper::heartbeatTick);
    }

    /** Same requirement for a vault that is not there at all. */
    @Test
    void heartbeatTickSwallowsAnUnreachableVault(@TempDir Path configDir) throws Exception {
        CheckoutSessionKeeper keeper = linkedKeeper(configDir, "http://localhost:" + deadPort());
        assertDoesNotThrow(keeper::heartbeatTick);
    }

    /**
     * A claim this process never finishes must go quiet, so that the vault's
     * sweeper can reclaim the session.
     */
    @Test
    void heartbeatTickSkipsASessionWithAClaimInFlight(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> heartbeatBody = new AtomicReference<>();
        AtomicInteger heartbeats = recordAt("/api/sessions/" + SESSION_ID + "/heartbeat", heartbeatBody);

        PendingReconcileTracker.INSTANCE.markClaimInFlight(SESSION_ID);
        try {
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            assertDoesNotThrow(keeper::heartbeatTick);

            assertEquals(0, heartbeats.get(),
                "a session whose claim is still in flight must not be heartbeated -- doing so pins it Active "
                    + "forever and defeats the vault's own abandon sweeper");
        } finally {
            // Static singleton -- must not leak this session's marker into
            // any other test, including the sibling test below if test
            // order ever changes.
            PendingReconcileTracker.INSTANCE.clearClaimInFlight(SESSION_ID);
        }
    }

    /**
     * The one session that is heartbeated: its items were given out and only the
     * closing reconcile failed, so it must stay open for "Retry closing session".
     */
    @Test
    void heartbeatTickStillPingsASessionWithAPendingFailedReconcile(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> heartbeatBody = new AtomicReference<>();
        AtomicInteger heartbeats = recordAt("/api/sessions/" + SESSION_ID + "/heartbeat", heartbeatBody);

        List<VaultApiClient.LiveItemState> claimedStates =
            List.of(new VaultApiClient.LiveItemState("item-confirmed-1", null, 0L));
        PendingReconcileTracker.INSTANCE.recordFailure(SESSION_ID, claimedStates);
        try {
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            assertDoesNotThrow(keeper::heartbeatTick);

            assertEquals(1, heartbeats.get(),
                "a session merely awaiting a failed-reconcile retry must keep being heartbeated -- issue #60's "
                    + "retry button must stay live, not get abandoned out from under the player");
            assertTrue(heartbeatBody.get().contains("\"items\":[]"), heartbeatBody.get());
            assertTrue(heartbeatBody.get().contains(
                "\"claimId\":\"" + PendingReconcileTracker.INSTANCE.claimIdFor(SESSION_ID) + "\""), heartbeatBody.get());
        } finally {
            // Static singleton -- must not leak this session's record into
            // any other test.
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    @Test
    void heartbeatTickKeepsASessionWithAnUnresolvedClaimAlive(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> heartbeatBody = new AtomicReference<>();
        AtomicInteger heartbeats = recordAt("/api/sessions/" + SESSION_ID + "/heartbeat", heartbeatBody);

        PendingReconcileTracker.INSTANCE.markClaimUnresolved(SESSION_ID);
        try {
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            assertDoesNotThrow(keeper::heartbeatTick);

            assertEquals(1, heartbeats.get());
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    // --- claims an earlier run left ---------------------------------------------

    @Test
    void heartbeatTickReleasesAClaimAnEarlierRunLeftUnresolved(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 404, "no active session");
        AtomicReference<String> body = new AtomicReference<>();
        AtomicInteger releases = recordAt("/api/sessions/" + SESSION_ID + "/reconcile", body);
        PendingReconcileTracker.INSTANCE.addEarlierClaim(SESSION_ID, "earlier-claim");
        try {
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            keeper.heartbeatTick();
            keeper.heartbeatTick();

            assertEquals(1, releases.get());
            assertTrue(body.get().contains("\"items\":[]"), body.get());
            assertTrue(body.get().contains("earlier-claim"), body.get());
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    // --- late reports ---------------------------------------------------------

    private static final String ABANDONED_BODY =
        "{\"error\":\"session was abandoned and can no longer be reconciled\",\"id\":\"" + SESSION_ID + "\"}";

    private static void recordGivenItem() {
        PendingReconcileTracker.INSTANCE.recordFailure(SESSION_ID,
            List.of(new VaultApiClient.LiveItemState("item-1", null, 0L)));
    }

    /** The vault gave the session up while it could not be reached, so no tab offers the retry any more. */
    @Test
    void heartbeatTickDeliversTheReportOfASessionThatIsNoLongerActive(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 404, "no active session");
        AtomicReference<String> reconcileBody = new AtomicReference<>();
        AtomicInteger reconciles = recordAt("/api/sessions/" + SESSION_ID + "/reconcile", reconcileBody);
        recordGivenItem();
        try {
            String claimId = PendingReconcileTracker.INSTANCE.claimIdFor(SESSION_ID);
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            keeper.heartbeatTick();
            keeper.heartbeatTick();

            assertEquals(1, reconciles.get(), "once accepted, the report is not sent again");
            assertTrue(reconcileBody.get().contains("\"itemId\":\"item-1\""), reconcileBody.get());
            assertTrue(reconcileBody.get().contains("\"claimId\":\"" + claimId + "\""), reconcileBody.get());
            assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    @Test
    void heartbeatTickDeliversALateReportWhileAnotherSessionIsActive(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, "{\"id\":\"sess-newer\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
        AtomicInteger late = countAt("/api/sessions/" + SESSION_ID + "/reconcile", 200, "");
        AtomicInteger newer = countAt("/api/sessions/sess-newer/", 200, "");
        recordGivenItem();
        try {
            linkedKeeper(configDir, baseUrl()).heartbeatTick();

            assertEquals(1, late.get());
            assertEquals(0, newer.get(), "the unclaimed active session is left alone");
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    @Test
    void aRefusedHeartbeatDoesNotHoldUpALateReport(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, "{\"id\":\"sess-newer\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
        AtomicInteger heartbeats = countAt("/api/sessions/sess-newer/heartbeat", 409, "session was claimed by another game client");
        AtomicInteger late = countAt("/api/sessions/" + SESSION_ID + "/reconcile", 200, "");
        recordGivenItem();
        PendingReconcileTracker.INSTANCE.markClaimUnresolved("sess-newer");
        try {
            linkedKeeper(configDir, baseUrl()).heartbeatTick();

            assertEquals(1, heartbeats.get());
            assertEquals(1, late.get());
        } finally {
            PendingReconcileTracker.INSTANCE.clear("sess-newer");
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    /** Without knowing which session is active, nothing is closed. */
    @Test
    void aFailedLookupSendsNoLateReport(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 500, "boom");
        AtomicInteger reconciles = countAt("/api/sessions/" + SESSION_ID + "/reconcile", 200, "");
        recordGivenItem();
        try {
            linkedKeeper(configDir, baseUrl()).heartbeatTick();

            assertEquals(0, reconciles.get());
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    /** The active session belongs to the Checkout tab's retry button. */
    @Test
    void heartbeatTickDoesNotCloseTheActiveSession(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        countAt("/api/sessions/" + SESSION_ID + "/heartbeat", 200, "");
        AtomicInteger reconciles = countAt("/api/sessions/" + SESSION_ID + "/reconcile", 200, "");
        recordGivenItem();
        try {
            linkedKeeper(configDir, baseUrl()).heartbeatTick();

            assertEquals(0, reconciles.get());
            assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    @Test
    void aFinalRefusalOfALateReportEndsTheRecord(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 404, "no active session");
        AtomicInteger reconciles = countAt("/api/sessions/" + SESSION_ID + "/reconcile", 409, ABANDONED_BODY);
        recordGivenItem();
        try {
            linkedKeeper(configDir, baseUrl()).heartbeatTick();

            assertEquals(1, reconciles.get());
            assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    @Test
    void anyOtherFailureOfALateReportKeepsTheRecordAndTriesAgain(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 404, "no active session");
        AtomicInteger reconciles = countAt("/api/sessions/" + SESSION_ID + "/reconcile", 503, "restarting");
        recordGivenItem();
        try {
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            keeper.heartbeatTick();
            keeper.heartbeatTick();

            assertEquals(2, reconciles.get());
            assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    /** The mod may be linked to another vault or account than the one the session belongs to. */
    @Test
    void aLateReportTheVaultDoesNotKnowIsKeptButNotRepeated(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 404, "no active session");
        AtomicInteger reconciles = countAt("/api/sessions/" + SESSION_ID + "/reconcile", 404, "session not found\n");
        recordGivenItem();
        try {
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            keeper.heartbeatTick();
            keeper.heartbeatTick();

            assertEquals(1, reconciles.get());
            assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    // --- disconnect -----------------------------------------------------------

    /** The vault may have recorded a claim whose answer was lost, and then only its id can release it. */
    @Test
    void disconnectSendsTheClaimIdWhenAClaimIsUnresolved(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> reconcileBody = new AtomicReference<>();
        AtomicInteger reconciles = recordAt("/api/sessions/" + SESSION_ID + "/reconcile", reconcileBody);

        PendingReconcileTracker.INSTANCE.markClaimUnresolved(SESSION_ID);
        try {
            linkedKeeper(configDir, baseUrl()).onDisconnect();

            assertEquals(1, reconciles.get());
            assertTrue(reconcileBody.get().contains("\"items\":[]"), reconcileBody.get());
            assertTrue(reconcileBody.get().contains(
                "\"claimId\":\"" + PendingReconcileTracker.INSTANCE.claimIdFor(SESSION_ID) + "\""), reconcileBody.get());
        } finally {
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    /**
     * An empty items list here means "return everything this session holds to
     * {@code Stored}" — the correct outcome for a player who quit without ever
     * receiving the items, and the difference between their gear coming back and
     * it being Locked five minutes later with no Phase 1 recovery path.
     */
    @Test
    void disconnectReconcilesAnActiveSessionWithAnEmptyItemList(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> reconcileBody = new AtomicReference<>();
        AtomicInteger reconciles = recordAt("/api/sessions/" + SESSION_ID + "/reconcile", reconcileBody);

        linkedKeeper(configDir, baseUrl()).onDisconnect();

        assertEquals(1, reconciles.get(), "an unclaimed session must be reconciled on the way out");
        assertEmptyReconcile(reconcileBody.get());
    }

    /**
     * Issue #73: {@code CheckoutTab.dispatchClaim} (issue #83) sends every
     * {@code /give} up front and marks {@link PendingReconcileTracker#markClaimInFlight}
     * before its own confirm-then-reconcile chain has a chance to call {@code
     * closeSession}. A disconnect landing in that window used to reconcile with
     * an empty item list regardless — telling the vault "nothing was claimed"
     * for a session that, from the player's actual inventory, already had
     * confirmed items in it. The vault's {@code Reconcile} handler returns
     * everything a session holds to {@code Stored} when told that (see
     * {@code sessions.go}'s "everything else" branch), which is real
     * duplication: the vault believes those items are available again while
     * the player already holds them.
     *
     * <p>This pins the fix directly against the same marker {@code
     * dispatchClaim} sets in production — not a hand-rolled boolean standing in
     * for it — so it fails if a future change swaps out {@link
     * PendingReconcileTracker#isClaimInFlight}'s semantics without updating
     * this guard to match. The tracker is left marked (never cleared) for the
     * whole test, "holding" the claim in flight exactly the way a real
     * confirm-then-reconcile chain would still be pending when disconnect
     * fires.
     */
    @Test
    void disconnectSkipsReconcileWhenAClaimIsInFlightForTheSession(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> reconcileBody = new AtomicReference<>();
        AtomicInteger reconciles = recordAt("/api/sessions/" + SESSION_ID + "/reconcile", reconcileBody);

        PendingReconcileTracker.INSTANCE.markClaimInFlight(SESSION_ID);
        try {
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            assertDoesNotThrow(keeper::onDisconnect);

            assertEquals(0, reconciles.get(),
                "a session whose claim is still in flight must not be reconciled with an empty list out from under it");
        } finally {
            // Static singleton -- must not leak this session's marker into any
            // other test, including disconnectReconcilesOnceTheInFlightClaimClears
            // below if test order ever changes.
            PendingReconcileTracker.INSTANCE.clearClaimInFlight(SESSION_ID);
        }
    }

    /**
     * The guard above is not a permanent block: once whatever claim run set the
     * marker finishes (production always clears it in {@code
     * CheckoutTab.finishClaim}, unconditionally, regardless of how the claim's
     * own reconcile went), a later disconnect for the same session id must
     * reconcile normally again. Otherwise a session already correctly claimed
     * and closed on the render thread — but whose {@code CheckoutTab.finishClaim}
     * has not yet run when a *different*, no-longer-relevant marker is still
     * set — is one failure mode; this pins the opposite one, that clearing the
     * marker genuinely restores this class's ordinary behaviour rather than the
     * guard sticking forever.
     */
    @Test
    void disconnectReconcilesOnceTheInFlightClaimClears(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> reconcileBody = new AtomicReference<>();
        AtomicInteger reconciles = recordAt("/api/sessions/" + SESSION_ID + "/reconcile", reconcileBody);

        PendingReconcileTracker.INSTANCE.markClaimInFlight(SESSION_ID);
        PendingReconcileTracker.INSTANCE.clearClaimInFlight(SESSION_ID);

        linkedKeeper(configDir, baseUrl()).onDisconnect();

        assertEquals(1, reconciles.get(), "once the in-flight marker clears, disconnect must reconcile as before");
        assertEmptyReconcile(reconcileBody.get());
    }

    /**
     * Issue #73 follow-up: the other, wider door to the same duplication the
     * in-flight guard above closes. {@code CheckoutTab.finishClaim} already
     * confirmed these items landed (a read-back, before {@code closeSession}
     * was ever attempted) and clears {@code claimInFlight} unconditionally —
     * even when {@code closeSession} itself then fails and records a
     * {@link PendingReconcileTracker#recordFailure} entry instead. So a
     * session in this state reads {@code isClaimInFlight() == false} (per
     * that class's own javadoc, the two states are mutually exclusive by
     * construction) while still being exactly as unresolved as an in-flight
     * claim — and a disconnect landing here, any time later, used to fall
     * straight through to the empty-list reconcile just like an ordinary
     * unclaimed session, sending the same already-given items back to
     * {@code Stored}.
     *
     * <p>This seeds that exact state directly via {@link
     * PendingReconcileTracker#recordFailure}, matching how the existing
     * in-flight tests above seed their state via {@code markClaimInFlight}
     * rather than driving a real failing {@code closeSession} through {@code
     * CheckoutTab} (unreachable from this test class anyway — see the
     * in-flight test's own note on the package boundary). The recorded
     * states are deliberately non-empty and distinguishable from the plain
     * {@code {"items":[]}} body the unguarded path would have sent, so the
     * assertion below can only pass if the recorded states actually made it
     * onto the wire.
     */
    @Test
    void disconnectResendsRecordedStatesWhenAClaimsCloseHadAlreadyFailed(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 200, ACTIVE_BODY);
        AtomicReference<String> reconcileBody = new AtomicReference<>();
        AtomicInteger reconciles = recordAt("/api/sessions/" + SESSION_ID + "/reconcile", reconcileBody);

        List<VaultApiClient.LiveItemState> claimedStates =
            List.of(new VaultApiClient.LiveItemState("item-confirmed-1", null, 0L));
        PendingReconcileTracker.INSTANCE.recordFailure(SESSION_ID, claimedStates);
        try {
            CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
            assertDoesNotThrow(keeper::onDisconnect);

            assertEquals(1, reconciles.get(),
                "a session whose claim was already confirmed-but-unclosed must still be reconciled, "
                    + "just not with an empty list");
            // Contains-based, matching VaultApiClientTest.reconcileSendsItemStatesWithZeroQuantity's
            // own style, rather than one brittle exact-body match tied to Gson's
            // field-serialization order.
            String body = reconcileBody.get();
            assertTrue(body.contains("\"itemId\":\"item-confirmed-1\""),
                "the recorded, already-confirmed item id must be resent, not dropped: " + body);
            assertTrue(body.contains("\"quantity\":0"), "the recorded quantity must be resent as-is: " + body);
            assertTrue(!body.contains("\"items\":[]"),
                "must not degrade into the same empty-list body the unguarded path would have sent: " + body);
            assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
                "a successful resend must clear the failure record -- it is now stale, the session is Reconciled");
        } finally {
            // Static singleton -- must not leak this session's record into any
            // other test, whether or not the resend above already cleared it.
            PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        }
    }

    /**
     * The overwhelmingly common disconnect: nothing was checked out, so there is
     * nothing to close. Note this also covers the just-claimed case —
     * {@code CheckoutTab.claim} already reconciled, so the vault's {@code Active}
     * lookup 404s and this correctly declines to reconcile a second time.
     */
    @Test
    void disconnectIsANoOpWhenThereIsNoActiveSession(@TempDir Path configDir) throws Exception {
        respond(ACTIVE_PATH, 404, "no active session");
        AtomicReference<String> reconcileBody = new AtomicReference<>();
        AtomicInteger reconciles = recordAt("/api/sessions/" + SESSION_ID + "/reconcile", reconcileBody);

        CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
        assertDoesNotThrow(keeper::onDisconnect);

        assertEquals(0, reconciles.get());
    }

    @Test
    void disconnectDoesNotCallTheVaultBeforeLinking(@TempDir Path configDir) {
        AtomicInteger activeLookups = countAt(ACTIVE_PATH, 200, ACTIVE_BODY);
        LinkManager notLinked = new LinkManager(configDir, baseUrl());

        assertDoesNotThrow(new CheckoutSessionKeeper(notLinked)::onDisconnect);

        assertEquals(0, activeLookups.get());
    }

    /**
     * Disconnect runs on the render thread, so an unreachable vault must not
     * become a hang on the way out of a world. A refused connection is the fast
     * failure — this is the floor, and the test below is the ceiling.
     */
    @Test
    void disconnectSurvivesAnUnreachableVault(@TempDir Path configDir) throws Exception {
        CheckoutSessionKeeper keeper = linkedKeeper(configDir, "http://localhost:" + deadPort());
        assertDoesNotThrow(keeper::onDisconnect);
    }

    /**
     * The case the disconnect budget exists for, and the one
     * {@code VaultApiClient}'s connect timeout does <em>not</em> cover: a vault
     * that accepts the TCP connection and then goes silent. The connect
     * succeeded, so the 3s connect timeout never fires and the 15s per-request
     * timeout is what would end it — long enough that leaving a world would look
     * to the player like the game had frozen.
     *
     * <p>The assertion is deliberately about the <em>ceiling</em> rather than an
     * exact duration: what must hold is that this returns on the keeper's own
     * budget and not on the HTTP request timeout, so the bound is set between the
     * two with room for a slow CI machine on either side.
     */
    @Test
    void disconnectGivesUpOnItsOwnBudgetRatherThanTheHttpRequestTimeout(@TempDir Path configDir) throws Exception {
        // Held open until the assertions are done, then released so the handler
        // thread unwinds promptly instead of outliving the test.
        CountDownLatch release = new CountDownLatch(1);
        server.createContext(ACTIVE_PATH, exchange -> {
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
        try {
            long startedAt = System.nanoTime();
            assertDoesNotThrow(keeper::onDisconnect);
            long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;

            assertTrue(elapsedMillis < 12_000,
                "disconnect must give up on its own 5s budget, not wait out the 15s request timeout (took "
                    + elapsedMillis + "ms)");
        } finally {
            // In a finally so a failed assertion above cannot leave the handler
            // parked on the latch, holding the server's dispatcher thread (and
            // with it tearDown) for the full await.
            release.countDown();
        }
    }

    /**
     * A port bound only long enough to learn it is free, then released — so the
     * client gets a genuine connection failure rather than the test server's 404
     * for an unmapped path. Same trick {@code ShopTabTest} uses.
     */
    private static int deadPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    /** The active session may be one the server claimed, and closing it from here would return its items. */
    @Test
    void aServerThatDoesTheVaultWorkKeepsItsOwnSessions(@TempDir Path configDir) throws Exception {
        AtomicInteger lookups = countAt(ACTIVE_PATH, 200, ACTIVE_BODY);
        CheckoutSessionKeeper keeper = linkedKeeper(configDir, baseUrl());
        try (ServerMode server = ServerMode.enter()) {
            keeper.heartbeatTick();
            keeper.onDisconnect();
        }
        assertEquals(0, lookups.get());
    }
}
