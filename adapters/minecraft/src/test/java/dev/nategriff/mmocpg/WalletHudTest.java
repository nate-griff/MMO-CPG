package dev.nategriff.mmocpg;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the property the coin HUD exists for: the number on screen tracks the
 * vault without anybody opening a screen to ask, and never gets <em>worse</em>
 * than the last thing it knew.
 *
 * <p>Nothing is mocked. The poller talks to a real {@link HttpServer} standing in
 * for the vault, the same fake-server pattern {@code LinkManagerTest} and
 * {@code CheckoutSessionKeeperTest} use — which matters here because two of the
 * four behaviours under test are about how a <em>failing</em> vault is handled at
 * the transport level, which a mocked client cannot demonstrate.
 *
 * <p>Neither of the real executors is used. {@code start()} would spawn a real
 * 5s-interval scheduler and register a Fabric HUD element that needs a running
 * game, so the tests drive {@link WalletHud#pollTick()} through the
 * package-private seam and substitute a {@link ManualExecutor} for the
 * render-thread hop — the same accommodation {@code ShopTab} makes for its own
 * executors, and it is what makes "the balance is published only once the poll
 * succeeded" an assertion rather than a race.
 */
class WalletHudTest {
    private static final String WALLET_PATH = "/api/players/me/wallet";

    private HttpServer server;
    private ManualExecutor renderThread;

    /**
     * A path can only be registered on {@link HttpServer} once, so the answer it
     * gives lives in these two boxes rather than in the handler — which is what
     * lets a test flip a healthy vault to a failing one partway through and keep
     * the same context. Set by {@link #respond}.
     */
    private AtomicInteger responseCode;
    private AtomicReference<String> responseBody;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        renderThread = new ManualExecutor();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** A HUD wired to the fake vault, already linked (so it has a token to use). */
    private WalletHud linkedHud(Path configDir, String baseUrl) throws IOException {
        LinkManager linkManager = new LinkManager(configDir, baseUrl);
        linkManager.saveToken("test-adapter-token");
        assertEquals(LinkManager.State.LINKED, linkManager.getState());
        return new WalletHud(linkManager, renderThread);
    }

    /** Serves {@code json} with {@code status}, and counts how many times it was asked. */
    private AtomicInteger respond(String path, int status, String json) {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> body = new AtomicReference<>(json);
        AtomicInteger code = new AtomicInteger(status);
        server.createContext(path, exchange -> {
            hits.incrementAndGet();
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code.get(), bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        responseCode = code;
        responseBody = body;
        return hits;
    }

    // --- polling ---------------------------------------------------------------

    /**
     * The whole point of the feature: a poll that succeeds puts a number on the
     * HUD, without any screen having been opened to ask for it.
     */
    @Test
    void aSuccessfulPollPublishesTheBalance(@TempDir Path configDir) throws Exception {
        respond(WALLET_PATH, 200, "{\"balance\":1234}");
        WalletHud hud = linkedHud(configDir, baseUrl());

        hud.pollTick();
        renderThread.drain();

        assertEquals(Long.valueOf(1234), hud.lastKnownBalance());
    }

    /**
     * Before any answer has come back there is genuinely no balance to show, and
     * the HUD must render nothing rather than a placeholder or a zero — a zero is
     * a real balance, and showing one the vault never reported is worse than
     * showing nothing.
     */
    @Test
    void nothingIsPublishedBeforeTheFirstSuccessfulFetch(@TempDir Path configDir) throws Exception {
        respond(WALLET_PATH, 500, "boom");
        WalletHud hud = linkedHud(configDir, baseUrl());

        assertNull(hud.lastKnownBalance(), "a HUD that has never polled knows no balance");

        hud.pollTick();
        renderThread.drain();

        assertNull(hud.lastKnownBalance(), "a failed first poll still knows no balance");
    }

    /**
     * The failure mode this class is shaped around: a HUD is the wrong place for
     * error reporting, so a vault blip must leave the last good number on screen
     * rather than blanking it or replacing it with a message.
     */
    @Test
    void aFailedPollKeepsTheLastKnownBalance(@TempDir Path configDir) throws Exception {
        respond(WALLET_PATH, 200, "{\"balance\":7}");
        WalletHud hud = linkedHud(configDir, baseUrl());

        hud.pollTick();
        renderThread.drain();
        assertEquals(Long.valueOf(7), hud.lastKnownBalance());

        responseCode.set(500);
        responseBody.set("boom");
        hud.pollTick();
        renderThread.drain();

        assertEquals(Long.valueOf(7), hud.lastKnownBalance(), "a failed poll must not blank the HUD");
    }

    /** A later success replaces the number — that is what "always updated" means. */
    @Test
    void aLaterPollReplacesTheBalance(@TempDir Path configDir) throws Exception {
        respond(WALLET_PATH, 200, "{\"balance\":7}");
        WalletHud hud = linkedHud(configDir, baseUrl());

        hud.pollTick();
        renderThread.drain();

        responseBody.set("{\"balance\":93}");
        hud.pollTick();
        renderThread.drain();

        assertEquals(Long.valueOf(93), hud.lastKnownBalance());
    }

    /**
     * Before linking there is no token to authenticate with, so the poll must not
     * go out at all — otherwise an unlinked player generates a failed request
     * every interval for the whole session.
     */
    @Test
    void pollTickDoesNotCallTheVaultBeforeLinking(@TempDir Path configDir) {
        AtomicInteger walletLookups = respond(WALLET_PATH, 200, "{\"balance\":1234}");
        LinkManager notLinked = new LinkManager(configDir, baseUrl());
        assertEquals(LinkManager.State.NOT_LINKED, notLinked.getState());
        WalletHud hud = new WalletHud(notLinked, renderThread);

        assertDoesNotThrow(hud::pollTick);
        renderThread.drain();

        assertEquals(0, walletLookups.get(), "an unlinked HUD must not call the vault at all");
        assertNull(hud.lastKnownBalance());
    }

    /**
     * An unlink after a good poll must leave the number alone rather than blank
     * it: the skip is "ask nothing", not "forget everything".
     */
    @Test
    void unlinkingLeavesTheLastKnownBalanceOnScreen(@TempDir Path configDir) throws Exception {
        respond(WALLET_PATH, 200, "{\"balance\":55}");
        LinkManager linkManager = new LinkManager(configDir, baseUrl());
        linkManager.saveToken("test-adapter-token");
        WalletHud hud = new WalletHud(linkManager, renderThread);

        hud.pollTick();
        renderThread.drain();
        assertEquals(Long.valueOf(55), hud.lastKnownBalance());

        linkManager.unlink();
        hud.pollTick();
        renderThread.drain();

        assertEquals(Long.valueOf(55), hud.lastKnownBalance());
    }

    /**
     * {@code scheduleWithFixedDelay} silently cancels a task that throws, so one
     * unreachable-vault tick must not stop the HUD updating for the rest of the
     * session — the same requirement {@code CheckoutSessionKeeper}'s heartbeat has.
     */
    @Test
    void pollTickSwallowsAnUnreachableVault(@TempDir Path configDir) throws Exception {
        WalletHud hud = linkedHud(configDir, "http://localhost:" + deadPort());

        assertDoesNotThrow(hud::pollTick);
        assertDoesNotThrow(hud::pollTick);
        assertNull(hud.lastKnownBalance());
    }

    /** A 2xx with an unusable body must not publish a balance the vault never sent. */
    @Test
    void anEmptyResponseBodyPublishesNothing(@TempDir Path configDir) throws Exception {
        respond(WALLET_PATH, 200, "");
        WalletHud hud = linkedHud(configDir, baseUrl());

        assertDoesNotThrow(hud::pollTick);
        renderThread.drain();

        assertNull(hud.lastKnownBalance());
    }

    // --- layout ----------------------------------------------------------------

    /**
     * The issue asked for {@code "Coins: <#>"} specifically, so the wording is
     * pinned rather than left to drift.
     */
    @Test
    void theLabelIsTheOneTheIssueAskedFor() {
        assertEquals("Coins: 0", WalletHud.label(0));
        assertEquals("Coins: 1234", WalletHud.label(1234));
    }

    /**
     * Bottom-right, with a margin off both edges. Pinned here because a live game
     * is the only other place this arithmetic is observable, and "off the edge of
     * the screen" is exactly the kind of mistake that survives code review.
     */
    @Test
    void theLabelSitsInTheBottomRightCorner() {
        int guiWidth = 640;
        int guiHeight = 360;
        int textWidth = 50;

        int left = WalletHud.labelLeft(guiWidth, textWidth);
        int top = WalletHud.labelTop(guiHeight);

        assertEquals(guiWidth - textWidth - WalletHud.EDGE_MARGIN, left);
        assertEquals(guiHeight - WalletHud.LINE_HEIGHT - WalletHud.EDGE_MARGIN, top);
        assertTrue(left + textWidth < guiWidth, "the text must not run off the right edge");
        assertTrue(top + WalletHud.LINE_HEIGHT < guiHeight, "the text must not run off the bottom edge");
    }

    /**
     * A balance wide enough to overrun the window is clamped to the left edge
     * rather than drawn at a negative x, where its left half would be cut off.
     */
    @Test
    void anOverlongLabelIsClampedToTheLeftEdge() {
        assertEquals(0, WalletHud.labelLeft(120, 400));
    }

    /**
     * A port bound only long enough to learn it is free, then released — so the
     * client gets a genuine connection failure rather than the test server's 404
     * for an unmapped path. Same trick {@code CheckoutSessionKeeperTest} uses.
     */
    private static int deadPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    /**
     * Stands in for {@code Minecraft.getInstance().execute} — the real one needs a
     * running game, and a real background executor would complete on its own
     * schedule. Making the hop explicit is what lets a test assert that the
     * balance is published by the render-thread task and not by the poll itself.
     */
    private static final class ManualExecutor implements Executor {
        private final Queue<Runnable> pending = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            pending.add(command);
        }

        void drain() {
            while (!pending.isEmpty()) {
                pending.poll().run();
            }
        }
    }

    @Test
    void onAServerThatDoesTheVaultWorkItsBalanceIsShown(@TempDir Path configDir) throws Exception {
        AtomicInteger hits = respond(WALLET_PATH, 200, "{\"balance\":1234}");
        WalletHud hud = linkedHud(configDir, baseUrl());
        hud.pollTick();
        renderThread.drain();
        try (ServerMode server = ServerMode.enter()) {
            hud.pollTick();
            assertEquals(1, hits.get(), "the client must not ask the vault itself");
            assertNull(hud.lastKnownBalance(), "the other vault's balance must not show here");
            server.linked(7);
            assertEquals(Long.valueOf(7), hud.lastKnownBalance());
        }
        assertEquals(Long.valueOf(1234), hud.lastKnownBalance());
    }
}
