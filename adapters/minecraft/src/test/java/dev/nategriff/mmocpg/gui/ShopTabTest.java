package dev.nategriff.mmocpg.gui;

import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.InventoryScanner;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntConsumer;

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

    /**
     * The row budget the window is sized against: whatever fits between the
     * first row and the strip reserved for "Back to Game", less one row kept for
     * the status line.
     */
    @Test
    void rowCapacityLeavesRoomForTheStatusLineAndTheCloseButton() {
        // 82 (first row, below the quantity selector and the issue #57 sell-
        // source toggle) + 6*22 (rows) + 34 (reserved) = 248 -> 6 rows fit, 5 offered.
        assertEquals(5, ShopTab.rowCapacity(248));
        assertEquals(0, ShopTab.rowCapacity(100), "a window too short for two rows offers none");
        assertEquals(0, ShopTab.rowCapacity(0), "and a degenerate height must not go negative");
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

    /** Collects the slots the run asked to have emptied, in order. */
    private static final class RemovedSlots implements IntConsumer {
        private final List<Integer> slots = new ArrayList<>();

        @Override
        public void accept(int slotIndex) {
            slots.add(slotIndex);
        }
    }

    /**
     * Collects how {@link ShopTab#dispatchRowSellStack} adjusted each stack it
     * sold from, in order — the row-scoped counterpart of {@link
     * RemovedSlots}, distinguishing a full clear from issue #58's new
     * reduce-in-place path the way production's real {@link
     * ShopTab.StackAdjuster} (built in {@code ShopTab#sellRowFromInventory(VaultScreen,
     * String, Button)}) does: {@code remainingQuantity <= 0} means the slot
     * was emptied, a positive value means it was left holding that many.
     */
    private static final class RowSellAdjustments implements ShopTab.StackAdjuster {
        private final List<Integer> slots = new ArrayList<>();
        private final List<Long> remainingQuantities = new ArrayList<>();
        /** The exact {@link InventoryScanner.ScannedStack} handed to each call, so a test can inspect its item data. */
        private final List<InventoryScanner.ScannedStack> stacks = new ArrayList<>();

        @Override
        public void adjust(InventoryScanner.ScannedStack stack, long remainingQuantity) {
            slots.add(stack.slotIndex());
            remainingQuantities.add(remainingQuantity);
            stacks.add(stack);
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
        IntConsumer removeStack,
        Button button
    ) {
        AtomicReference<ShopTab.InventorySellResult> result = new AtomicReference<>();
        targetTab.sellFromInventory(targetClient, scanned, removeStack, button, result::set);
        drainInventorySell();
        return result.get();
    }

    private ShopTab.InventorySellResult sellFromInventoryToCompletion(
        List<InventoryScanner.ScannedStack> scanned, IntConsumer removeStack, Button button
    ) {
        return sellFromInventoryToCompletion(tab, client, scanned, removeStack, button);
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
    void sellFromInventoryReturnsBeforeTheVaultIsCalledForTheFirstStack() {
        AtomicInteger hits = acceptAt(SELL_DIRECT_PATH);
        RemovedSlots removed = new RemovedSlots();
        Button button = inventorySellButton();

        tab.sellFromInventory(client, List.of(stack(0, COAL_ITEM, 5)), removed, button, r -> { });

        assertEquals(0, hits.get(), "the vault must not be called on the render thread");
        assertFalse(button.active, "the button must be disabled for the run's whole duration, not just after a sale");
        assertEquals(1, background.pendingCount(), "the first stack's request must be queued for the trade executor");
        assertEquals(0, renderThread.pendingCount());
        assertTrue(removed.slots.isEmpty(), "nothing may be removed before the vault confirms it");
    }

    /**
     * The other half of "not optional" in {@code sellFromInventory}'s javadoc:
     * the loop must never have more than one stack's request outstanding at
     * once. Three sellable stacks queued should still produce exactly one
     * pending background task at a time, with the next one appearing only
     * after the render thread has reconciled (and, here, removed) the one
     * before it.
     */
    @Test
    void sellFromInventoryDispatchesOnlyOneStackAtATime() {
        sellDirectServerPricingOnly(COAL_ITEM);
        RemovedSlots removed = new RemovedSlots();
        Button button = inventorySellButton();

        tab.sellFromInventory(client, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, COAL_ITEM, 5),
            stack(2, COAL_ITEM, 5)
        ), removed, button, r -> { });

        assertEquals(1, background.pendingCount(), "only the first stack's request may be outstanding");
        background.runNext();
        assertEquals(0, background.pendingCount(),
            "the second stack must not be dispatched before the first is reconciled");
        assertEquals(1, renderThread.pendingCount());

        renderThread.runNext();

        assertEquals(List.of(0), removed.slots, "the first stack's removal must land before the second is dispatched");
        assertEquals(1, background.pendingCount(), "reconciling the first stack dispatches exactly the second, not more");
        assertEquals(1, sellDirectRequests.size());
    }

    /**
     * The property the whole one-request-per-stack design exists for: the vault
     * paid for two of these three stacks, so exactly those two slots may be
     * emptied. Removing the refused one would destroy an item nobody bought.
     */
    @Test
    void sellingFromInventoryRemovesOnlyTheStacksTheVaultPaidFor() {
        sellDirectServerPricingOnly(COAL_ITEM);
        RemovedSlots removed = new RemovedSlots();
        Button button = inventorySellButton();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(
            stack(0, COAL_ITEM, 12),
            stack(1, SWORD_ITEM, 1),
            stack(7, COAL_ITEM, 30)
        ), removed, button);

        assertEquals(List.of(0, 7), removed.slots, "only the sold slots may be emptied");
        assertEquals(2, result.soldCount());
        assertEquals(1, result.skippedCount());
        assertEquals(null, result.abortReason(), "a 400 is an expected refusal, not an abort");
        assertFalse(tab.inventorySellIsError());
        assertTrue(tab.inventorySellStatus().contains("2"), tab.inventorySellStatus());
        assertTrue(tab.inventorySellStatus().contains("1 not sellable"), tab.inventorySellStatus());
    }

    /**
     * A refusal on the very first stack must not end the run — a player whose
     * first inventory slot holds a pickaxe would otherwise never sell anything.
     */
    @Test
    void aRefusedStackIsSkippedRatherThanAbortingTheRun() {
        sellDirectServerPricingOnly(COAL_ITEM);
        RemovedSlots removed = new RemovedSlots();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(
            stack(0, SWORD_ITEM, 1),
            stack(1, COAL_ITEM, 5),
            stack(2, COAL_ITEM, 5)
        ), removed, inventorySellButton());

        assertEquals(3, sellDirectRequests.size(), "every stack must still have been offered to the vault");
        assertEquals(List.of(1, 2), removed.slots);
        assertEquals(2, result.soldCount());
        assertEquals(1, result.skippedCount());
    }

    /**
     * The other side of that rule: anything that is <em>not</em> a 400 is the
     * vault being unwell, so the run stops rather than retrying it once per
     * inventory slot. The already-sold stack still goes, since it really was
     * paid for.
     */
    @Test
    void aServerErrorAbortsTheRestOfTheRun() {
        sellDirectServer(body -> body.contains(SWORD_ITEM) ? 500 : 200);
        RemovedSlots removed = new RemovedSlots();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, SWORD_ITEM, 1),
            stack(2, COAL_ITEM, 5)
        ), removed, inventorySellButton());

        assertEquals(2, sellDirectRequests.size(), "the run must stop at the failure, not carry on to slot 2");
        assertEquals(List.of(0), removed.slots);
        assertEquals(1, result.soldCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(tab.inventorySellIsError());
        assertTrue(tab.inventorySellStatus().contains("Stopped early"), tab.inventorySellStatus());
    }

    /**
     * A transport failure — an unreachable vault — is the same abort, and must
     * cost one connect timeout rather than one per inventory slot. Nothing was
     * sold, so nothing may be destroyed.
     */
    @Test
    void anUnreachableVaultAbortsWithoutRemovingAnything() throws IOException {
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");
        RemovedSlots removed = new RemovedSlots();
        Button button = inventorySellButton();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(tab, unreachable, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, COAL_ITEM, 5)
        ), removed, button);

        assertTrue(removed.slots.isEmpty(), "an unsold stack must survive");
        assertEquals(0, result.soldCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(tab.inventorySellIsError());
        assertTrue(button.active, "nothing was sold, so an immediate retry is safe");
    }

    /**
     * The double-click guard, and the one place this differs from the row
     * buttons above. {@code InventoryScanner.removeImportedStack} sends a
     * command and returns without waiting for the server to apply it, so a
     * second run right afterwards could re-scan stacks that are still visible
     * client-side and sell them a second time — real coin for one stack. Same
     * discipline {@link ImportTab} uses: if anything sold, the button is done
     * until the tab is rebuilt.
     */
    @Test
    void aRunThatSoldSomethingDisablesTheButton() {
        sellDirectServerPricingOnly(COAL_ITEM);
        Button button = inventorySellButton();

        sellFromInventoryToCompletion(List.of(stack(0, COAL_ITEM, 5)), new RemovedSlots(), button);

        assertFalse(button.active, "a run that removed stacks must not be immediately repeatable");
    }

    /**
     * ...and the converse: a run that sold nothing removed nothing, so the
     * client's inventory view is exactly what it was and retrying costs nothing.
     * This also covers the guard added by issue #41: the button is disabled
     * pre-emptively for the run's whole duration now (not just after a sale),
     * so a run that ends up selling nothing must hand it back explicitly rather
     * than simply never having touched it.
     */
    @Test
    void aRunThatSoldNothingLeavesTheButtonEnabled() {
        sellDirectServerPricingOnly(); // every stack refused
        Button button = inventorySellButton();

        ShopTab.InventorySellResult result =
            sellFromInventoryToCompletion(List.of(stack(0, SWORD_ITEM, 1)), new RemovedSlots(), button);

        assertEquals(0, result.soldCount());
        assertEquals(1, result.skippedCount());
        assertTrue(button.active, "nothing was removed, so the player may retry without leaving the tab");
    }

    @Test
    void anEmptyInventorySaysSoAndLeavesTheButtonEnabled() {
        sellDirectServerPricingOnly(COAL_ITEM);
        Button button = inventorySellButton();

        ShopTab.InventorySellResult result = sellFromInventoryToCompletion(List.of(), new RemovedSlots(), button);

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
        sellFromInventoryToCompletion(List.of(stack(0, COAL_ITEM, 7)), new RemovedSlots(), inventorySellButton());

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

        sellFromInventoryToCompletion(List.of(stack(0, COAL_ITEM, 5)), new RemovedSlots(), inventorySellButton());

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
        ), new RemovedSlots(), firstButton, firstResult::set);

        ShopTab reopened = new ShopTab(background, renderThread);
        AtomicReference<ShopTab.InventorySellResult> secondResult = new AtomicReference<>();
        reopened.sellFromInventory(client, List.of(stack(0, COAL_ITEM, 5)),
            new RemovedSlots(), secondButton, secondResult::set);

        assertEquals(1, background.pendingCount(),
            "a fresh ShopTab standing in for a screen reopen must not start a second run while one is outstanding");
        assertNull(secondResult.get(), "the second, refused call must never complete a run of its own");

        drainInventorySell();

        assertEquals(2, firstResult.get().soldCount(), "the original run must still complete normally");
        assertEquals(2, sellDirectRequests.size(), "only the first run's two stacks should ever have reached the vault");
        assertNull(secondResult.get());
    }

    /**
     * The layout budget the new button is placed against: it shares the
     * quantity selector's line, which sits in the gap between the tab bar
     * (bottom edge y=40) and the first listing row, and must clear the
     * scrollbar gutter on the narrowest window Minecraft's GUI scaling
     * produces.
     */
    @Test
    void theInventorySellButtonFitsBesideTheQuantitySelector() {
        assertTrue(ShopTab.inventorySellButtonLeft() >= ShopTab.quantitySelectorRight(),
            "the button must start clear of the last quantity toggle");
        assertTrue(ShopTab.inventorySellButtonRight() <= ShopTab.scrollbarLeft(320),
            "and must not reach into the scrollbar gutter at the minimum GUI-scaled width");
        assertTrue(ShopTab.quantitySelectorBottom() <= ShopTab.rowStartY(),
            "the whole selector line must sit above the first listing row");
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

        sellFromInventoryToCompletion(List.of(stack(0, COAL_ITEM, 5)), new RemovedSlots(), inventorySellButton());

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

    @Test
    void theSellSourceSelectorFitsAtTheMinimumWidthWithoutCollidingWithAnythingElse() {
        assertTrue(ShopTab.sellSourceSelectorRight() <= ShopTab.scrollbarLeft(320),
            "the toggle must not reach into the scrollbar gutter at the minimum GUI-scaled width");
        assertTrue(ShopTab.sellSourceSelectorY() >= ShopTab.quantitySelectorBottom(),
            "the toggle must sit below the quantity selector, not overlap it");
        assertTrue(ShopTab.sellSourceSelectorBottom() <= ShopTab.rowStartY(),
            "the toggle must sit above the first listing row");
    }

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
        ShopTab.StackAdjuster adjustStack, Button button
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
     * with the row disabled and the first stack's request not yet sent.
     */
    @Test
    void sellingARowFromInventoryReturnsBeforeTheVaultIsCalled() {
        AtomicInteger hits = acceptAt(SELL_DIRECT_PATH);
        RowSellAdjustments adjusted = new RowSellAdjustments();
        Button button = tradeButton();

        tab.sellRowFromInventory(client, COAL, 1L, List.of(stack(0, COAL_ITEM, 5)), adjusted, button, r -> { });

        assertEquals(0, hits.get(), "the vault must not be called on the render thread");
        assertFalse(button.active, "the row must be disabled for the duration of the request");
        assertEquals("Selling up to 1 Coal from inventory...", tab.statusMessage());
        assertEquals(1, background.pendingCount());
        assertEquals(0, renderThread.pendingCount());
        assertTrue(adjusted.slots.isEmpty(), "nothing may be adjusted before the vault confirms it");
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
        RowSellAdjustments adjusted = new RowSellAdjustments();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 64L, List.of(
            stack(0, COAL_ITEM, 32),
            stack(1, COAL_ITEM, 32)
        ), adjusted, tradeButton());

        assertEquals(64, result.soldQuantity());
        assertTrue(result.reachedTarget());
        assertEquals(null, result.abortReason());
        assertEquals(List.of(0, 1), adjusted.slots, "both stacks must have been adjusted");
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
        RowSellAdjustments adjusted = new RowSellAdjustments();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 64L, List.of(
            stack(0, COAL_ITEM, 32),
            stack(1, COAL_ITEM, 32),
            stack(2, COAL_ITEM, 32)
        ), adjusted, tradeButton());

        assertEquals(64, result.soldQuantity());
        assertTrue(result.reachedTarget());
        assertEquals(List.of(0, 1), adjusted.slots, "the third stack must never be touched once the target is met");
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
        RowSellAdjustments adjusted = new RowSellAdjustments();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(
            COAL, 1L, List.of(stack(0, COAL_ITEM, 9)), adjusted, tradeButton());

        assertEquals(1, result.soldQuantity(), "exactly the selected quantity must be sold, not the whole stack");
        assertTrue(result.reachedTarget());
        assertEquals(List.of(0), adjusted.slots);
        assertEquals(List.of(8L), adjusted.remainingQuantities,
            "8 of the original 9 must remain -- issue #58's reduce-in-place path, not a full clear");
        assertTrue(sellDirectBody.get().contains("\"quantity\":1"),
            "the vault must only be charged for the 1 unit actually needed, not the whole stack: "
                + sellDirectBody.get());
    }

    /**
     * The reported bug's durability/enchantment half: a partial sale must
     * still leave the correct remainder carrying the original stack's own
     * item data, not a freshly reset one -- {@link ShopTab.StackAdjuster}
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
        RowSellAdjustments adjusted = new RowSellAdjustments();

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
        RowSellAdjustments adjusted = new RowSellAdjustments();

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
        RowSellAdjustments adjusted = new RowSellAdjustments();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 8L, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, COAL_ITEM, 9)
        ), adjusted, tradeButton());

        assertEquals(8, result.soldQuantity());
        assertTrue(result.reachedTarget());
        assertEquals(List.of(0, 1), adjusted.slots);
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
        RowSellAdjustments adjusted = new RowSellAdjustments();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 64L,
            List.of(stack(0, COAL_ITEM, 20)), adjusted, tradeButton());

        assertEquals(20, result.soldQuantity());
        assertFalse(result.reachedTarget());
        assertEquals(null, result.abortReason(), "running out of matching stacks is not an abort");
        assertEquals(List.of(0), adjusted.slots);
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
            COAL, 16L, List.of(), new RowSellAdjustments(), button);

        assertEquals(0, hits.get(), "an empty match list must never reach the vault");
        assertEquals(0, result.soldQuantity());
        assertFalse(result.reachedTarget());
        assertTrue(tab.statusIsError());
        assertTrue(tab.statusMessage().contains("don't have any Coal"), tab.statusMessage());
        assertTrue(button.active, "nothing was dispatched, so the button was never disabled to begin with");
    }

    /** Mirrors {@code aRefusedStackIsSkippedRatherThanAbortingTheRun}'s 400-skip rule for the row-scoped loop. */
    @Test
    void aRefusedStackIsSkippedInARowSellRun() {
        sellDirectServerPricingOnly(COAL_ITEM);
        RowSellAdjustments adjusted = new RowSellAdjustments();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 5L, List.of(
            stack(0, SWORD_ITEM, 1),
            stack(1, COAL_ITEM, 5)
        ), adjusted, tradeButton());

        assertEquals(5, result.soldQuantity());
        assertTrue(result.reachedTarget());
        assertEquals(List.of(1), adjusted.slots, "the refused stack must not be adjusted");
    }

    /** Mirrors {@code aServerErrorAbortsTheRestOfTheRun}'s abort rule for the row-scoped loop. */
    @Test
    void aServerErrorAbortsARowSellRunPartway() {
        sellDirectServer(body -> body.contains(SWORD_ITEM) ? 500 : 200);
        RowSellAdjustments adjusted = new RowSellAdjustments();

        ShopTab.RowSellResult result = sellRowFromInventoryToCompletion(COAL, 999L, List.of(
            stack(0, COAL_ITEM, 5),
            stack(1, SWORD_ITEM, 1),
            stack(2, COAL_ITEM, 5)
        ), adjusted, tradeButton());

        assertEquals(5, result.soldQuantity());
        assertFalse(result.reachedTarget());
        assertNotEquals(null, result.abortReason());
        assertEquals(List.of(0), adjusted.slots, "the run must stop at the failure, not carry on to slot 2");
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
            new RowSellAdjustments(), inventoryButton, r -> { });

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
            List.of(stack(0, COAL_ITEM, 5)), new RowSellAdjustments(), tradeButton());

        assertEquals(5, result.soldQuantity());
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
        tab.sellFromInventory(client, manyStacks, new RemovedSlots(), inventorySellButton(), r -> { });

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
            new RemovedSlots(), inventorySellButton(), r -> { });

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
     * {@code Sell} handler (vault/internal/api/shop.go) answers "nothing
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
}
