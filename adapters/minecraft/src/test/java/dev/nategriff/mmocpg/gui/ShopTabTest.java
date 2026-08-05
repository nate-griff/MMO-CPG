package dev.nategriff.mmocpg.gui;

import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.client.gui.components.Button;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the one property the Shop tab's rewrite exists for: a Buy/Sell click
 * must return to the caller — the render thread, in the game — before the vault
 * has answered, and must leave the row in a state that neither re-fires nor
 * sticks.
 *
 * <p>No game client is needed and none of this is mocked HTTP: the trades run
 * against a real {@link HttpServer} answering the way the vault answers a
 * rejected trade (400 with the reason in the body), which is the exact case the
 * playtester hit. What <em>is</em> substituted is the two executors, via
 * {@code ShopTab}'s package-private constructor — the real ones are a background
 * thread and {@code Minecraft.getInstance().execute}, neither of which a unit
 * test can step through. {@link ManualExecutor} makes both explicit, so a test
 * can assert what is true at each stage rather than racing the result.
 */
class ShopTabTest {
    private static final String COAL = "Coal";

    private HttpServer server;
    private VaultApiClient client;
    private ManualExecutor background;
    private ManualExecutor renderThread;
    private ShopTab tab;

    /** {@code Button.builder(...)} needs the game's registries populated, nothing more. */
    @BeforeAll
    static void bootstrapGameRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() throws IOException {
        // ShopTab's in-flight tracking and status line are process-wide static
        // state now (see the class javadoc's third stale-widget case: a fresh
        // ShopTab must still see a request dispatched by an earlier, since-
        // discarded instance). Without this reset, a test that dispatches a
        // trade and never drains it — sellDisablesTheRowAndReturnsBeforeTheVaultIsCalled,
        // by design — would leave "sell:Coal" permanently in-flight for every
        // later test in this class, since JUnit gives each test method its own
        // ShopTabTest instance but not its own JVM-wide statics.
        ShopTab.resetSharedStateForTests();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        client = new VaultApiClient("http://localhost:" + server.getAddress().getPort(), "test-token");
        background = new ManualExecutor();
        renderThread = new ManualExecutor();
        tab = new ShopTab(background, renderThread);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    /**
     * An {@link Executor} that runs nothing until told to. Standing in for both
     * the trade thread and the render-thread queue lets a test observe the window
     * between "click handled" and "vault answered", which is precisely the window
     * the old synchronous code did not have.
     */
    private static final class ManualExecutor implements Executor {
        private final Queue<Runnable> pending = new ArrayDeque<>();

        @Override
        public void execute(Runnable task) {
            pending.add(task);
        }

        int pendingCount() {
            return pending.size();
        }

        /** Runs one queued task on the calling thread. */
        void runNext() {
            Runnable task = pending.poll();
            if (task == null) {
                throw new IllegalStateException("nothing queued");
            }
            task.run();
        }
    }

    private static Button tradeButton() {
        return Button.builder(Component.literal("Sell 1"), b -> {}).bounds(0, 0, 60, 18).build();
    }

    /** Answers every request with the shape the vault uses to reject a trade. */
    private AtomicInteger rejectWith(String path, int status, String body) {
        AtomicInteger hits = new AtomicInteger();
        server.createContext(path, exchange -> {
            hits.incrementAndGet();
            byte[] payload = body.getBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        return hits;
    }

    private AtomicInteger acceptAt(String path) {
        AtomicInteger hits = new AtomicInteger();
        server.createContext(path, exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        return hits;
    }

    /**
     * The regression this whole change is for. The click handler must hand back
     * control with the request not yet sent — if it did not, the assertions below
     * could not run at all, because the HTTP call would have happened inside
     * {@code sell(...)}.
     */
    @Test
    void sellDisablesTheRowAndReturnsBeforeTheVaultIsCalled() {
        AtomicInteger hits = acceptAt("/api/shop/minecraft/sell");
        Button button = tradeButton();

        tab.sell(client, COAL, button);

        assertEquals(0, hits.get(), "the vault must not have been called on the click thread");
        assertFalse(button.active, "the row must be disabled for the duration of the request");
        assertEquals("Selling 1 Coal...", tab.statusMessage());
        assertFalse(tab.statusIsError());
        assertEquals(1, background.pendingCount(), "the call must be queued for a background thread");
        assertEquals(0, renderThread.pendingCount());
    }

    /**
     * The 400-with-a-reason path: an insufficient-quantity sell, which is what the
     * playtester was actually triggering. The failure has to reach the status line
     * <em>and</em> give the button back, because a rejected trade changed nothing
     * and retrying it later is legitimate.
     */
    @Test
    void rejectedSellReportsTheReasonAndReEnablesTheRow() {
        rejectWith("/api/shop/minecraft/sell", 400, "insufficient quantity");
        Button button = tradeButton();

        tab.sell(client, COAL, button);
        background.runNext();

        // The vault has answered, but the result has not been applied yet: it is
        // waiting on the render thread, which is the only thread allowed to
        // touch widget state.
        assertFalse(button.active);
        assertEquals("Selling 1 Coal...", tab.statusMessage());
        assertEquals(1, renderThread.pendingCount());

        renderThread.runNext();

        assertTrue(button.active, "a rejected trade must leave the row retryable");
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().startsWith("Sell failed: "), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("400"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("insufficient quantity"), tab.statusMessage());
    }

    @Test
    void successfulBuyReportsTheClaimHintAndReEnablesTheRow() {
        AtomicInteger hits = acceptAt("/api/shop/minecraft/buy");
        Button button = tradeButton();

        tab.buy(client, COAL, button);
        assertEquals("Buying 1 Coal...", tab.statusMessage());

        background.runNext();
        renderThread.runNext();

        assertEquals(1, hits.get());
        assertTrue(button.active);
        assertFalse(tab.statusIsError());
        assertEquals("Bought 1 Coal. Claim it from the Checkout tab.", tab.statusMessage());
    }

    /**
     * A transport failure — the case that produced the freeze in the first place —
     * must not strand the button either. The test server would answer an unknown
     * path with a 404, which is a different code path, so this points at a port
     * that was bound just long enough to learn it is free and then released.
     */
    @Test
    void unreachableVaultStillReEnablesTheRow() throws IOException {
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");
        Button button = tradeButton();

        tab.sell(unreachable, COAL, button);
        background.runNext();
        renderThread.runNext();

        assertTrue(button.active);
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().startsWith("Sell failed: "), tab.statusMessage());
    }

    /**
     * The double-click guard. Clicking again while a request is outstanding must
     * not queue a second one — a duplicate buy really does spend the player's
     * coins twice.
     */
    @Test
    void secondClickWhileInFlightIsIgnored() {
        AtomicInteger hits = acceptAt("/api/shop/minecraft/buy");
        Button button = tradeButton();

        tab.buy(client, COAL, button);
        tab.buy(client, COAL, button);

        assertEquals(1, background.pendingCount(), "only one request may be outstanding per row");

        background.runNext();
        renderThread.runNext();

        assertEquals(1, hits.get());

        // ...and the row is armed again once the first one has landed.
        tab.buy(client, COAL, button);
        assertEquals(1, background.pendingCount());
    }

    /**
     * The bug a first version of this fix had: {@code VaultScreen} builds a
     * fresh tab list — a fresh {@code ShopTab} among them — every time the
     * vault screen opens, so closing the screen mid-trade and reopening used
     * to hand the player a {@code ShopTab} with an empty, per-instance
     * {@code inFlight} set that knew nothing about the request the old
     * instance had already dispatched. A click there would fire a second,
     * fully independent request for a trade the vault has no idempotency key
     * to deduplicate. This asserts the fix: a brand-new instance, standing in
     * for "the screen was closed and reopened," must still see the first
     * instance's outstanding request and refuse to dispatch a duplicate.
     */
    @Test
    void secondInstanceSeesAnInFlightTradeStartedByAnEarlierInstance() {
        AtomicInteger hits = acceptAt("/api/shop/minecraft/buy");
        Button firstButton = tradeButton();
        Button secondButton = tradeButton();

        tab.buy(client, COAL, firstButton);

        ShopTab reopened = new ShopTab(background, renderThread);
        reopened.buy(client, COAL, secondButton);

        assertEquals(1, background.pendingCount(),
            "a fresh ShopTab must not dispatch a second request for a key already in flight");

        background.runNext();
        renderThread.runNext();

        assertEquals(1, hits.get(), "only one buy should ever have reached the vault");
        assertTrue(firstButton.active, "the original request's button must still be re-enabled on completion");
    }

    /**
     * Buy and Sell on the same row are tracked separately, so an outstanding buy
     * does not silently swallow a sell click.
     */
    @Test
    void buyAndSellOnTheSameRowAreIndependent() {
        acceptAt("/api/shop/minecraft/buy");
        acceptAt("/api/shop/minecraft/sell");
        Button buyButton = tradeButton();
        Button sellButton = tradeButton();

        tab.buy(client, COAL, buyButton);
        tab.sell(client, COAL, sellButton);

        assertEquals(2, background.pendingCount());
        assertFalse(buyButton.active);
        assertFalse(sellButton.active);
    }
}
