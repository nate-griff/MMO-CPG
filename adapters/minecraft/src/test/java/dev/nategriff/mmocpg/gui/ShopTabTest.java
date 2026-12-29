package dev.nategriff.mmocpg.gui;

import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.ServerMode;
import dev.nategriff.mmocpg.RetryDelays;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        CheckoutTab.resetSharedStateForTests();
        ImportTab.resetSharedStateForTests();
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
     * Like {@link #acceptAt}, but for tests that need to see what a trade
     * actually asked the vault for — specifically, whether the quantity in the
     * request body matches the one selected on the tab rather than the old
     * hardcoded 1.
     */
    private AtomicReference<String> acceptCapturingBody(String path) {
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext(path, exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        return body;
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

    /** A lost answer must not turn the next press into a second purchase. */
    @Test
    void anUnansweredBuyIsAskedAgainUnderTheSameKey() {
        List<String> keys = new CopyOnWriteArrayList<>();
        List<String> bodies = new CopyOnWriteArrayList<>();
        AtomicBoolean down = new AtomicBoolean(true);
        server.createContext("/api/shop/minecraft/buy", exchange -> {
            keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("X-Request-Keys", "1");
            exchange.sendResponseHeaders(down.get() ? 503 : 200, -1);
            exchange.close();
        });
        server.createContext("/api/players/me/wallet", exchange -> {
            byte[] body = "{\"balance\":0}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("X-Request-Keys", "1");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        Button button = tradeButton();
        RetryDelays.none();
        try {
            // What loading the tab would have shown: this vault honours request keys.
            assertDoesNotThrow(() -> client.getWallet());

            tab.buy(client, COAL, button);
            background.runNext();
            renderThread.runNext();
            assertTrue(tab.statusMessage().startsWith("Buy not confirmed."), tab.statusMessage());

            down.set(false);
            tab.buy(client, COAL, button);
            background.runNext();
            renderThread.runNext();
            assertEquals(1, keys.stream().distinct().count(), keys.toString());
            assertEquals(1, bodies.stream().distinct().count(), bodies.toString());
            assertFalse(tab.statusIsError(), tab.statusMessage());

            tab.buy(client, COAL, button);
            background.runNext();
            assertEquals(2, keys.stream().distinct().count(), "an answered buy is finished with its key");
        } finally {
            RetryDelays.restore();
        }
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

    // ---------------------------------------------------------------------
    // Scrolling (issue #26). A shop with more listings than fit on screen used
    // to end in "...and N more (resize to see them)", which is not an option in
    // a fullscreen game — so the window into the listing set now moves with the
    // mouse wheel. None of this needs a live screen: the window is just an
    // offset into `listings` plus a row count, and the scrollbar is arithmetic
    // over the same two numbers, tested here the way CheckoutTabTest tests
    // buildGiveCommand's string assembly.
    // ---------------------------------------------------------------------

    private static List<VaultApiClient.ShopListing> listings(int count) {
        List<VaultApiClient.ShopListing> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(new VaultApiClient.ShopListing("resource", "item" + i, 1, 2, "minecraft:item" + i));
        }
        return List.copyOf(out);
    }

    /** One wheel notch away from the player; MC reports that as a negative vertical delta. */
    private static boolean scrollDown(ShopTab tab) {
        return tab.mouseScrolled(0, 0, 0, -1);
    }

    private static boolean scrollUp(ShopTab tab) {
        return tab.mouseScrolled(0, 0, 0, 1);
    }

    private static String firstVisible(ShopTab tab) {
        return tab.visibleListings().getFirst().subcategory();
    }

    @Test
    void scrollingDownAdvancesTheVisibleWindow() {
        tab.layoutForTests(listings(20), 5);

        assertEquals("item0", firstVisible(tab));
        assertEquals(5, tab.visibleListings().size());

        assertTrue(scrollDown(tab), "a scroll that moves the window must report the event consumed");

        assertEquals(1, tab.scrollOffset());
        assertEquals("item1", firstVisible(tab));
        assertEquals("item5", tab.visibleListings().getLast().subcategory());
    }

    /**
     * The whole point of the issue: every listing has to be reachable. Scrolling
     * to the bottom must put the last listing on screen and then stop, rather
     * than running the window off the end of the list.
     */
    @Test
    void scrollingStopsWithTheLastListingVisible() {
        tab.layoutForTests(listings(20), 5);

        for (int i = 0; i < 100; i++) {
            scrollDown(tab);
        }

        assertEquals(15, tab.scrollOffset(), "the window must stop where the last listing is the last row");
        assertEquals("item19", tab.visibleListings().getLast().subcategory());
        assertFalse(scrollDown(tab), "a scroll at the bottom changes nothing and must not claim the event");
        assertEquals(15, tab.scrollOffset());
    }

    @Test
    void scrollingUpStopsAtTheFirstListing() {
        tab.layoutForTests(listings(20), 5);

        scrollDown(tab);
        scrollDown(tab);
        assertEquals(2, tab.scrollOffset());

        for (int i = 0; i < 10; i++) {
            scrollUp(tab);
        }

        assertEquals(0, tab.scrollOffset(), "the offset must never go negative");
        assertEquals("item0", firstVisible(tab));
    }

    /** No overflow, nothing to scroll — and in particular nothing to index out of bounds. */
    @Test
    void scrollingIsANoOpWhenEveryListingFits() {
        tab.layoutForTests(listings(3), 3);

        assertFalse(scrollDown(tab));
        assertFalse(scrollUp(tab));
        assertEquals(0, tab.scrollOffset());
        assertEquals(3, tab.visibleListings().size());
        assertEquals("item0", firstVisible(tab));
    }

    /** An empty shop still has to survive a stray wheel turn. */
    @Test
    void scrollingAnEmptyShopIsHarmless() {
        tab.layoutForTests(List.of(), 0);

        assertFalse(scrollDown(tab));
        assertFalse(scrollUp(tab));
        assertEquals(0, tab.scrollOffset());
        assertTrue(tab.visibleListings().isEmpty());
    }

    /**
     * The scrollbar has to say where in the list the player is. 20 listings with
     * 5 on screen over a 5-row (110px) track: the thumb is a quarter of the
     * track, and its travel is the 83px the track has left over, spread across
     * the 15 reachable offsets.
     */
    @Test
    void scrollbarThumbTracksTheVisibleFraction() {
        int trackHeight = 5 * 22;

        int thumb = ShopTab.scrollThumbHeight(trackHeight, 5, 20);
        assertEquals(27, thumb, "the thumb must be the visible fraction (5/20) of the track");

        assertEquals(0, ShopTab.scrollThumbOffset(trackHeight, thumb, 0, 5, 20),
            "at the top the thumb sits at the top of the track");
        assertEquals(trackHeight - thumb, ShopTab.scrollThumbOffset(trackHeight, thumb, 15, 5, 20),
            "at the bottom the thumb's bottom edge meets the track's");

        // Scrolled 10 of a possible 15: two thirds of the way down the 83px of
        // travel, which puts the thumb over the middle of the track.
        int middle = ShopTab.scrollThumbOffset(trackHeight, thumb, 10, 5, 20);
        assertEquals(55, middle);
        assertTrue(middle > 0 && middle + thumb < trackHeight, "a mid-list thumb must not touch either end");
    }

    /** A very long list would otherwise compute a thumb too small to see or grab. */
    @Test
    void scrollbarThumbHasAFloorAndNeverOverflowsTheTrack() {
        assertEquals(8, ShopTab.scrollThumbHeight(110, 5, 5000), "a huge list still gets a visible thumb");

        int tinyTrack = 4;
        assertEquals(tinyTrack, ShopTab.scrollThumbHeight(tinyTrack, 1, 5000),
            "the floor must never push the thumb past the end of the track");
        assertEquals(0, ShopTab.scrollThumbOffset(tinyTrack, tinyTrack, 3, 1, 5000));
    }

    // ---------------------------------------------------------------------
    // Quantity selector (issue #28). Buy 1 / Sell 1 were the only options;
    // ShopTab now offers x1/x16/x64 via a shared toggle above the rows rather
    // than a per-row quantity field. None of this needs a live screen either:
    // sell/buy already accept no VaultScreen, and selecting a quantity only
    // updates a field plus (when a screen is present) rebuilds widgets the
    // same way a scroll does, so it is driven here exactly like the scrolling
    // behaviour above, through the package-private seams sell/buy already
    // provide plus one more (selectQuantity) for changing the choice itself.
    // ---------------------------------------------------------------------

    @Test
    void defaultQuantityIsOne() {
        assertEquals(1, tab.selectedQuantity());
    }

    @Test
    void sellingAtASelectedQuantityDispatchesThatQuantityNotOne() {
        AtomicReference<String> requestBody = acceptCapturingBody("/api/shop/minecraft/sell");
        Button button = tradeButton();

        tab.selectQuantity(16);
        tab.sell(client, COAL, button);

        assertEquals("Selling 16 Coal...", tab.statusMessage(),
            "the pending status line must name the quantity actually being sold");

        background.runNext();
        renderThread.runNext();

        assertTrue(requestBody.get().contains("\"quantity\":16"),
            "the vault call must carry the selected quantity: " + requestBody.get());
        assertEquals("Sold 16 Coal.", tab.statusMessage());
    }

    @Test
    void buyingAtASelectedQuantityDispatchesThatQuantityNotOne() {
        AtomicReference<String> requestBody = acceptCapturingBody("/api/shop/minecraft/buy");
        Button button = tradeButton();

        tab.selectQuantity(64);
        tab.buy(client, COAL, button);

        assertEquals("Buying 64 Coal...", tab.statusMessage());

        background.runNext();
        renderThread.runNext();

        assertTrue(requestBody.get().contains("\"quantity\":64"),
            "the vault call must carry the selected quantity: " + requestBody.get());
        assertEquals("Bought 64 Coal. Claim it from the Checkout tab.", tab.statusMessage());
    }

    /**
     * Matches how {@link #build} resets {@link ShopTab#selectedQuantity()}: a
     * fresh layout must not remember a quantity chosen before the tab was last
     * rebuilt, the same way {@code scrollOffset} does not survive a screen
     * close/reopen (though it does survive a same-instance rebuild — see
     * {@code scrollingDownAdvancesTheVisibleWindow} and friends, which is a
     * different property from the one this test covers).
     */
    @Test
    void selectingAQuantityResetsToOneOnRebuild() {
        tab.selectQuantity(16);
        assertEquals(16, tab.selectedQuantity());

        tab.layoutForTests(listings(3), 3);

        assertEquals(1, tab.selectedQuantity(),
            "a rebuild must not remember the previous quantity choice");
    }

    /**
     * The other half of "changing quantity is local state": it must not go back
     * to the vault for a fresh listing. {@code selectQuantity} never receives a
     * {@link VaultApiClient} at all, so this also documents that by construction
     * — a hit on the listing endpoint here could only come from some other path
     * calling it.
     */
    @Test
    void selectingAQuantityDoesNotRefetchTheListing() {
        AtomicInteger listingHits = acceptAt("/api/shop/minecraft");

        tab.selectQuantity(16);
        tab.selectQuantity(64);
        tab.selectQuantity(1);

        assertEquals(0, listingHits.get(), "changing the quantity must not call getShopListing");
    }

    /**
     * The helper that renderExtra uses to multiply per-unit prices by the selected quantity.
     * This tests the multiplication directly without needing a live screen.
     */
    @Test
    void totalPriceMultipliesUnitPriceByQuantity() {
        assertEquals(5, ShopTab.totalPrice(5, 1), "x1 quantity leaves the price unchanged");
        assertEquals(80, ShopTab.totalPrice(5, 16), "x16 multiplies the price");
        assertEquals(320, ShopTab.totalPrice(5, 64), "x64 multiplies the price");
        assertEquals(0, ShopTab.totalPrice(0, 64), "zero unit price stays zero");
        assertEquals(0, ShopTab.totalPrice(5, 0), "zero quantity gives zero total");
    }

    // ---------------------------------------------------------------------
    // Sell from inventory (issue #28's second half, made non-blocking by
    // issue #41). Unlike the row buttons above, this walks the player's
    // inventory and sells each stack outright, so the property under test is
    // not just "did the button come back" but "was exactly the set of stacks
    // the vault paid for the set that got destroyed" — and, since #41, "did
    // the render thread ever wait on the vault to find that out".
    // ShopTab#sellFromInventory is the package-private seam that takes the
    // already-scanned stacks and a slot remover rather than a LocalPlayer — a
    // unit test can build a ScannedStack (it is a record over an int and an
    // ImportItem) but cannot build a player. It now runs the loop across the
    // same fake trade/render-thread executors the row trades above use, one
    // stack at a time, so most of these tests drive it to completion via
    // sellFromInventoryToCompletion below rather than reading a synchronous
    // return value.
    // ---------------------------------------------------------------------

    private static final String SELL_DIRECT_PATH = "/api/shop/minecraft/sell-direct";
    private static final String COAL_ITEM = "minecraft:coal";
    /** Mapped by the vault's catalog but unpriced by the shop, hence a 400. */
    private static final String SWORD_ITEM = "minecraft:diamond_sword";

    /**
     * Request bodies the fake vault saw, in the order it saw them. Written from
     * the {@link HttpServer}'s own dispatch thread and read from the test
     * thread, hence the concurrent list — same reason the helpers above hand
     * back atomics rather than plain fields.
     */
    private final List<String> sellDirectRequests = new CopyOnWriteArrayList<>();

    /**
     * Stands in for {@code POST /api/shop/minecraft/sell-direct}, answering
     * each request with whatever status {@code statusFor} picks from the body.
     * A per-request decision is the point: one run has to be able to sell some
     * stacks and be refused others, which is the case the removal logic can
     * actually get wrong.
     */
    private void sellDirectServer(Function<String, Integer> statusFor) {
        server.createContext(SELL_DIRECT_PATH, exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            sellDirectRequests.add(body);
            int status = statusFor.apply(body);
            byte[] payload = (status >= 400 ? "item not sellable" : "{\"balance\":10}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
    }

    /** Sells anything whose native item id the vault prices, refuses the rest with a 400. */
    private void sellDirectServerPricingOnly(String... sellableItemIds) {
        List<String> sellable = List.of(sellableItemIds);
        sellDirectServer(body -> sellable.stream().anyMatch(body::contains) ? 200 : 400);
    }

    private static InventoryScanner.ScannedStack stack(int slotIndex, String nativeItemId, long count) {
        return new InventoryScanner.ScannedStack(slotIndex,
            new VaultApiClient.ImportItem(nativeItemId, count, null, null, List.of()));
    }

    /**
     * Stands in for {@link InventoryScanner#removeImportedStackAndConfirm}
     * without a live player: records every slot a removal was attempted for
     * and synchronously answers the confirmation callback. {@code
     * confirmedSlots} is the direct replacement for the pre-#76/#78 {@code
     * RemovedSlots.slots} this fixture used to be — the removal is now
     * confirmed <em>before</em> the sale, not after, so "removed" and "sold"
     * are no longer the same moment; see the class javadoc's Confirm-before-
     * crediting section.
     */
    private static final class FakeConfirmingRemover implements ShopTab.ConfirmingRemover {
        private final Set<Integer> slotsToFailConfirmation;
        private final List<Integer> attemptedSlots = new ArrayList<>();
        private final List<Integer> confirmedSlots = new ArrayList<>();
        /** The player leaves the world once this many removals have been attempted. */
        private int leavesAfter = Integer.MAX_VALUE;

        /** Vault requests seen when each world save ran, and what the save answers. */
        private final List<Integer> requestsAtSave = new ArrayList<>();
        private List<String> vaultRequests = List.of();
        private boolean saveSucceeds = true;

        @Override
        public boolean saveWorld() {
            requestsAtSave.add(vaultRequests.size());
            return saveSucceeds;
        }

        @Override
        public boolean playerStillHere() {
            return attemptedSlots.size() < leavesAfter;
        }

        FakeConfirmingRemover() {
            this(Set.of());
        }

        /** @param slotsToFailConfirmation slots whose confirmation callback reports {@code false} */
        FakeConfirmingRemover(Set<Integer> slotsToFailConfirmation) {
            this.slotsToFailConfirmation = slotsToFailConfirmation;
        }

        @Override
        public void removeAndConfirm(int slotIndex, Consumer<Boolean> onConfirmed) {
            attemptedSlots.add(slotIndex);
            boolean confirmed = !slotsToFailConfirmation.contains(slotIndex);
            if (confirmed) {
                confirmedSlots.add(slotIndex);
            }
            onConfirmed.accept(confirmed);
        }
    }

    /**
     * Collects how {@link ShopTab#dispatchRowSellStack} confirmed each stack
     * it adjusted, in order — the row-scoped counterpart of {@link
     * FakeConfirmingRemover}, distinguishing a full clear from issue #58's
     * reduce-in-place path the way production's real {@link
     * ShopTab.ConfirmingStackAdjuster} (built in {@code
     * ShopTab#sellRowFromInventory(VaultScreen, String, Button)}) does:
     * {@code remainingQuantity <= 0} means the slot was emptied, a positive
     * value means it was left holding that many. Synchronously answers the
     * confirmation callback, same as {@link FakeConfirmingRemover}.
     */
    private static final class FakeConfirmingStackAdjuster implements ShopTab.ConfirmingStackAdjuster {
        private final Set<Integer> slotsToFailConfirmation;
        private final List<Integer> confirmedSlots = new ArrayList<>();
        private final List<Long> remainingQuantities = new ArrayList<>();
        /** The exact {@link InventoryScanner.ScannedStack} handed to each confirmed call, so a test can inspect its item data. */
        private final List<InventoryScanner.ScannedStack> stacks = new ArrayList<>();
        /** The player leaves the world once this many adjustments have been confirmed. */
        private int leavesAfter = Integer.MAX_VALUE;

        /** Vault requests seen when each world save ran, and what the save answers. */
        private final List<Integer> requestsAtSave = new ArrayList<>();
        private List<String> vaultRequests = List.of();
        private boolean saveSucceeds = true;

        @Override
        public boolean saveWorld() {
            requestsAtSave.add(vaultRequests.size());
            return saveSucceeds;
        }

        @Override
        public boolean playerStillHere() {
            return confirmedSlots.size() < leavesAfter;
        }

        FakeConfirmingStackAdjuster() {
            this(Set.of());
        }

        /** @param slotsToFailConfirmation slots whose confirmation callback reports {@code false} */
        FakeConfirmingStackAdjuster(Set<Integer> slotsToFailConfirmation) {
            this.slotsToFailConfirmation = slotsToFailConfirmation;
        }

        @Override
        public void adjustAndConfirm(InventoryScanner.ScannedStack stack, long remainingQuantity, Consumer<Boolean> onConfirmed) {
            boolean confirmed = !slotsToFailConfirmation.contains(stack.slotIndex());
            if (confirmed) {
                confirmedSlots.add(stack.slotIndex());
                remainingQuantities.add(remainingQuantity);
                stacks.add(stack);
            }
            onConfirmed.accept(confirmed);
        }
    }

    /**
     * Race-fix Finding 2 (sdd/issues-76-78-race-fix-brief.md) counterpart to
     * {@link FakeConfirmingRemover}: never answers its own confirmation
     * callback until the test releases it, so the bulk run stays genuinely
     * pending — the real ~1.75s a background read-back retry can occupy —
     * long enough for a test to attempt a row's Inventory-mode sell while it
     * is still outstanding. {@link FakeConfirmingRemover} always answers
     * inline, which is exactly why this race was not covered before: there
     * was never a window in which a second, overlapping run could even be
     * attempted.
     */
    private static final class HoldingConfirmingRemover implements ShopTab.ConfirmingRemover {
        private final List<Integer> attemptedSlots = new ArrayList<>();
        private final List<Consumer<Boolean>> pendingCallbacks = new ArrayList<>();

        @Override
        public void removeAndConfirm(int slotIndex, Consumer<Boolean> onConfirmed) {
            attemptedSlots.add(slotIndex);
            pendingCallbacks.add(onConfirmed);
        }

        /** Answers every callback captured so far, in arrival order, each reporting {@code confirmed}. */
        void releaseAll(boolean confirmed) {
            List<Consumer<Boolean>> toRelease = new ArrayList<>(pendingCallbacks);
            pendingCallbacks.clear();
            for (Consumer<Boolean> callback : toRelease) {
                callback.accept(confirmed);
            }
        }
    }

    /** The row-scoped ({@link ShopTab.ConfirmingStackAdjuster}) counterpart to {@link HoldingConfirmingRemover}. */
    private static final class HoldingConfirmingStackAdjuster implements ShopTab.ConfirmingStackAdjuster {
        private final List<InventoryScanner.ScannedStack> attemptedStacks = new ArrayList<>();
        private final List<Consumer<Boolean>> pendingCallbacks = new ArrayList<>();

        @Override
        public void adjustAndConfirm(InventoryScanner.ScannedStack stack, long remainingQuantity, Consumer<Boolean> onConfirmed) {
            attemptedStacks.add(stack);
            pendingCallbacks.add(onConfirmed);
        }

        /** Answers every callback captured so far, in arrival order, each reporting {@code confirmed}. */
        void releaseAll(boolean confirmed) {
            List<Consumer<Boolean>> toRelease = new ArrayList<>(pendingCallbacks);
            pendingCallbacks.clear();
            for (Consumer<Boolean> callback : toRelease) {
                callback.accept(confirmed);
            }
        }
    }

    private static Button inventorySellButton() {
        return Button.builder(Component.literal("Sell inventory"), b -> {}).bounds(0, 0, 140, 16).build();
    }

    /**
     * Drains {@code background} and {@code renderThread} alternately until both
     * are empty. {@code sellFromInventory}'s loop dispatches its next stack only
     * from inside the render-thread continuation that just reconciled the
     * previous one (see its javadoc's "why still one at a time" section), so at
     * every point in this loop at most one of the two queues has anything
     * pending — this is itself a check of that property, not just a way to
     * finish the run.
     */
    private void drainInventorySell() {
        while (background.pendingCount() > 0 || renderThread.pendingCount() > 0) {
            if (background.pendingCount() > 0) {
                background.runNext();
            } else {
                renderThread.runNext();
            }
        }
    }

    /**
     * Runs {@code targetTab.sellFromInventory} on {@code targetClient} to
     * completion against the fake executors and returns the result the
     * completion callback received — the replacement for the synchronous
     * return value {@code sellFromInventory} used to hand back directly, before
     * issue #41 moved its loop off the render thread.
     */
    private ShopTab.InventorySellResult sellFromInventoryToCompletion(
        ShopTab targetTab,
        VaultApiClient targetClient,
        List<InventoryScanner.ScannedStack> scanned,
        ShopTab.ConfirmingRemover remover,
        Button button
    ) {
        AtomicReference<ShopTab.InventorySellResult> result = new AtomicReference<>();
        targetTab.sellFromInventory(targetClient, scanned, remover, button, result::set);
        drainInventorySell();
        return result.get();
    }

    private ShopTab.InventorySellResult sellFromInventoryToCompletion(
        List<InventoryScanner.ScannedStack> scanned, ShopTab.ConfirmingRemover remover, Button button
    ) {
        return sellFromInventoryToCompletion(tab, client, scanned, remover, button);
    }

    /**
     * The regression issue #41 is for for the inventory run specifically: the
     * click handler must hand back control — and disable the button — with the
     * first stack's request not yet sent, the same property
     * {@code sellDisablesTheRowAndReturnsBeforeTheVaultIsCalled} checks for a
     * row trade. Before this fix the whole loop ran inline, so this assertion
     * would have been unreachable: the HTTP call would already have happened
     * by the time {@code sellFromInventory} returned.
     */
    @Test
    void sellFromInventoryConfirmsRemovalBeforeTheVaultIsCalledForTheFirstStack() {
        AtomicInteger hits = acceptAt(SELL_DIRECT_PATH);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        Button button = inventorySellButton();

        tab.sellFromInventory(client, List.of(stack(0, COAL_ITEM, 5)), removed, button, r -> { });

        assertEquals(0, hits.get(), "the vault must not be called on the render thread");
        assertFalse(button.active, "the button must be disabled for the run's whole duration, not just after a sale");
        assertEquals(1, background.pendingCount(), "the first stack's sell request must be queued for the trade executor");
        assertEquals(0, renderThread.pendingCount());
        assertEquals(List.of(0), removed.confirmedSlots,
            "issues #76/#78: removal is confirmed before the vault is ever asked, not after");
    }

    /**
     * The other half of "not optional" in {@code sellFromInventory}'s javadoc:
     * the loop must never have more than one stack's removal-then-sell cycle
     * outstanding at once. Three sellable stacks queued should still produce
     * exactly one pending background task at a time, with the next stack's
     * removal confirmed only once the render thread has reconciled the
     * previous one's sale.
     */
    @Test
    void sellFromInventoryDispatchesOnlyOneStackAtATime() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        Button button = inventorySellButton();

        tab.sellFromInventory(client, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, COAL_ITEM, 5),
            stack(2, COAL_ITEM, 5)
        ), removed, button, r -> { });

        assertEquals(1, background.pendingCount(), "only the first stack's sell request may be outstanding");
        background.runNext();
        assertEquals(0, background.pendingCount(),
            "the second stack must not be dispatched before the first is reconciled");
        assertEquals(1, renderThread.pendingCount());

        renderThread.runNext();

        assertEquals(List.of(0, 1), removed.confirmedSlots,
            "the second stack's removal is confirmed as soon as its own cycle starts, right after the first sold");
        assertEquals(1, background.pendingCount(),
            "reconciling the first stack's sale dispatches exactly the second stack's removal+sell, not more");
        assertEquals(1, sellDirectRequests.size());
    }

    /**
     * Issues #76/#78's behavior change for the bulk button, pinned directly:
     * a stack the vault refuses to buy is no longer a safe no-op once its
     * removal has already been confirmed — it is a real loss, distinct from a
     * stack whose removal could never be confirmed at all (which does
     * survive). The vault still paid for the two sellable stacks.
     */
    @Test
    void sellingFromInventoryPaysForSellableStacksAndLosesTheRest() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        Button button = inventorySellButton();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(
            stack(0, COAL_ITEM, 12),
            stack(1, SWORD_ITEM, 1),
            stack(7, COAL_ITEM, 30)
        ), removed, button);

        assertEquals(List.of(0, 1, 7), removed.confirmedSlots,
            "every stack's removal is confirmed before its sale is even attempted, sellable or not");
        assertEquals(2, result.soldCount());
        assertEquals(0, result.skippedCount(), "skipped means unconfirmed-removal, which did not happen here");
        assertEquals(1, result.lostCount(), "the refused stack was already removed, so it is lost, not skipped");
        assertEquals(null, result.abortReason(), "an ordinary 400 must not abort a bulk run");
        assertTrue(tab.inventorySellIsError(), "a loss must still read as noteworthy even though the run finished");
        assertTrue(tab.inventorySellStatus().contains("2"), tab.inventorySellStatus());
        assertTrue(tab.inventorySellStatus().contains("1 lost"), tab.inventorySellStatus());
    }

    /**
     * A refusal on the very first stack must not end the run — a player whose
     * first inventory slot holds a pickaxe would otherwise never sell
     * anything else from a full inventory. That pickaxe is now lost (its
     * removal was already confirmed) rather than surviving, which is the
     * accepted trade-off issues #76/#78 make to close the duplication hole —
     * see {@code ShopTab.sellFromInventory}'s javadoc.
     */
    @Test
    void aRefusedStackIsLostButDoesNotAbortTheRun() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(
            stack(0, SWORD_ITEM, 1),
            stack(1, COAL_ITEM, 5),
            stack(2, COAL_ITEM, 5)
        ), removed, inventorySellButton());

        assertEquals(3, sellDirectRequests.size(), "every stack must still have been offered to the vault");
        assertEquals(List.of(0, 1, 2), removed.confirmedSlots, "every stack's removal is confirmed unconditionally");
        assertEquals(2, result.soldCount());
        assertEquals(1, result.lostCount());
        assertNull(result.abortReason());
    }

    /** The vault's verdict is about the item, so asking again would only lose another stack. */
    @Test
    void aRefusedItemsOtherStacksAreLeftAlone() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(
            stack(0, SWORD_ITEM, 1),
            stack(1, COAL_ITEM, 5),
            stack(2, SWORD_ITEM, 1),
            stack(3, COAL_ITEM, 5)
        ), removed, inventorySellButton());

        assertEquals(List.of(0, 1, 3), removed.attemptedSlots);
        assertEquals(2, result.soldCount());
        assertEquals(1, result.lostCount());
        assertNull(result.abortReason());
    }

    /**
     * The other side of that rule: anything that is <em>not</em> an ordinary
     * 400 is the vault being unwell, so the run stops rather than retrying it
     * once per inventory slot. The already-sold stack still goes, since it
     * really was paid for; the failed stack's removal was also confirmed
     * before the failure, so it counts as lost, not merely aborted-and-safe.
     */
    @Test
    void aServerErrorAbortsTheRestOfTheRun() {
        sellDirectServer(body -> body.contains(SWORD_ITEM) ? 500 : 200);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, SWORD_ITEM, 1),
            stack(2, COAL_ITEM, 5)
        ), removed, inventorySellButton());

        assertEquals(2, sellDirectRequests.size(), "the run must stop at the failure, not carry on to slot 2");
        assertEquals(List.of(0, 1), removed.confirmedSlots);
        assertEquals(1, result.soldCount());
        assertEquals(1, result.lostCount(), "slot 1's removal was confirmed before the 500, so it is a loss");
        assertNotEquals(null, result.abortReason());
        assertTrue(tab.inventorySellIsError());
        assertTrue(tab.inventorySellStatus().contains("Stopped early"), tab.inventorySellStatus());
    }

    /**
     * A transport failure — an unreachable vault — is the same non-400 abort
     * case, and must cost one connect timeout rather than one per inventory
     * slot. The first stack's removal was already confirmed (the fake has no
     * way to know the vault is unreachable) before the call failed, so it is
     * a loss, and the run stops rather than losing the second stack too.
     */
    @Test
    void anUnreachableVaultLosesTheFirstConfirmedRemovalAndAborts() throws IOException {
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        Button button = inventorySellButton();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(tab, unreachable, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, COAL_ITEM, 5)
        ), removed, button);

        assertEquals(List.of(0), removed.confirmedSlots, "only the first stack's removal was attempted and confirmed");
        assertEquals(0, result.soldCount());
        assertEquals(1, result.lostCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(tab.inventorySellIsError());
    }

    /**
     * The double-click guard, and the one place this differs from the row
     * buttons above. Since a confirmed removal is now real (issues #76/#78),
     * a second run right afterwards could re-scan an inventory that no longer
     * matches what this run's slots actually held — the guard is now about
     * physical state having genuinely changed, not about an unconfirmed
     * fire-and-forget command. Same discipline {@link ImportTab} uses: if
     * anything sold — or was lost — the button is done until the tab is
     * rebuilt.
     */
    @Test
    void aRunThatSoldSomethingDisablesTheButton() {
        sellDirectServerPricingOnly(COAL_ITEM);
        Button button = inventorySellButton();

        sellFromInventoryToCompletion(List.of(stack(0, COAL_ITEM, 5)), new FakeConfirmingRemover(), button);

        assertFalse(button.active, "a run that removed stacks must not be immediately repeatable");
    }

    /**
     * A run that only <em>lost</em> stacks — no sale ever succeeded — still
     * confirmed at least one removal, so the physical inventory genuinely
     * changed and the button must stay locked until the tab rebuilds, exactly
     * as a run that sold something would.
     */
    @Test
    void aRunThatOnlyLostStacksAlsoDisablesTheButton() {
        sellDirectServerPricingOnly(); // every stack refused
        Button button = inventorySellButton();

        ShopTab.InventorySellResult result =
            sellFromInventoryToCompletion(List.of(stack(0, SWORD_ITEM, 1)), new FakeConfirmingRemover(), button);

        assertEquals(0, result.soldCount());
        assertEquals(1, result.lostCount());
        assertFalse(button.active, "the lost stack's removal was still confirmed, so a retry must wait for a rebuild");
    }

    /**
     * ...and the true converse: nothing was even confirmed removed (every
     * stack's read-back never matched), so the client's inventory view is
     * exactly what it was and retrying costs nothing. This also covers the
     * guard added by issue #41: the button is disabled pre-emptively for the
     * run's whole duration now (not just after a sale), so a run that ends up
     * touching nothing at all must hand it back explicitly rather than simply
     * never having touched it.
     */
    @Test
    void aRunWhereNoRemovalEverConfirmsLeavesTheButtonEnabled() {
        Button button = inventorySellButton();
        FakeConfirmingRemover removed = new FakeConfirmingRemover(Set.of(0));

        ShopTab.InventorySellResult result =
            sellFromInventoryToCompletion(List.of(stack(0, SWORD_ITEM, 1)), removed, button);

        assertEquals(0, sellDirectRequests.size(), "an unconfirmed removal must never reach the vault");
        assertEquals(0, result.soldCount());
        assertEquals(1, result.skippedCount());
        assertEquals(0, result.lostCount());
        assertTrue(button.active, "nothing was removed, so the player may retry without leaving the tab");
    }

    @Test
    void anEmptyInventorySaysSoAndLeavesTheButtonEnabled() {
        sellDirectServerPricingOnly(COAL_ITEM);
        Button button = inventorySellButton();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(), new FakeConfirmingRemover(), button);

        assertEquals(0, sellDirectRequests.size());
        assertEquals(0, result.soldCount());
        assertTrue(button.active);
        assertFalse(tab.inventorySellIsError());
        assertTrue(tab.inventorySellStatus().contains("Nothing"), tab.inventorySellStatus());
    }

    /**
     * The inventory flow always sells the whole stack, so it must ignore the
     * x1/x16/x64 selector the row buttons read — that field describes a
     * vault-stored trade, and applying it here would leave a partial stack the
     * removal command then destroys anyway.
     */
    @Test
    void theWholeStackIsSoldRegardlessOfTheQuantitySelector() {
        sellDirectServerPricingOnly(COAL_ITEM);

        tab.selectQuantity(16);
        sellFromInventoryToCompletion(List.of(stack(0, COAL_ITEM, 7)), new FakeConfirmingRemover(), inventorySellButton());

        assertEquals(1, sellDirectRequests.size());
        assertTrue(sellDirectRequests.getFirst().contains("\"quantity\":7"),
            "the call must carry the stack's own count, not the selected quantity: " + sellDirectRequests.getFirst());
        assertEquals(16, tab.selectedQuantity(), "the row buttons' quantity must be left alone");
    }

    /**
     * The row trades and the inventory run report into separate status lines:
     * folding them together would let a finished inventory run silently erase
     * the result of a trade the player just made (or vice versa), and the two
     * are about entirely different things.
     */
    @Test
    void theInventoryRunDoesNotClobberTheRowTradeStatus() {
        sellDirectServerPricingOnly(COAL_ITEM);
        acceptAt("/api/shop/minecraft/sell");

        tab.sell(client, COAL, tradeButton());
        background.runNext();
        renderThread.runNext();
        assertEquals("Sold 1 Coal.", tab.statusMessage());

        sellFromInventoryToCompletion(List.of(stack(0, COAL_ITEM, 5)), new FakeConfirmingRemover(), inventorySellButton());

        assertEquals("Sold 1 Coal.", tab.statusMessage(), "the row trade's result must survive an inventory run");
        assertFalse(tab.inventorySellStatus().isEmpty(), "and the inventory run must report separately");
    }

    /**
     * The cross-instance analogue of {@code secondInstanceSeesAnInFlightTradeStartedByAnEarlierInstance}
     * above, for the inventory run. Before issue #41 this run was synchronous,
     * so the click handler could not return until it was over — no second
     * click, from this instance or a later one, could ever land mid-run. Now
     * that the loop spans render-thread turns, a screen close/reopen mid-run
     * would otherwise hand the player a fresh {@code ShopTab} with a fresh,
     * enabled "Sell inventory" button that knows nothing about the still-
     * running earlier request, and a click there would re-scan and re-offer
     * stacks the first run has not finished reconciling yet — paying twice for
     * one stack. This asserts the guard: a fresh instance must see the
     * in-flight run and refuse to start a second one.
     */
    @Test
    void secondInstanceCannotStartASellFromInventoryRunWhileAnEarlierOneIsInFlight() {
        sellDirectServerPricingOnly(COAL_ITEM);
        Button firstButton = inventorySellButton();
        Button secondButton = inventorySellButton();

        AtomicReference<ShopTab.InventorySellResult> firstResult = new AtomicReference<>();
        tab.sellFromInventory(client, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, COAL_ITEM, 5)
        ), new FakeConfirmingRemover(), firstButton, firstResult::set);

        ShopTab reopened = new ShopTab(background, renderThread);
        AtomicReference<ShopTab.InventorySellResult> secondResult = new AtomicReference<>();
        reopened.sellFromInventory(client, List.of(stack(0, COAL_ITEM, 5)),
            new FakeConfirmingRemover(), secondButton, secondResult::set);

        assertEquals(1, background.pendingCount(),
            "a fresh ShopTab standing in for a screen reopen must not start a second run while one is outstanding");
        assertNull(secondResult.get(), "the second, refused call must never complete a run of its own");

        drainInventorySell();

        assertEquals(2, firstResult.get().soldCount(), "the original run must still complete normally");
        assertEquals(2, sellDirectRequests.size(), "only the first run's two stacks should ever have reached the vault");
        assertNull(secondResult.get());
    }

    /**
     * The inventory sell status message must be cleared on rebuild, the same way
     * the row trade status is. Before the fix for issue #45, this would fail:
     * layoutForTests (standing in for build()) did not clear inventorySellStatus
     * and inventorySellIsError, so a status from a previous run would persist
     * forever across tab switches and screen reopens.
     */
    @Test
    void inventorySellStatusIsClearedOnRebuild() {
        sellDirectServerPricingOnly(COAL_ITEM);

        sellFromInventoryToCompletion(List.of(stack(0, COAL_ITEM, 5)), new FakeConfirmingRemover(), inventorySellButton());

        assertFalse(tab.inventorySellStatus().isEmpty(), "the run must have set the status");
        assertFalse(tab.inventorySellIsError(), "this run succeeded without abort");

        // Simulate a rebuild by calling layoutForTests, which mirrors what build()
        // does with the listing and window size. The status should be cleared.
        tab.layoutForTests(listings(3), 3);

        assertEquals("", tab.inventorySellStatus(),
            "the inventory sell status must be cleared on rebuild");
        assertFalse(tab.inventorySellIsError(),
            "the inventory sell error flag must be cleared on rebuild");
    }

    // ---------------------------------------------------------------------
    // Sell source toggle + row-scoped Inventory sell (issue #57). Row Sell
    // used to always call sellShopItem, which only trades vault-Stored
    // quantity -- a player who never explicitly imported an item had nothing
    // there for a row click to sell, no matter how much of it they were
    // carrying (the confirmed root cause behind most of this project's
    // shop-related bug reports). The toggle lets a row Sell click go through
    // sellDirectItem against the player's live inventory instead, filtered
    // to the row's own native item id (ShopListing#nativeItemId, resolved
    // vault-side via catalog.ReverseLookup -- see shop_test.go's own new
    // coverage for that half) and capped at the selected quantity.
    // ---------------------------------------------------------------------

    /** A crash after the vault call must not bring the stack back, so the save comes first. */
    @Test
    void theWorldIsSavedBeforeEachSale() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        removed.vaultRequests = sellDirectRequests;
        sellFromInventoryToCompletion(
            List.of(stack(0, COAL_ITEM, 5), stack(1, COAL_ITEM, 5)), removed, inventorySellButton());
        assertEquals(List.of(0, 1), removed.requestsAtSave);

        sellDirectRequests.clear();
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();
        adjusted.vaultRequests = sellDirectRequests;
        tab.sellRowFromInventory(client, COAL, 10, List.of(stack(0, COAL_ITEM, 5), stack(1, COAL_ITEM, 5)),
            adjusted, tradeButton(), r -> { });
        drainInventorySell();
        assertEquals(List.of(0, 1), adjusted.requestsAtSave);
    }

    /** A stack that may be gone after all is not sold, nor counted as left untouched. */
    @Test
    void anUnclearRemovalIsReportedByItsNoteAndTheRestStillSells() {
        sellDirectServerPricingOnly(COAL_ITEM);
        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(
            List.of(stack(0, COAL_ITEM, 5), stack(1, COAL_ITEM, 7)), new ShopTab.ConfirmingRemover() {
                private String note;

                @Override
                public void removeAndConfirm(int slotIndex, Consumer<Boolean> onConfirmed) {
                    note = slotIndex == 0 ? "the vault is holding it" : null;
                    onConfirmed.accept(slotIndex != 0);
                }

                @Override
                public String unconfirmedNote() {
                    return note;
                }
            }, inventorySellButton());

        assertEquals(1, sellDirectRequests.size(), sellDirectRequests.toString());
        assertEquals(1, result.soldCount());
        assertEquals(0, result.skippedCount());
        assertTrue(tab.inventorySellStatus().endsWith("the vault is holding it"), tab.inventorySellStatus());
        assertTrue(tab.inventorySellIsError());
    }

    /** Going on to the next stack could take twice what the player asked to sell. */
    @Test
    void anUnclearRemovalStopsARowSale() {
        sellDirectServerPricingOnly(COAL_ITEM);
        List<Integer> attempted = new ArrayList<>();
        AtomicReference<ShopTab.RowSellResult> row = new AtomicReference<>();
        tab.sellRowFromInventory(client, COAL, 5, List.of(stack(0, COAL_ITEM, 5), stack(1, COAL_ITEM, 5)),
            new ShopTab.ConfirmingStackAdjuster() {
                @Override
                public void adjustAndConfirm(
                    InventoryScanner.ScannedStack stack, long remainingQuantity, Consumer<Boolean> onConfirmed
                ) {
                    attempted.add(stack.slotIndex());
                    onConfirmed.accept(false);
                }

                @Override
                public String unconfirmedNote() {
                    return "the vault is holding it";
                }
            }, tradeButton(), row::set);
        drainInventorySell();

        assertEquals(List.of(0), attempted);
        assertEquals(List.of(), sellDirectRequests);
        assertEquals(0, row.get().soldQuantity());
        assertTrue(tab.statusMessage().contains("the vault is holding it"), tab.statusMessage());
    }

    /** The removed stack is paid for anyway, since it is gone, but no further stack is put at risk. */
    @Test
    void aFailedWorldSaveStopsASellRunAfterTheCurrentStack() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        removed.saveSucceeds = false;
        ShopTab.InventorySellResult bulk = sellFromInventoryToCompletion(
            List.of(stack(0, COAL_ITEM, 5), stack(1, COAL_ITEM, 5)), removed, inventorySellButton());
        assertEquals(List.of(0), removed.attemptedSlots);
        assertEquals(1, bulk.soldCount());
        assertTrue(tab.inventorySellStatus().contains("could not be saved"), tab.inventorySellStatus());

        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();
        adjusted.saveSucceeds = false;
        AtomicReference<ShopTab.RowSellResult> row = new AtomicReference<>();
        tab.sellRowFromInventory(client, COAL, 10, List.of(stack(0, COAL_ITEM, 5), stack(1, COAL_ITEM, 5)),
            adjusted, tradeButton(), row::set);
        drainInventorySell();
        assertEquals(List.of(0), adjusted.confirmedSlots);
        assertEquals(5, row.get().soldQuantity());
        assertTrue(tab.statusMessage().contains("could not be saved"), tab.statusMessage());
    }

    /** The stack already removed is still sold, and nothing after it is touched. */
    @Test
    void leavingTheWorldStopsABulkSellRun() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        removed.leavesAfter = 1;

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(
            List.of(stack(0, COAL_ITEM, 5), stack(1, COAL_ITEM, 5)), removed, inventorySellButton());

        assertEquals(List.of(0), removed.attemptedSlots);
        assertEquals(1, result.soldCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(tab.inventorySellStatus().contains("left the world"), tab.inventorySellStatus());
    }

    @Test
    void leavingTheWorldStopsARowSellRun() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();
        adjusted.leavesAfter = 1;
        AtomicReference<ShopTab.RowSellResult> result = new AtomicReference<>();

        tab.sellRowFromInventory(client, COAL, 64, List.of(stack(0, COAL_ITEM, 5), stack(1, COAL_ITEM, 5)),
            adjusted, tradeButton(), result::set);
        drainInventorySell();

        assertEquals(List.of(0), adjusted.confirmedSlots);
        assertEquals(5, result.get().soldQuantity());
        assertNotEquals(null, result.get().abortReason());
        assertTrue(tab.statusMessage().contains("left the world"), tab.statusMessage());
        assertFalse(tab.statusMessage().contains("all you had"), tab.statusMessage());
    }

    /** A stack the shop does not buy must never be removed: the vault would refuse it after it is gone. */
    @Test
    void sellInventoryLeavesStacksTheShopDoesNotBuyAndWornEquipment() {
        sellDirectServerPricingOnly(COAL_ITEM);
        tab.layoutForTests(List.of(mappedListing(COAL, COAL_ITEM)), 1);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        AtomicReference<ShopTab.InventorySellResult> result = new AtomicReference<>();

        tab.sellListedFromInventory(client, List.of(
            stack(0, SWORD_ITEM, 1),
            stack(1, COAL_ITEM, 5),
            stack(36, COAL_ITEM, 1), // a worn slot, even if the shop bought what is in it
            stack(40, COAL_ITEM, 7)  // the offhand is held, not worn
        ), removed, inventorySellButton(), result::set);
        drainInventorySell();

        assertEquals(List.of(1, 40), removed.attemptedSlots);
        assertEquals(2, result.get().soldCount());
        assertEquals(0, result.get().lostCount());
        assertTrue(tab.inventorySellStatus().contains("Left 1 stack(s) the shop does not buy"), tab.inventorySellStatus());
    }

    @Test
    void sellInventoryLeavesAStackCarryingData() {
        tab.layoutForTests(List.of(mappedListing(COAL, COAL_ITEM)), 1);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        InventoryScanner.ScannedStack named = new InventoryScanner.ScannedStack(
            0, stack(0, COAL_ITEM, 5).item(), "custom name");

        tab.sellListedFromInventory(client, List.of(named), removed, inventorySellButton(), r -> { });

        assertEquals(List.of(), removed.attemptedSlots);
        assertTrue(tab.inventorySellStatus().contains("Left 1 stack(s) with a name"), tab.inventorySellStatus());
    }

    private static InventoryScanner.ScannedStack enchantedStack(int slotIndex, String nativeItemId) {
        return new InventoryScanner.ScannedStack(slotIndex, new VaultApiClient.ImportItem(
            nativeItemId, 1, null, null, List.of(new VaultApiClient.EnchantmentReport("sharpness", 5))));
    }

    @Test
    void sellInventoryKeepsEnchantedStacks() {
        sellDirectServerPricingOnly(SWORD_ITEM);
        tab.layoutForTests(List.of(mappedListing("Sword", SWORD_ITEM)), 1);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        AtomicReference<ShopTab.InventorySellResult> result = new AtomicReference<>();

        tab.sellListedFromInventory(client, List.of(
            enchantedStack(0, SWORD_ITEM), stack(1, SWORD_ITEM, 1), enchantedStack(2, SWORD_ITEM)
        ), removed, inventorySellButton(), result::set);
        drainInventorySell();

        assertEquals(List.of(1), removed.attemptedSlots);
        assertEquals(1, result.get().soldCount());
        assertTrue(tab.inventorySellStatus().contains("Kept 2 enchanted stack(s)"), tab.inventorySellStatus());
    }

    @Test
    void sellingARowFromInventoryKeepsEnchantedStacks() {
        sellDirectServerPricingOnly(SWORD_ITEM);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();
        AtomicReference<ShopTab.RowSellResult> result = new AtomicReference<>();

        tab.sellPlainStacksFromInventory(client, "Sword", 16,
            List.of(enchantedStack(0, SWORD_ITEM), stack(1, SWORD_ITEM, 1)), adjusted, tradeButton(), result::set);
        drainInventorySell();

        assertEquals(List.of(1), adjusted.confirmedSlots);
        assertEquals(1, result.get().soldQuantity());
        assertTrue(tab.statusMessage().contains("Kept 1 enchanted stack(s)"), tab.statusMessage());
    }

    @Test
    void sellingARowWithOnlyEnchantedStacksSellsNothing() {
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();
        Button button = tradeButton();

        tab.sellPlainStacksFromInventory(client, "Sword", 1,
            List.of(enchantedStack(0, SWORD_ITEM)), adjusted, button, r -> { });

        assertEquals(List.of(), adjusted.confirmedSlots);
        assertEquals(0, background.pendingCount());
        assertTrue(button.active);
        assertTrue(tab.statusMessage().contains("Kept 1 enchanted stack(s)"), tab.statusMessage());
    }

    @Test
    void sellInventorySkipsListingsThatPayNothing() {
        tab.layoutForTests(List.of(new VaultApiClient.ShopListing("Material", COAL, 0, 7, COAL_ITEM)), 1);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        Button button = inventorySellButton();

        tab.sellListedFromInventory(client, List.of(stack(0, COAL_ITEM, 5)), removed, button, r -> { });

        assertEquals(List.of(), removed.attemptedSlots);
        assertTrue(button.active);
        assertTrue(tab.inventorySellStatus().contains("Left 1"), tab.inventorySellStatus());
    }

    @Test
    void sellInventoryDoesNothingWithoutLoadedListings() {
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        Button button = inventorySellButton();

        tab.sellListedFromInventory(client, List.of(stack(0, COAL_ITEM, 5)), removed, button, r -> { });

        assertEquals(List.of(), removed.attemptedSlots);
        assertEquals(0, background.pendingCount());
        assertTrue(button.active);
        assertTrue(tab.inventorySellStatus().contains("not loaded"), tab.inventorySellStatus());
    }

    /** The listings on screen may be older than the shop, so the sale goes by a fresh read. */
    @Test
    void sellInventoryGoesByWhatTheShopBuysNow() {
        listingServer("{\"category\":\"Material\",\"subcategory\":\"Sword\",\"sellPrice\":3,\"buyPrice\":7,"
            + "\"nativeItemId\":\"" + SWORD_ITEM + "\"}");
        tab.layoutForTests(List.of(mappedListing(COAL, COAL_ITEM)), 1);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        Button button = inventorySellButton();

        tab.withCurrentListings(client, button, current -> tab.sellListedFromInventory(
            client, current, List.of(stack(0, COAL_ITEM, 5)), removed, button, r -> { }));
        assertFalse(button.active, "a second press must be blocked while the shop is read");
        background.runNext();
        renderThread.runNext();

        assertEquals(List.of(), removed.attemptedSlots);
        assertTrue(button.active);
        assertTrue(tab.inventorySellStatus().contains("Left 1 stack(s) the shop does not buy"), tab.inventorySellStatus());
    }

    @Test
    void sellInventoryStopsWhenTheShopCannotBeRead() {
        failListingWith(500, "boom");
        Button button = inventorySellButton();
        AtomicInteger started = new AtomicInteger();

        tab.withCurrentListings(client, button, current -> started.incrementAndGet());
        background.runNext();
        renderThread.runNext();

        assertEquals(0, started.get());
        assertTrue(button.active);
        assertTrue(tab.inventorySellStatus().contains("nothing was sold"), tab.inventorySellStatus());
    }

    private static VaultApiClient.ShopListing mappedListing(String subcategory, String nativeItemId) {
        return new VaultApiClient.ShopListing("Material", subcategory, 3, 7, nativeItemId);
    }

    @Test
    void defaultSellSourceIsVault() {
        assertEquals(ShopTab.SellSource.VAULT, tab.sellSource(),
            "Vault must be the default -- see the class javadoc's Sell source section for why");
    }

    @Test
    void selectingASellSourceUpdatesTheField() {
        tab.selectSellSource(ShopTab.SellSource.INVENTORY);
        assertEquals(ShopTab.SellSource.INVENTORY, tab.sellSource());

        tab.selectSellSource(ShopTab.SellSource.VAULT);
        assertEquals(ShopTab.SellSource.VAULT, tab.sellSource());
    }

    /** Matches how {@link #selectingAQuantityResetsToOneOnRebuild} pins the quantity selector's identical reset. */
    @Test
    void sellSourceResetsToVaultOnRebuild() {
        tab.selectSellSource(ShopTab.SellSource.INVENTORY);
        assertEquals(ShopTab.SellSource.INVENTORY, tab.sellSource());

        tab.layoutForTests(listings(3), 3);

        assertEquals(ShopTab.SellSource.VAULT, tab.sellSource(),
            "a rebuild must not remember the previous sell-source choice");
    }

    /**
     * "Buy is completely unchanged" from the brief's done criteria: buying
     * always mints into the vault regardless of the toggle, since buying has
     * no analogous ambiguity for it to resolve.
     */
    @Test
    void buyIsUnaffectedByTheSellSourceToggle() {
        AtomicReference<String> requestBody = acceptCapturingBody("/api/shop/minecraft/buy");
        Button button = tradeButton();

        tab.selectSellSource(ShopTab.SellSource.INVENTORY);
        tab.buy(client, COAL, button);
        background.runNext();
        renderThread.runNext();

        assertTrue(requestBody.get().contains("\"subcategory\":\"Coal\""),
            "Buy must still mint into the vault regardless of the sell-source toggle: " + requestBody.get());
        assertEquals("Bought 1 Coal. Claim it from the Checkout tab.", tab.statusMessage());
    }

    // -- Layout: the toggle needed a line of its own, see the class javadoc's
    // Sell source section for why it could not share the quantity selector's.

    // -- nativeItemIdFor: the lookup that lets a row click resolve which
    // in-game item to filter the inventory scan for.

    @Test
    void nativeItemIdForResolvesFromTheCurrentListing() {
        tab.layoutForTests(List.of(mappedListing(COAL, COAL_ITEM)), 1);
        assertEquals(COAL_ITEM, tab.nativeItemIdFor(COAL));
    }

    @Test
    void nativeItemIdForReturnsNullWhenTheSubcategoryIsNotListed() {
        tab.layoutForTests(List.of(mappedListing(COAL, COAL_ITEM)), 1);
        assertNull(tab.nativeItemIdFor("Iron"));
    }

    /** The vault's {@code omitempty} degrade-gracefully contract, round-tripped through Gson as a {@code null} field. */
    @Test
    void nativeItemIdForReturnsNullWhenTheVaultCouldNotResolveAMapping() {
        tab.layoutForTests(List.of(new VaultApiClient.ShopListing("Material", "MysteryOre", 1, 2, null)), 1);
        assertNull(tab.nativeItemIdFor("MysteryOre"));
    }

    // -- Row-scoped Inventory sell dispatch: ShopTab#sellRowFromInventory,
    // the Inventory-mode counterpart to ShopTab#sell.

    private ShopTab.RowSellResult sellRowFromInventoryToCompletion(
        String subcategory, long targetQuantity, List<InventoryScanner.ScannedStack> matching,
        ShopTab.ConfirmingStackAdjuster adjustStack, Button button
    ) {
        AtomicReference<ShopTab.RowSellResult> result = new AtomicReference<>();
        tab.sellRowFromInventory(client, subcategory, targetQuantity, matching, adjustStack, button, result::set);
        drainInventorySell();
        return result.get();
    }

    /**
     * The regression property this whole feature is for, checked the same
     * way {@code sellDisablesTheRowAndReturnsBeforeTheVaultIsCalled} checks
     * it for a Vault-mode sell: the click handler must hand back control,
     * with the row disabled and the first stack's sell request not yet sent.
     * Issues #76/#78 flipped the order the class javadoc's Confirm-before-
     * crediting section describes: the stack's removal is confirmed
     * <em>before</em> the vault is asked, not after — so unlike the
     * pre-#76/#78 version of this test, {@code adjusted.confirmedSlots} is
     * already populated by the time this method returns.
     */
    @Test
    void sellingARowFromInventoryConfirmsRemovalBeforeTheVaultIsCalled() {
        AtomicInteger hits = acceptAt(SELL_DIRECT_PATH);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();
        Button button = tradeButton();

        tab.sellRowFromInventory(client, COAL, 1L, List.of(stack(0, COAL_ITEM, 5)), adjusted, button, r -> { });

        assertEquals(0, hits.get(), "the vault must not be called on the render thread");
        assertFalse(button.active, "the row must be disabled for the duration of the request");
        assertEquals("Selling up to 1 Coal from inventory...", tab.statusMessage());
        assertEquals(1, background.pendingCount());
        assertEquals(0, renderThread.pendingCount());
        assertEquals(List.of(0), adjusted.confirmedSlots,
            "the removal is confirmed before the vault is ever asked, not after");
    }

    /**
     * "Selling a row in Inventory mode against an item only in the player's
     * inventory (never imported) succeeds and removes the right quantity
     * from the right stack(s)" -- the brief's own done criterion, and its own
     * worked example: x64 spanning exactly two 32-stacks. Both stacks are
     * consumed in full, so both land on the whole-slot-clear path
     * ({@code remainingQuantity == 0}), not issue #58's new reduce path --
     * that is exactly what this test is for: confirming the fix did not
     * regress the case #57 already got right.
     */
    @Test
    void sellingAcrossTwoStacksReachesAnExactTarget() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 64L, List.of(
            stack(0, COAL_ITEM, 32),
            stack(1, COAL_ITEM, 32)
        ), adjusted, tradeButton());

        assertEquals(64, result.soldQuantity());
        assertTrue(result.reachedTarget());
        assertEquals(null, result.abortReason());
        assertEquals(List.of(0, 1), adjusted.confirmedSlots, "both stacks must have been adjusted");
        assertEquals(List.of(0L, 0L), adjusted.remainingQuantities,
            "both stacks were consumed in full, so both must take the whole-slot-clear path");
        assertEquals("Sold 64 Coal from your inventory.", tab.statusMessage());
        assertFalse(tab.statusIsError());
    }

    /**
     * The property that makes "up to" mean something: the loop must stop the
     * moment the target is met, not drain every matching stack it can find.
     */
    @Test
    void theLoopStopsOnceTheTargetIsReachedRatherThanSellingEveryMatchingStack() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 64L, List.of(
            stack(0, COAL_ITEM, 32),
            stack(1, COAL_ITEM, 32),
            stack(2, COAL_ITEM, 32)
        ), adjusted, tradeButton());

        assertEquals(64, result.soldQuantity());
        assertTrue(result.reachedTarget());
        assertEquals(List.of(0, 1), adjusted.confirmedSlots, "the third stack must never be touched once the target is met");
        assertEquals(2, sellDirectRequests.size(), "the third stack must never even be offered to the vault");
    }

    /**
     * The reported bug, fixed: selling x1 against a stack of 9 must sell (and
     * ask the vault to charge for) exactly 1, and leave exactly 8 behind in
     * the same slot rather than removing all 9. Before issue #58 this test
     * would have seen the stack fully removed, since {@code
     * removeImportedStack} was the only tool available.
     */
    @Test
    void sellingASingleUnitFromALargerStackLeavesTheCorrectRemainder() {
        AtomicReference<String> sellDirectBody = acceptCapturingBody(SELL_DIRECT_PATH);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(
            COAL, 1L, List.of(stack(0, COAL_ITEM, 9)), adjusted, tradeButton());

        assertEquals(1, result.soldQuantity(), "exactly the selected quantity must be sold, not the whole stack");
        assertTrue(result.reachedTarget());
        assertEquals(List.of(0), adjusted.confirmedSlots);
        assertEquals(List.of(8L), adjusted.remainingQuantities,
            "8 of the original 9 must remain -- issue #58's reduce-in-place path, not a full clear");
        assertTrue(sellDirectBody.get().contains("\"quantity\":1"),
            "the vault must only be charged for the 1 unit actually needed, not the whole stack: "
                + sellDirectBody.get());
    }

    /**
     * The reported bug's durability/enchantment half: a partial sale must
     * still leave the correct remainder carrying the original stack's own
     * item data, not a freshly reset one -- {@link ShopTab.ConfirmingStackAdjuster}
     * hands the adjuster the original {@link InventoryScanner.ScannedStack},
     * not just a slot index, precisely so the durability and enchantments
     * needed to rebuild the reduced stack ({@code
     * InventoryScanner#reduceImportedStack}) are still available.
     */
    @Test
    void aPartialSaleOfADamagedEnchantedItemPreservesItsDataForTheRemainder() {
        sellDirectServerPricingOnly(SWORD_ITEM);
        InventoryScanner.ScannedStack original = new InventoryScanner.ScannedStack(0,
            new VaultApiClient.ImportItem(SWORD_ITEM, 3, 800L, 1561L,
                List.of(new VaultApiClient.EnchantmentReport("sharpness", 5))));
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(
            "Sword", 1L, List.of(original), adjusted, tradeButton());

        assertEquals(1, result.soldQuantity());
        assertEquals(List.of(2L), adjusted.remainingQuantities);
        InventoryScanner.ScannedStack adjustedStack = adjusted.stacks.get(0);
        assertEquals(800L, adjustedStack.item().currentDurability(),
            "the reduced stack must be rebuilt from the original's own durability");
        assertEquals(1561L, adjustedStack.item().maxDurability());
        assertEquals(List.of(new VaultApiClient.EnchantmentReport("sharpness", 5)), adjustedStack.item().enchantments());
    }

    /**
     * The boundary case the brief calls out explicitly: when the target
     * exactly equals a stack's own count, there is no remainder to leave
     * behind, and the existing whole-slot-clear path must still apply --
     * not an unnecessary reduce-to-zero, which is not even legal grammar
     * (see {@code InventoryScanner#reduceImportedStack}'s javadoc: the
     * command's {@code count} argument is {@code integer(1, 99)}).
     */
    @Test
    void targetExactlyEqualsAStacksCountUsesTheWholeSlotClearPathNotAZeroRemainderReduce() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(
            COAL, 9L, List.of(stack(0, COAL_ITEM, 9)), adjusted, tradeButton());

        assertEquals(9, result.soldQuantity());
        assertTrue(result.reachedTarget());
        assertEquals(List.of(0L), adjusted.remainingQuantities,
            "the stack was consumed exactly, so remainingQuantity must be 0 -- the whole-slot-clear signal");
    }

    /**
     * Exact quantity spanning multiple stacks where the final stack needed is
     * only partially consumed: the first stack (5) is sold and cleared in
     * full, same as #57's original multi-stack case, and the second stack
     * (9) is only partly sold (3 of it) to reach the x8 target, leaving 6
     * behind rather than being drained or skipped. This is the combined case
     * -- spanning stacks <em>and</em> leaving a partial remainder -- that
     * exercises both the pre-#58 logic and the #58 fix together.
     */
    @Test
    void sellingAcrossMultipleStacksLeavesAPartialRemainderOnTheFinalStackNeeded() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 8L, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, COAL_ITEM, 9)
        ), adjusted, tradeButton());

        assertEquals(8, result.soldQuantity());
        assertTrue(result.reachedTarget());
        assertEquals(List.of(0, 1), adjusted.confirmedSlots);
        assertEquals(List.of(0L, 6L), adjusted.remainingQuantities,
            "the first stack must be fully cleared and the second left with 9 - 3 = 6");
        assertEquals(2, sellDirectRequests.size());
        assertTrue(sellDirectRequests.get(0).contains("\"quantity\":5"), sellDirectRequests.get(0));
        assertTrue(sellDirectRequests.get(1).contains("\"quantity\":3"),
            "only the 3 still needed may be sold from the second stack: " + sellDirectRequests.get(1));
    }

    /**
     * Fewer matching stacks than the requested quantity: the run sells
     * everything it can find and says so plainly, rather than treating a
     * merely-short sale as a failure. The single available stack is smaller
     * than what is still needed, so it is sold and removed whole -- the
     * short-sale case is orthogonal to issue #58's reduce-in-place fix, which
     * only ever applies to the stack that reaches the target.
     */
    @Test
    void sellingWithFewerMatchingStacksThanRequestedSellsWhatItCanFind() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 64L,
            List.of(stack(0, COAL_ITEM, 20)), adjusted, tradeButton());

        assertEquals(20, result.soldQuantity());
        assertFalse(result.reachedTarget());
        assertEquals(null, result.abortReason(), "running out of matching stacks is not an abort");
        assertEquals(List.of(0), adjusted.confirmedSlots);
        assertEquals(List.of(0L), adjusted.remainingQuantities, "the whole (insufficient) stack must still be cleared");
        assertFalse(tab.statusIsError(), "a short sale is not an error, just a smaller one");
        assertEquals("Sold 20 of 64 Coal from your inventory (that's all you had).", tab.statusMessage());
    }

    /**
     * "Selling a row in Inventory mode against an item the player doesn't
     * have (in inventory) fails gracefully with a clear status message, not
     * a freeze or a confusing error" -- the brief's other explicit done
     * criterion, verbatim.
     */
    @Test
    void sellingARowFromInventoryWithNothingMatchingFailsGracefullyWithNoVaultCall() {
        AtomicInteger hits = acceptAt(SELL_DIRECT_PATH);
        Button button = tradeButton();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(
            COAL, 16L, List.of(), new FakeConfirmingStackAdjuster(), button);

        assertEquals(0, hits.get(), "an empty match list must never reach the vault");
        assertEquals(0, result.soldQuantity());
        assertFalse(result.reachedTarget());
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().contains("don't have any Coal"), tab.statusMessage());
        assertTrue(button.active, "nothing was dispatched, so the button was never disabled to begin with");
    }

    /** Every matching stack is the same item, so one refusal means the rest would be refused too. */
    @Test
    void aRefusedStackStopsARowSellRunBeforeTheNextStackIsRemoved() {
        sellDirectServer(body -> 400);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 10L, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, COAL_ITEM, 5)
        ), adjusted, tradeButton());

        assertEquals(0, result.soldQuantity());
        assertFalse(result.reachedTarget());
        assertNotEquals(null, result.abortReason());
        assertEquals(List.of(0), adjusted.confirmedSlots, "nothing after the refusal may be removed");
        assertEquals(1, sellDirectRequests.size());
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().contains("may be lost"), tab.statusMessage());
    }

    @Test
    void aRowIsOnlySoldFromInventoryWhenItsListingPays() {
        tab.layoutForTests(List.of(
            mappedListing(COAL, COAL_ITEM),
            new VaultApiClient.ShopListing("Material", "Gravel", 0, 7, "minecraft:gravel")), 2);

        assertTrue(tab.shopPaysFor(COAL));
        assertFalse(tab.shopPaysFor("Gravel"));
        assertFalse(tab.shopPaysFor("Iron"));
    }

    /** Mirrors {@code aServerErrorAbortsTheRestOfTheRun}'s abort rule for the row-scoped loop. */
    @Test
    void aServerErrorAbortsARowSellRunPartway() {
        sellDirectServer(body -> body.contains(SWORD_ITEM) ? 500 : 200);
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 999L, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, SWORD_ITEM, 1),
            stack(2, COAL_ITEM, 5)
        ), adjusted, tradeButton());

        assertEquals(5, result.soldQuantity());
        assertFalse(result.reachedTarget());
        assertNotEquals(null, result.abortReason());
        assertEquals(List.of(0, 1), adjusted.confirmedSlots,
            "slot 1's removal was confirmed before the 500, so the run must stop rather than carry on to slot 2");
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().contains("Stopped early"), tab.statusMessage());
    }

    /**
     * A row's Sell action is one outstanding-request slot regardless of
     * which source fulfils it: {@link ShopTab#sellRowFromInventory} shares
     * {@code sell:<subcategory>} with {@link ShopTab#dispatchTrade}, so a
     * Vault-mode sell already in flight for a row must block an
     * Inventory-mode sell for that same row, the same double-dispatch guard
     * {@code secondClickWhileInFlightIsIgnored} pins for two Vault-mode
     * clicks in a row.
     */
    @Test
    void aRowSellFromInventorySharesTheInFlightKeyWithAVaultModeSellOnTheSameRow() {
        acceptAt("/api/shop/minecraft/sell");
        Button vaultButton = tradeButton();
        Button inventoryButton = tradeButton();

        tab.sell(client, COAL, vaultButton);
        assertFalse(vaultButton.active);

        tab.sellRowFromInventory(client, COAL, 1L, List.of(stack(0, COAL_ITEM, 5)),
            new FakeConfirmingStackAdjuster(), inventoryButton, r -> { });

        assertEquals(1, background.pendingCount(),
            "an Inventory-mode sell must not dispatch while a Vault-mode sell on the same row is outstanding");
        assertTrue(inventoryButton.active,
            "the button that lost the race is untouched -- nothing was ever dispatched for it");
    }

    /**
     * The mirror image: once the Vault-mode sell resolves and clears the
     * row's {@link ShopTab#inFlight} entry (indirectly, via package
     * internals {@code ShopTabTest} cannot see directly, so this drives it
     * through the same public dispatch/drain path every other test in this
     * class uses), an Inventory-mode sell for the same row is free to
     * dispatch.
     */
    @Test
    void aRowSellFromInventoryDispatchesOnceAnEarlierVaultModeSellOnTheSameRowCompletes() {
        acceptAt("/api/shop/minecraft/sell");
        sellDirectServerPricingOnly(COAL_ITEM);
        Button vaultButton = tradeButton();

        tab.sell(client, COAL, vaultButton);
        background.runNext();
        renderThread.runNext();
        assertTrue(vaultButton.active, "the vault-mode sell must have fully reconciled first");

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 5L,
            List.of(stack(0, COAL_ITEM, 5)), new FakeConfirmingStackAdjuster(), tradeButton());

        assertEquals(5, result.soldQuantity());
    }

    // ---------------------------------------------------------------------
    // Race-fix Finding 2 (sdd/issues-76-78-race-fix-brief.md): the bulk "Sell
    // inventory" button and a row's own Inventory-mode Sell shared no common
    // in-flight guard -- dispatchInventorySellStack never referenced
    // inFlight, and dispatchRowSellStack/sellRowFromInventory never
    // referenced inventorySellInFlight. Both scan and mutate the same live
    // inventory independently, and each path's removal/reduce confirmation is
    // purely state-based, so two overlapping runs could each independently
    // observe a slot as confirmed and each independently call the vault for
    // it. inventorySellInFlight is now shared by both paths.
    // ---------------------------------------------------------------------

    /**
     * Reproduces the race directly, per the brief's own prescription: dispatch
     * a bulk run with a remover that does not answer synchronously (genuinely
     * still pending), then attempt a row's Inventory-mode sell for the same
     * slot while the bulk run is still outstanding — assert the row attempt
     * is refused before it can ever reach {@link ShopTab#sellDirectItem}, then
     * release the bulk run's held confirmation and confirm only its own
     * single stack ever reaches the vault.
     */
    @Test
    void aRowInventorySellIsRefusedWhileTheBulkInventorySellIsStillPending() {
        sellDirectServerPricingOnly(COAL_ITEM);
        HoldingConfirmingRemover bulkRemover = new HoldingConfirmingRemover();
        HoldingConfirmingStackAdjuster rowAdjuster = new HoldingConfirmingStackAdjuster();
        Button bulkButton = inventorySellButton();
        Button rowButton = tradeButton();

        // Start the bulk run against slot 0 with a remover that never answers
        // on its own -- the chain is genuinely still pending, the same window
        // Finding 2 describes (removeImportedStackAndConfirm's real read-back
        // can take up to ~1.75s).
        tab.sellFromInventory(client, List.of(stack(0, COAL_ITEM, 5)), bulkRemover, bulkButton, r -> { });
        assertEquals(List.of(0), bulkRemover.attemptedSlots, "the bulk run's removal must have been attempted");

        // A row's Inventory-mode sell for the SAME slot's item lands while
        // that is still outstanding.
        tab.sellRowFromInventory(client, COAL, 5L, List.of(stack(0, COAL_ITEM, 5)), rowAdjuster, rowButton, r -> { });

        assertTrue(rowAdjuster.attemptedStacks.isEmpty(),
            "the row attempt must be refused outright -- its own removal/reduce must never even be "
                + "attempted while the bulk run is still pending");
        assertEquals(0, sellDirectRequests.size(), "neither run may have reached sellDirectItem yet");

        // Now let the bulk run's held confirmation land.
        bulkRemover.releaseAll(true);
        drainInventorySell();

        assertEquals(1, sellDirectRequests.size(), "only the bulk run's single stack may ever be sold");
    }

    /**
     * The mirror image of the test above: a row's Inventory-mode sell that is
     * still genuinely pending must itself block the bulk "Sell inventory"
     * button from starting, not just the other way around — {@link
     * ShopTab#sellFromInventory}'s own {@code inventorySellInFlight} check is
     * unchanged, but that field is now also set by a row's Inventory-mode
     * sell (race-fix Finding 2), which is what this pins.
     */
    @Test
    void theBulkInventorySellIsRefusedWhileARowInventorySellIsStillPending() {
        sellDirectServerPricingOnly(COAL_ITEM);
        HoldingConfirmingStackAdjuster rowAdjuster = new HoldingConfirmingStackAdjuster();
        FakeConfirmingRemover bulkRemover = new FakeConfirmingRemover();
        Button rowButton = tradeButton();
        Button bulkButton = inventorySellButton();

        // Start a row's Inventory-mode sell whose own removal/reduce never
        // answers on its own -- genuinely still pending, the mirror image of
        // the bulk-pending case above.
        tab.sellRowFromInventory(client, COAL, 5L, List.of(stack(0, COAL_ITEM, 5)), rowAdjuster, rowButton, r -> { });
        assertEquals(1, rowAdjuster.attemptedStacks.size(), "the row run's removal must have been attempted");

        AtomicReference<ShopTab.InventorySellResult> bulkResult = new AtomicReference<>();
        tab.sellFromInventory(client, List.of(stack(1, COAL_ITEM, 5)), bulkRemover, bulkButton, bulkResult::set);

        assertTrue(bulkRemover.attemptedSlots.isEmpty(),
            "the bulk run must be refused outright while a row's Inventory-mode sell is still pending -- its "
                + "own removal must never even be attempted");
        assertNull(bulkResult.get(), "a refused bulk run must never complete a run of its own");

        // Now let the row run's held confirmation land, and confirm it alone
        // reaches the vault.
        rowAdjuster.releaseAll(true);
        drainInventorySell();

        assertEquals(1, sellDirectRequests.size(), "only the row run's single stack may ever be sold");
    }

    // ---------------------------------------------------------------------
    // Shared trade-executor contention (issue #46). In production, ShopTab's
    // no-arg constructor wires both dispatchTrade (the row buttons) and
    // dispatchInventorySellStack (the "Sell inventory" loop) to the same
    // static TRADE_EXECUTOR -- exactly what `background` stands in for here,
    // since every test in this class hands the same ManualExecutor to both
    // sell/buy and sellFromInventory. The live report was "an individual
    // Sell/Buy times out after a Sell inventory run", with a wireshark trace
    // that actually showed a fast, correct 400 rather than a timeout for one
    // such click -- and a separate report of the game appearing to freeze
    // while spam-selling a row until the vault ran out of that item. These
    // tests use the fake executors to pin down what actually happens in both
    // scenarios, rather than theorizing from the class javadoc's shared-
    // executor reasoning alone.
    // ---------------------------------------------------------------------

    /**
     * The contention hypothesis, made precise. {@link #dispatchInventorySellStack}
     * only ever has one of its own tasks on {@code tradeExecutor} at a time --
     * stack {@code i + 1} is dispatched from inside the render-thread
     * continuation that reconciles stack {@code i}, not eagerly -- so a row
     * trade dispatched while a 20-stack run is under way cannot be sitting
     * behind more than the one stack currently queued/running: stacks 1-19
     * are simply not on the executor yet to queue behind. This is the
     * opposite of "waits behind the entire backlog" and is provable purely
     * from dispatch order on the fake executor, without needing real time to
     * pass.
     */
    @Test
    void aRowTradeQueuedDuringABulkSellRunWaitsBehindOnlyTheCurrentStackNotTheWholeBacklog() {
        sellDirectServerPricingOnly(COAL_ITEM);
        List<InventoryScanner.ScannedStack> manyStacks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            manyStacks.add(stack(i, COAL_ITEM, 1));
        }
        tab.sellFromInventory(client, manyStacks, new FakeConfirmingRemover(), inventorySellButton(), r -> { });

        // Stack 0 is the only bulk-sell request queued so far.
        assertEquals(1, background.pendingCount());

        // A row Sell lands right now -- "an individual sell during/shortly
        // after a Sell inventory run", the scenario from the report.
        AtomicInteger sellHits = acceptAt("/api/shop/minecraft/sell");
        Button rowButton = tradeButton();
        tab.sell(client, "Iron", rowButton);

        // If the row trade queued behind the run's entire remaining
        // backlog, there would need to be ~20 tasks ahead of it. There are
        // exactly two: stack 0 (already queued before the click) and the
        // row trade itself. Stacks 1-19 are not on the executor at all yet.
        assertEquals(2, background.pendingCount(),
            "only the one currently in-flight bulk stack sits ahead of the row trade -- not the other 19");

        background.runNext(); // stack 0's HTTP call
        assertEquals(1, sellDirectRequests.size());
        assertEquals(0, sellHits.get(), "the row trade has not run yet -- it was second in the FIFO queue");

        background.runNext(); // the row trade's HTTP call, ahead of stack 1
        assertEquals(1, sellHits.get(), "the row trade got through right behind the one stack that was ahead of it");
        assertEquals(1, sellDirectRequests.size(),
            "stack 1 still has not been dispatched -- it waits on stack 0's render-thread turn, not on the row trade");

        // Nothing is left stuck: draining the rest reconciles the row trade
        // and finishes the bulk run normally, regardless of the interleaving
        // above.
        drainInventorySell();

        assertTrue(rowButton.active, "the row trade must still come back re-enabled despite the contention");
        assertEquals("Sold 1 Iron.", tab.statusMessage());
        assertEquals(20, sellDirectRequests.size(), "the bulk run still sells every stack once drained");

        // And the row's in-flight tracking was actually cleared, not just
        // the button re-enabled by coincidence: a second click dispatches a
        // fresh request rather than being silently ignored as still in flight.
        tab.sell(client, "Iron", rowButton);
        assertEquals(1, background.pendingCount(), "a later click on the same row must be able to dispatch again");
    }

    /**
     * The other half of the contention question: does a row trade's
     * {@code inFlight} entry or button ever fail to clean up when it had to
     * wait behind a bulk-sell stack, which would look like a permanent
     * freeze rather than a bounded queueing delay? Traces
     * {@link ShopTab#dispatchTrade} end to end for a click issued while a
     * bulk stack is mid-flight: the completion callback in {@code dispatchTrade}
     * runs unconditionally after its try/catch (success, rejection, or
     * transport failure all reach {@code finishTrade}), so there is no path
     * from a queued-behind-bulk-sell row trade that leaves it disabled
     * forever.
     */
    @Test
    void aRowTradeThatWaitedBehindABulkStackStillFullyReconciles() {
        sellDirectServerPricingOnly(COAL_ITEM);
        tab.sellFromInventory(client, List.of(stack(0, COAL_ITEM, 1), stack(1, COAL_ITEM, 1)),
            new FakeConfirmingRemover(), inventorySellButton(), r -> { });

        // Queue a row trade right behind the in-flight first stack.
        rejectWith("/api/shop/minecraft/sell", 400, "insufficient quantity in vault");
        Button rowButton = tradeButton();
        tab.sell(client, "Iron", rowButton);
        assertFalse(rowButton.active, "disabled immediately on click, before anything has actually run");

        drainInventorySell();

        assertTrue(rowButton.active, "a rejected trade that had to wait behind a bulk stack must still re-enable");
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().contains("insufficient quantity in vault"), tab.statusMessage());
    }

    /**
     * The second report folded into #46: a freeze when spam-selling a row
     * until the vault has none of that item left. The vault's real
     * {@code Sell} handler (vault-worker/src/routes/shop.ts) answers "nothing
     * left to sell" as a plain, fast 400 -- {@code GetStoredItemByOwnerAndSubcategory}
     * plus a quantity comparison, no loop, no lock held across requests --
     * so this stands that shape up against the fake executors: several
     * successful sells, then the vault starts saying no. Each click must
     * still dispatch, resolve, and re-enable independently; if a request's
     * {@code inFlight} state ever failed to clear, the click after it could
     * not dispatch at all, which is exactly the "click does nothing, looks
     * frozen" symptom the report describes.
     */
    @Test
    void sellingARowRepeatedlyUntilTheVaultRunsOutOfItResolvesEachClickPromptlyAndNeverSticks() {
        AtomicInteger sellCount = new AtomicInteger();
        server.createContext("/api/shop/minecraft/sell", exchange -> {
            int n = sellCount.incrementAndGet();
            int status = n <= 2 ? 200 : 400;
            byte[] payload = (status == 200 ? "{\"balance\":10}" : "insufficient quantity in vault")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });

        for (int i = 0; i < 4; i++) {
            Button button = tradeButton();
            tab.sell(client, COAL, button);
            // If a previous click's inFlight entry had leaked, this click
            // would be silently dropped (dispatchTrade's inFlight.add guard)
            // rather than reaching the executor at all.
            assertEquals(1, background.pendingCount(), "click " + i + " must dispatch a fresh request");

            background.runNext();
            assertEquals(1, renderThread.pendingCount());
            renderThread.runNext();

            assertTrue(button.active, "click " + i + " must leave the row retryable either way");
            if (i < 2) {
                assertFalse(tab.statusIsError(), "click " + i + " should have succeeded (vault still had stock)");
            } else {
                assertTrue(tab.statusIsError(), "click " + i + " should be the vault's insufficient-quantity refusal");
                assertTrue(tab.statusMessage().contains("insufficient quantity in vault"), tab.statusMessage());
            }
        }
        assertEquals(4, sellCount.get(),
            "all four clicks reached the vault -- none was ever left stuck behind an earlier one");
    }

    // ---------------------------------------------------------------------
    // Real concurrency (issue #81). Every test above this point -- including
    // the contention tests just above -- uses ManualExecutor, a fake queue
    // driven by hand from the test thread via runNext(). That is exactly
    // right for pinning down *ordering* (what queues behind what, and in
    // which sequence), but it cannot, by construction, ever show two tasks
    // genuinely running at once: nothing on a ManualExecutor executes except
    // when the test thread calls runNext(), one call at a time. Issue #81 is
    // specifically about TRADE_EXECUTOR's *width* -- production went from
    // Executors.newSingleThreadExecutor(...) to
    // Executors.newFixedThreadPool(TRADE_POOL_SIZE, ...) -- so proving the
    // fix needs a real, multi-threaded executor sized exactly like
    // production, and a way to observe that a second, independent trade's
    // HTTP call is genuinely dispatched while a first, deliberately held
    // open one is still outstanding.
    // ---------------------------------------------------------------------

    /**
     * A {@link Queue}-backed {@link Executor} safe for concurrent {@code
     * execute()} calls from real background threads, but still drained one
     * task at a time by whichever thread calls {@link #awaitAndRunNext} --
     * this test's stand-in for {@code Minecraft.getInstance().execute(...)},
     * which is likewise a single-consumer queue no matter how many
     * background threads post to it (see the class javadoc's Threading
     * section for why that is what keeps a wider {@code TRADE_EXECUTOR} from
     * ever running two completions concurrently with each other). {@link
     * ManualExecutor} above is not reused here because its plain {@code
     * ArrayDeque} is not safe for concurrent producers -- fine for every
     * other test in this class, where only the test thread ever calls
     * {@code execute()}, but not here, where two real trade-executor threads
     * can call it at once.
     */
    private static final class ConcurrentManualExecutor implements Executor {
        private final Queue<Runnable> pending = new ConcurrentLinkedQueue<>();

        @Override
        public void execute(Runnable task) {
            pending.add(task);
        }

        /** Polls until a task is queued (or {@code timeoutSeconds} elapses), then runs it on the calling thread. */
        void awaitAndRunNext(long timeoutSeconds) throws InterruptedException {
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            Runnable task;
            while ((task = pending.poll()) == null) {
                if (System.nanoTime() > deadlineNanos) {
                    throw new IllegalStateException("nothing queued within " + timeoutSeconds + "s");
                }
                Thread.sleep(5);
            }
            task.run();
        }
    }

    /**
     * A second, independent fake vault for the two concurrency tests below --
     * deliberately not the class-level {@link #server}/{@link #client}, for a
     * mechanical reason: {@code HttpServer.setExecutor} must be called
     * <em>before</em> {@code start()} (it throws {@link IllegalStateException}
     * afterwards), and {@link #setUp} has already started {@link #server} with
     * its executor fixed at {@code null} by the time any {@code @Test} method
     * runs. Standing up a fresh server here, with a real executor installed
     * before it starts, is simpler than restructuring {@link #setUp} for two
     * tests out of the whole class.
     *
     * <p>That real, multi-threaded server-side executor is not incidental:
     * {@code HttpServer}'s default (what {@link #setUp} uses for every other
     * test) is single-threaded on the <em>server</em> side too -- its own
     * javadoc says that with no executor set, it "uses the thread which was
     * created by the {@code start()} method" for every exchange, serially.
     * Left on that default, this fake vault could never answer the Buy while
     * the Sell handler below is deliberately blocked, no matter how many
     * client-side threads {@code TRADE_EXECUTOR} has -- silently defeating
     * both tests by making the server, not the client, the bottleneck.
     *
     * <p>{@code sellStarted} counts down the instant a {@code /sell} request
     * reaches the handler, which then blocks until {@code releaseSell}
     * counts down -- a genuinely held-open request, not a fixed sleep.
     * {@code buyStarted} counts down the instant a {@code /buy} request
     * reaches its handler, which answers immediately. Implements {@link
     * AutoCloseable} so a test can {@code try}-with-resources it rather than
     * repeat the two-line teardown ({@code server.stop}, {@code
     * executor.shutdownNow}) {@link #tearDown} already does for the shared one.
     */
    private record FakeVaultWithHeldSell(
        HttpServer server,
        VaultApiClient client,
        ExecutorService serverExecutor,
        CountDownLatch sellStarted,
        CountDownLatch releaseSell,
        CountDownLatch buyStarted
    ) implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
            serverExecutor.shutdownNow();
        }
    }

    private static FakeVaultWithHeldSell startFakeVaultWithHeldSellAndImmediateBuy() throws IOException {
        HttpServer fakeVault = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        ExecutorService fakeVaultExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "test-fake-vault-server");
            t.setDaemon(true);
            return t;
        });
        fakeVault.setExecutor(fakeVaultExecutor); // must precede start() -- see the class javadoc above.

        CountDownLatch sellStarted = new CountDownLatch(1);
        CountDownLatch releaseSell = new CountDownLatch(1);
        fakeVault.createContext("/api/shop/minecraft/sell", exchange -> {
            sellStarted.countDown();
            try {
                releaseSell.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] payload = "{\"balance\":10}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        CountDownLatch buyStarted = new CountDownLatch(1);
        fakeVault.createContext("/api/shop/minecraft/buy", exchange -> {
            buyStarted.countDown();
            byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });

        fakeVault.start();
        VaultApiClient fakeVaultClient = new VaultApiClient("http://localhost:" + fakeVault.getAddress().getPort(), "test-token");
        return new FakeVaultWithHeldSell(fakeVault, fakeVaultClient, fakeVaultExecutor, sellStarted, releaseSell, buyStarted);
    }

    /**
     * The actual proof this issue asked for: with the fix, an independent
     * Buy's HTTP call reaches the vault while a Sell is still deliberately
     * held open, using a real {@code Executors.newFixedThreadPool(ShopTab.TRADE_POOL_SIZE, ...)}
     * -- the exact width production configures {@code TRADE_EXECUTOR} with,
     * referenced via the package-private {@link ShopTab#TRADE_POOL_SIZE} so
     * this cannot silently drift out of sync with production -- rather than
     * the {@link ManualExecutor} every other test in this class uses.
     *
     * <p>This is not a tautology: {@link
     * #independentTradesDoNotRunConcurrentlyAgainstTheOldSingleThreadedExecutor}
     * below runs the identical scenario -- same held-open Sell, same
     * independent Buy, same assertions -- against {@code
     * Executors.newSingleThreadExecutor(...)}, the exact shape {@code
     * TRADE_EXECUTOR} had before this fix, and that test passes precisely
     * because the Buy does <em>not</em> get through. The only variable
     * between the two tests is the executor's pool size, so this test
     * passing (and its sibling passing on the opposite assertion) is a real,
     * constructive proof that widening the pool is what changed the
     * behaviour -- not a coincidence of test timing.
     */
    @Test
    void independentTradesRunConcurrentlyOnceTheExecutorIsWidened() throws InterruptedException, IOException {
        try (FakeVaultWithHeldSell vault = startFakeVaultWithHeldSellAndImmediateBuy()) {
            ExecutorService realPool = Executors.newFixedThreadPool(ShopTab.TRADE_POOL_SIZE, r -> {
                Thread t = new Thread(r, "test-mmocpg-shop-trade");
                t.setDaemon(true);
                return t;
            });
            ConcurrentManualExecutor realRenderThread = new ConcurrentManualExecutor();
            ShopTab realTab = new ShopTab(realPool, realRenderThread);
            try {
                Button sellButton = tradeButton();
                Button buyButton = tradeButton();

                // Dispatch the Sell first -- its HTTP call blocks inside the
                // server handler above until releaseSell counts down.
                realTab.sell(vault.client(), COAL, sellButton);
                assertTrue(vault.sellStarted().await(5, TimeUnit.SECONDS),
                    "sanity: the Sell's HTTP call must actually reach the vault before this test can prove anything");

                // Dispatch an independent Buy for a different row/direction
                // while the Sell is still genuinely held open on the server.
                // Under the old single-threaded executor this task would sit
                // queued behind the Sell's still-running task and never even
                // be picked up -- see the sibling test below, which asserts
                // exactly that.
                realTab.buy(vault.client(), "Iron", buyButton);
                assertTrue(vault.buyStarted().await(5, TimeUnit.SECONDS),
                    "an independent Buy must reach the vault while the Sell is still held open -- only possible if "
                        + "TRADE_EXECUTOR genuinely runs more than one trade at a time");

                // Let the held Sell finish now that concurrency is proven,
                // then drain both completions off the single-consumer
                // render-thread stand-in -- exactly one task each, since
                // dispatchTrade posts its finishTrade continuation exactly
                // once per trade.
                vault.releaseSell().countDown();
                realRenderThread.awaitAndRunNext(5);
                realRenderThread.awaitAndRunNext(5);

                assertTrue(sellButton.active, "the Sell row must re-enable once its (delayed) answer lands");
                assertTrue(buyButton.active, "the Buy row must re-enable once its answer lands");
                assertFalse(realTab.statusMessage().isEmpty());
            } finally {
                realPool.shutdownNow();
            }
        }
    }

    /**
     * The negative control for the test above, and what turns it from an
     * assumption about the old code into a demonstrated fact: the identical
     * held-open-Sell / independent-Buy scenario, against {@code
     * Executors.newSingleThreadExecutor(...)} -- the exact shape {@code
     * TRADE_EXECUTOR} had before this fix. The independent Buy must
     * genuinely fail to reach the vault while the single thread is still
     * occupied running the held-open Sell, which is the precise bug report
     * behind issue #81: a slow-but-connected request (bounded by {@code
     * VaultApiClient}'s 10s request timeout, not its 3s connect timeout) held
     * the executor's one thread and froze every other row for the whole
     * window. A short, bounded wait (300ms, not the full request timeout) is
     * enough to prove the Buy has not gotten through -- if it were merely
     * slow rather than genuinely blocked, releasing the Sell only afterwards
     * would still leave the Buy stuck.
     */
    @Test
    void independentTradesDoNotRunConcurrentlyAgainstTheOldSingleThreadedExecutor() throws InterruptedException, IOException {
        try (FakeVaultWithHeldSell vault = startFakeVaultWithHeldSellAndImmediateBuy()) {
            ExecutorService singleThreadPool = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "test-mmocpg-shop-trade-old-single");
                t.setDaemon(true);
                return t;
            });
            ConcurrentManualExecutor realRenderThread = new ConcurrentManualExecutor();
            ShopTab realTab = new ShopTab(singleThreadPool, realRenderThread);
            try {
                Button sellButton = tradeButton();
                Button buyButton = tradeButton();

                realTab.sell(vault.client(), COAL, sellButton);
                assertTrue(vault.sellStarted().await(5, TimeUnit.SECONDS), "sanity: the Sell must still dispatch");

                realTab.buy(vault.client(), "Iron", buyButton);
                assertFalse(vault.buyStarted().await(300, TimeUnit.MILLISECONDS),
                    "against the OLD single-threaded executor, the independent Buy must NOT reach the vault while "
                        + "the Sell is still queued behind it on the one shared thread -- this is the freeze issue #81 fixes");

                // Clean-up path, not part of the proof above: release the
                // Sell so the pool's one thread can drain and the
                // still-queued Buy eventually runs too, confirming nothing is
                // permanently stuck -- only delayed, which is the old
                // behaviour's actual shape.
                vault.releaseSell().countDown();
                assertTrue(vault.buyStarted().await(5, TimeUnit.SECONDS), "once the Sell releases, the queued Buy finally runs");
                realRenderThread.awaitAndRunNext(5);
                realRenderThread.awaitAndRunNext(5);
                assertTrue(sellButton.active);
                assertTrue(buyButton.active);
            } finally {
                singleThreadPool.shutdownNow();
            }
        }
    }

    // ---------------------------------------------------------------------
    // Async listing fetch (issue #46, second pass). build() used to call
    // getShopListing() inline on the render thread, the "accepted Phase 1
    // tradeoff" this class's own class javadoc used to call out -- until a
    // live re-test found VaultScreen.switchTo runs build() synchronously
    // from a tab button's own click handler, so a slow vault froze the whole
    // game on every tab open or switch, not just once. fetchListing is the
    // package-private seam that lets these tests drive the same
    // fetch-then-apply logic without a live VaultScreen -- same concession
    // sell/buy already give this class. See the class javadoc's "Why a
    // rebuild mid-fetch cannot corrupt the row buttons" section for the
    // reasoning the staleness test below pins down.
    // ---------------------------------------------------------------------

    private static final String LISTING_PATH = "/api/shop/minecraft";

    private static String listingJson(String subcategory, long sellPrice, long buyPrice) {
        return "{\"category\":\"resource\",\"subcategory\":\"" + subcategory
            + "\",\"sellPrice\":" + sellPrice + ",\"buyPrice\":" + buyPrice + "}";
    }

    /**
     * Like {@link #listingJson}, but with the {@code nativeItemId} key issue
     * #57 added to the vault's {@code shopListingResponse} — omitted by
     * {@link #listingJson} itself so that helper still stands in for the
     * vault's {@code omitempty} contract on an unmapped subcategory.
     */
    private static String listingJsonWithNativeItemId(String subcategory, long sellPrice, long buyPrice, String nativeItemId) {
        return "{\"category\":\"resource\",\"subcategory\":\"" + subcategory
            + "\",\"sellPrice\":" + sellPrice + ",\"buyPrice\":" + buyPrice
            + ",\"nativeItemId\":\"" + nativeItemId + "\"}";
    }

    private void listingServer(String... listingsJson) {
        server.createContext(LISTING_PATH, exchange -> {
            byte[] payload = ("[" + String.join(",", listingsJson) + "]").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
    }

    private AtomicInteger failListingWith(int status, String body) {
        AtomicInteger hits = new AtomicInteger();
        server.createContext(LISTING_PATH, exchange -> {
            hits.incrementAndGet();
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        return hits;
    }

    /**
     * The regression this whole change is for. {@code ShopTab.build} used to
     * call {@code getShopListing} inline, so a slow vault froze the whole
     * game on every tab open. The dispatch must hand back control with the
     * request not yet sent, and a loading state must be visible immediately
     * rather than leaving the previous (or a blank) screen up.
     */
    @Test
    void fetchListingReturnsBeforeTheVaultIsCalledAndShowsLoadingImmediately() {
        AtomicInteger hits = failListingWith(500, "should not be reached synchronously");

        tab.fetchListing(client);

        assertEquals(0, hits.get(), "the vault must not have been called on the calling thread");
        assertTrue(tab.listingsLoading(), "a loading state must be visible the instant the fetch is dispatched");
        assertEquals(1, background.pendingCount(), "the call must be queued for the fetch executor");
        assertEquals(0, renderThread.pendingCount());
    }

    /** Once both fake executors are drained, the real listing replaces the loading state. */
    @Test
    void realListingAppearsOnceTheFetchIsDrained() {
        listingServer(listingJson("Coal", 1, 2), listingJson("Iron", 3, 4));

        tab.fetchListing(client);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.listingsLoading());
        assertFalse(tab.statusIsError());
        assertEquals(2, tab.visibleListings().size());
        assertEquals("Coal", tab.visibleListings().getFirst().subcategory());
    }

    /**
     * The end-to-end round trip for issue #57's new field: the vault's JSON
     * carries {@code nativeItemId}, and {@link VaultApiClient.ShopListing}
     * actually deserializes it via Gson, not just parses in isolation the way
     * a unit test constructing the record directly would leave unverified.
     */
    @Test
    void fetchedListingsCarryTheNativeItemIdWhenTheVaultProvidesOne() {
        listingServer(listingJsonWithNativeItemId("Coal", 3, 7, COAL_ITEM));

        tab.fetchListing(client);
        background.runNext();
        renderThread.runNext();

        assertEquals(COAL_ITEM, tab.visibleListings().getFirst().nativeItemId());
    }

    /**
     * The Go side's {@code omitempty} means the key is simply absent for an
     * unmapped subcategory, not present-and-empty — Gson leaves the record
     * field {@code null} in that case, which this pins so a future change to
     * either side's JSON shape cannot silently start sending (or expecting)
     * an empty string instead.
     */
    @Test
    void fetchedListingsToleratesAMissingNativeItemId() {
        listingServer(listingJson("Coal", 3, 7));

        tab.fetchListing(client);
        background.runNext();
        renderThread.runNext();

        assertNull(tab.visibleListings().getFirst().nativeItemId());
    }

    /** A failure reaches the error branch and clears loading, same as the old synchronous catch block did. */
    @Test
    void aFailedListingFetchReportsTheErrorAndClearsLoading() {
        failListingWith(500, "vault is unwell");

        tab.fetchListing(client);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.listingsLoading());
        assertTrue(tab.visibleListings().isEmpty());
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().startsWith("Failed to load shop: "), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("500"), tab.statusMessage());
    }

    /** A transport failure — the case that produced the freeze in the first place — reaches the same error branch. */
    @Test
    void anUnreachableVaultDuringListingFetchReportsAnErrorAndClearsLoading() throws IOException {
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");

        tab.fetchListing(unreachable);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.listingsLoading());
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().startsWith("Failed to load shop: "), tab.statusMessage());
    }

    /**
     * The rebuild-mid-fetch case the brief calls out: a player who switches
     * away and back to Shop before the first listing fetch lands dispatches a
     * second one on the same instance. Whichever answers <em>last</em> must
     * not automatically win — a stale listing being applied could not just
     * show wrong prices, it could also have {@link ShopTab#applyListing}
     * (via {@code buildRows}) add a second set of row buttons on top of
     * whatever the current build already put on screen. Two separate fake
     * vaults stand in for two distinguishably different listings, so a
     * wrong-one-won bug would show up as the first vault's listing surviving
     * instead of the second's.
     */
    @Test
    void aStaleListingFetchThatLandsAfterANewerOneIsDiscarded() throws IOException {
        listingServer(listingJson("first-build-item", 1, 2));

        HttpServer secondServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        secondServer.setExecutor(null);
        secondServer.createContext(LISTING_PATH, exchange -> {
            byte[] payload = ("[" + listingJson("second-build-item", 5, 6) + "]").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        secondServer.start();
        try {
            VaultApiClient secondClient =
                new VaultApiClient("http://localhost:" + secondServer.getAddress().getPort(), "test-token");

            // Simulates: build() (dispatches fetch #1), tab switch away, tab
            // switch back before fetch #1 lands (dispatches fetch #2) — both
            // against the SAME ShopTab instance, exactly as VaultScreen would
            // reuse it across tab switches.
            tab.fetchListing(client);
            tab.fetchListing(secondClient);

            assertEquals(2, background.pendingCount(), "both fetches must have been dispatched");

            // Drain in dispatch order: fetch #1's background work, then
            // fetch #2's — mirroring the real executors, where the single
            // background thread processes tasks strictly in dispatch order.
            background.runNext();
            background.runNext();
            assertEquals(2, renderThread.pendingCount());

            // Fetch #1's render-thread continuation runs first (it was
            // enqueued first) and must be discarded as superseded...
            renderThread.runNext();
            assertTrue(tab.listingsLoading(), "the second (live) fetch is still outstanding");
            // ...then fetch #2's lands and is the one actually applied.
            renderThread.runNext();

            assertFalse(tab.listingsLoading());
            assertEquals(1, tab.visibleListings().size(),
                "the stale first fetch must not have left extra listings behind");
            assertEquals("second-build-item", tab.visibleListings().getFirst().subcategory(),
                "only the most recently dispatched build's answer may be applied");
        } finally {
            secondServer.stop(0);
        }
    }

    /**
     * The gap {@code VaultTab.discard()} closes: switching away to a
     * <em>different</em> tab, not back to Shop, used to leave a still-
     * outstanding listing fetch with nothing to invalidate it — {@code
     * buildGeneration} unchanged because {@link ShopTab#build} was never
     * called again — so it would land and {@link ShopTab#applyListing} would
     * call {@code buildRows}, adding a fresh set of row buttons to {@code
     * VaultScreen} on top of whatever tab the player had actually switched
     * to; a live report caught exactly this happening under Checkout's own
     * widgets. {@code discard()} is {@code VaultScreen.switchTo}'s call, not
     * a rebuild, so this drives it directly rather than through {@link
     * ShopTab#fetchListing} a second time.
     */
    @Test
    void aListingFetchStillOutstandingWhenTheTabIsSwitchedAwayFromIsDiscarded() {
        listingServer(listingJson("first-build-item", 1, 2));

        tab.fetchListing(client);
        tab.discard();

        background.runNext();
        renderThread.runNext();

        assertTrue(tab.listingsLoading(), "a discarded fetch must not clear the loading state it can no longer speak for");
        assertEquals(0, tab.visibleListings().size(), "a discarded fetch's listing must never be applied");
    }

    @Test
    void onAServerThatDoesTheVaultWorkNothingIsRemovedOrTraded() {
        sellDirectServerPricingOnly(COAL_ITEM);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        FakeConfirmingStackAdjuster adjusted = new FakeConfirmingStackAdjuster();
        try (ServerMode server = ServerMode.enter()) {
            tab.sellFromInventory(client, List.of(stack(0, COAL_ITEM, 5)), removed, inventorySellButton(), r -> { });
            tab.sellRowFromInventory(client, COAL, 5, List.of(stack(0, COAL_ITEM, 5)), adjusted, tradeButton(), r -> { });
            tab.buy(client, COAL, tradeButton());
            tab.sell(client, COAL, tradeButton());
        }
        assertEquals(List.of(), removed.confirmedSlots);
        assertEquals(List.of(), adjusted.confirmedSlots);
        assertEquals(0, background.pendingCount(), "no vault call may be queued");
    }
}
