package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Buys and sells the vault's allowlisted resources.
 *
 * <p>Fixed Buy 1 / Sell 1 buttons rather than a per-row quantity field: a
 * {@code EditBox} per row is real complexity for a Phase 1 criterion that only
 * needs <em>a</em> trade to work, not a flexible one.
 *
 * <p>Unlike {@link CheckoutTab}, nothing here touches game state. Both handlers
 * are pure HTTP calls against the vault — buying mints a {@code Stored} item that
 * comes back into the world later through the normal checkout/claim flow, and
 * selling debits an item that is already vault-side. So none of the
 * client-authority problems that shape {@code CheckoutTab} and
 * {@code InventoryScanner} apply, and there is no command to send.
 *
 * <h2>Why the trades are the one thing on this screen that runs off-thread</h2>
 *
 * <p>{@link WalletTab}, {@link MyVaultTab} and this tab's own listing fetch in
 * {@link #build} all make their vault call synchronously on the render thread —
 * the accepted Phase 1 tradeoff, since they run once when a tab is opened and
 * the vault is a localhost process. The Buy/Sell handlers used to do the same,
 * and that turned out to be a different proposition: a trade the vault
 * legitimately <em>rejects</em> (not enough coin to buy, nothing vault-side to
 * sell) is the common case during play, and blocking the render thread for the
 * round trip means the whole game — not just this screen — stops drawing until
 * it returns. A playtester saw ~10s of that per click and read it, correctly,
 * as the game freezing.
 *
 * <p>So the HTTP call runs on {@link #TRADE_EXECUTOR} and only the resulting
 * state change is marshalled back with {@code Minecraft.getInstance().execute},
 * the same shape {@link dev.nategriff.mmocpg.LinkManager} uses for its poll
 * loop. Nothing else moved: the listing fetch still blocks, because it happens
 * on tab open rather than on a repeatable in-play action, and making it async
 * would mean building the row widgets from a callback.
 *
 * <h2>Threading and the stale-widget problem</h2>
 *
 * <p>{@code TRADE_EXECUTOR} is {@code static}. {@link #build} re-runs on every
 * tab switch and every screen re-layout, so an executor created per build (or a
 * thread spawned per click) would accumulate; {@link VaultTab} has no teardown
 * hook to shut one down from. One process-wide daemon thread costs nothing when
 * idle, never needs shutting down, and — being single-threaded — makes rapid
 * clicks across several rows queue rather than fan out into concurrent requests
 * at the vault. With {@code VaultApiClient}'s 3s connect timeout that queue is
 * bounded, and the render thread is not waiting on it either way.
 *
 * <p>Everything the completion callback touches is per-instance and
 * render-thread-only: {@link #statusMessage}, {@link #inFlight} and
 * {@link #tradeButtons} are read and written from {@link #build}, from a button
 * press, from the callback and from {@link #renderExtra} — all four of which run
 * on the render thread. Hence plain fields and plain collections, for the reason
 * {@link ImportTab} spells out for its own status field: there is no
 * cross-thread read to establish a happens-before edge for. The one hand-off
 * that <em>is</em> cross-thread — the captured locals passed to the executor and
 * back — gets its edge from the executors themselves.
 *
 * <p>That leaves the question of what a callback does when it lands after the
 * thing it was started for is gone. Two cases, and they need different answers:
 *
 * <ul>
 *   <li><b>The screen was closed.</b> Harmless by construction, so there is no
 *       generation counter here of the kind {@code LinkManager} needs.
 *       {@code Minecraft.getInstance()} is a singleton that outlives every
 *       screen, so the marshalling call is always valid. The task it posts only
 *       assigns fields on this {@code ShopTab} and flips a {@code Button}'s
 *       {@code active} flag; it calls nothing on {@code VaultScreen}, touches no
 *       Minecraft global, and adds or removes no widget. A {@code ShopTab} is
 *       created in {@code VaultScreen}'s constructor and never shared between
 *       screens, so once the screen is closed neither it nor its buttons are in
 *       any render or input path — the callback writes to objects that are
 *       reachable only from the callback itself and are collected once it
 *       returns. {@code LinkManager} needs {@code generation} precisely because
 *       its background task writes state that <em>is</em> shared and long-lived
 *       ({@code state}, {@code currentToken}, the token file), where a
 *       superseded flow really can clobber a newer one. Nothing here is shared,
 *       so there is nothing to clobber.</li>
 *   <li><b>The screen is still open but the widgets were rebuilt</b> — a tab
 *       switch away and back, or a window resize. This one is real, because the
 *       {@code ShopTab} instance survives while its {@code Button}s do not, and
 *       it is why the callback re-enables through {@link #tradeButtons} rather
 *       than through the button reference it was handed. Re-enabling the
 *       captured button would leave the row's <em>visible</em> button stuck
 *       disabled forever. It is also why {@link #inFlight} deliberately survives
 *       {@code build()}: a rebuild would otherwise hand back a fresh, enabled
 *       button for a row whose request is still running, re-arming exactly the
 *       double-click the disable exists to prevent. Both orderings are safe
 *       because {@code build()} and the callback both run on the render thread
 *       and so cannot interleave — either the rebuild sees the key still in
 *       {@code inFlight} and builds a disabled button that the pending callback
 *       later re-enables through the refreshed map, or the callback already ran
 *       and the rebuild sees a clean set.</li>
 * </ul>
 *
 * <p>There is a third case the original version of this fix missed: the
 * {@code ShopTab} instance itself does not survive a screen close and
 * reopen. {@code VaultScreen}'s constructor builds a fresh tab list every
 * time the vault screen opens (keybind or {@code /vault}), so pressing
 * Escape mid-trade and reopening hands the player a brand-new
 * {@code ShopTab} whose row for that key would otherwise be freshly built
 * and enabled — a click there would dispatch a second, fully independent
 * request for a trade the vault has no idempotency key to deduplicate, i.e.
 * a real double-buy or double-sell. An instance field cannot prevent this,
 * because the request that is still running belongs to an instance that no
 * longer exists as far as the new screen is concerned. {@link #inFlight},
 * {@link #tradeButtons}, {@link #statusMessage} and {@link #statusIsError}
 * are therefore all {@code static} rather than per-instance: since only one
 * {@code VaultScreen} is ever open at a time, "the current row state for
 * this trade key" and "the current status line" are process-wide concepts,
 * not per-{@code ShopTab} ones, and staying static is what lets a request
 * dispatched by one instance still be found and reconciled by whichever
 * instance is live when it completes. This does not change which thread
 * touches them — every read and write is still render-thread-only, exactly
 * as before; only the object that owns the fields changed, not the
 * threading discipline around them.
 */
public class ShopTab implements VaultTab {
    private static final int ROW_START_Y = 50;
    private static final int ROW_HEIGHT = 22;
    private static final int SELL_BUTTON_X = 20;
    private static final int BUY_BUTTON_X = 90;
    private static final int TRADE_BUTTON_WIDTH = 60;
    private static final int TRADE_BUTTON_HEIGHT = 18;
    private static final int LABEL_X = 160;
    /** Nudges the row label down to sit on the buttons' vertical centre. */
    private static final int LABEL_Y_OFFSET = 5;
    /**
     * Vertical space kept clear at the bottom for {@code VaultScreen}'s "Back to
     * Game" button, whose top edge sits at {@code height - 26}. Same budget
     * {@link MyVaultTab} uses, and it matters more here than there: these rows are
     * clickable widgets, so a row drawn past the bottom would not merely look
     * wrong, it would sit on top of the close button and steal its clicks.
     */
    private static final int BOTTOM_RESERVED = 34;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_MUTED = 0xFFAAAAAA;
    private static final int COLOR_SUCCESS = 0xFFAAFFAA;
    private static final int COLOR_ERROR = 0xFFFF5555;

    private static final String GAME_ID = "minecraft";
    /** Phase 1 trades one unit per click; see the class javadoc on why there is no quantity field. */
    private static final long TRADE_QUANTITY = 1;

    private static final String SELL_KEY_PREFIX = "sell:";
    private static final String BUY_KEY_PREFIX = "buy:";

    /**
     * Shared by every {@code ShopTab} for the life of the process — see the class
     * javadoc for why this is static rather than per-instance or per-build. Its
     * single thread is created lazily on the first submitted trade (so opening
     * the screen and never trading costs nothing) and is a daemon, so it cannot
     * hold the JVM open when the player quits.
     */
    private static final Executor TRADE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mmocpg-shop-trade");
        t.setDaemon(true);
        return t;
    });

    /**
     * Marshals a finished trade back onto the render thread.
     * {@code Minecraft.getInstance()} is resolved when the task is submitted
     * rather than when this field is initialised, so referencing it here does not
     * assume a running game at class-load time.
     */
    private static final Executor RENDER_THREAD = task -> Minecraft.getInstance().execute(task);

    /** Runs one vault trade; separate from {@link Runnable} only so it can throw. */
    @FunctionalInterface
    interface TradeCall {
        void run(VaultApiClient client) throws Exception;
    }

    private List<VaultApiClient.ShopListing> listings = List.of();

    /**
     * Shared process-wide, not per-instance — see the class javadoc's third
     * stale-widget case (screen close + reopen) for why. Both fields are
     * touched only from the render thread, same as every other field this
     * class exposes, so staticness does not introduce a cross-thread
     * concern; it only changes which object owns them.
     */
    private static String statusMessage = "";
    private static boolean statusIsError;

    /**
     * Keys ({@code sell:<subcategory>} / {@code buy:<subcategory>}) whose vault
     * call has been dispatched and not yet come back. Survives {@link #build}
     * <em>and</em> a screen close/reopen on purpose — see the class javadoc's
     * stale-widget cases, in particular the third one.
     */
    private static final Set<String> inFlight = new HashSet<>();

    /**
     * The <em>current</em> button for each key, replaced wholesale by every
     * {@link #build} — including a fresh {@code ShopTab}'s first {@code build()}
     * after a screen reopen. A completion callback re-enables through this
     * rather than through the button it captured, so that a rebuild (or a
     * reopen) mid-flight does not leave a row's visible button disabled
     * forever.
     */
    private static final Map<String, Button> tradeButtons = new HashMap<>();

    private final Executor tradeExecutor;
    private final Executor renderThreadExecutor;

    /**
     * How many listings {@link #build} actually created buttons for. Stored rather
     * than recomputed in {@link #renderExtra} so the labels can never drift out of
     * step with the buttons they annotate.
     */
    private int visibleCount;

    /** Stashed in {@link #build} because {@link #renderExtra} needs the font and dimensions. */
    private VaultScreen screen;

    public ShopTab() {
        this(TRADE_EXECUTOR, RENDER_THREAD);
    }

    /**
     * Package-private seam for {@code ShopTabTest}: the real render-thread
     * executor needs a running game, and the real trade executor completes on its
     * own schedule, neither of which a unit test can drive. Same testability
     * concession {@link CheckoutTab#buildGiveCommand} takes, and for the same
     * reason — this is logic whose correctness is otherwise only observable by
     * playing the game.
     */
    ShopTab(Executor tradeExecutor, Executor renderThreadExecutor) {
        this.tradeExecutor = tradeExecutor;
        this.renderThreadExecutor = renderThreadExecutor;
    }

    @Override
    public String label() {
        return "Shop";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        try {
            listings = screen.client().getShopListing(GAME_ID);
            // Cleared on every success: build() re-runs on each tab switch and
            // screen re-layout, so a stale failure would otherwise outlive it.
            statusMessage = "";
            statusIsError = false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            listings = List.of();
            setStatus("Failed to load shop (interrupted).", true);
        } catch (Exception e) {
            listings = List.of();
            setStatus("Failed to load shop: " + e.getMessage(), true);
        }

        // The buttons this map pointed at belong to the widget set the screen
        // just cleared; only inFlight carries over.
        tradeButtons.clear();

        visibleCount = Math.min(listings.size(), rowCapacity(screen));
        int y = ROW_START_Y;
        for (int i = 0; i < visibleCount; i++) {
            String subcategory = listings.get(i).subcategory();
            addTradeButton(screen, SELL_KEY_PREFIX + subcategory, "Sell 1", SELL_BUTTON_X, y,
                b -> onSellPressed(subcategory, b));
            addTradeButton(screen, BUY_KEY_PREFIX + subcategory, "Buy 1", BUY_BUTTON_X, y,
                b -> onBuyPressed(subcategory, b));
            y += ROW_HEIGHT;
        }
    }

    private void addTradeButton(VaultScreen screen, String key, String label, int x, int y, Button.OnPress onPress) {
        Button button = Button.builder(Component.literal(label), onPress)
            .bounds(x, y, TRADE_BUTTON_WIDTH, TRADE_BUTTON_HEIGHT)
            .build();
        // A request dispatched before this rebuild is still running, so this row
        // must come back disabled rather than clickable again.
        button.active = !inFlight.contains(key);
        tradeButtons.put(key, button);
        screen.addRenderableWidget(button);
    }

    /**
     * Rows that fit above the close button, less one kept back for the status /
     * "and N more" line so a full listing cannot push that text into the reserved
     * strip.
     */
    private static int rowCapacity(VaultScreen screen) {
        int fits = (screen.height - ROW_START_Y - BOTTOM_RESERVED) / ROW_HEIGHT;
        return Math.max(0, fits - 1);
    }

    private void onSellPressed(String subcategory, Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        sell(currentScreen.client(), subcategory, button);
    }

    private void onBuyPressed(String subcategory, Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        buy(currentScreen.client(), subcategory, button);
    }

    /** Package-private so {@code ShopTabTest} can drive a trade without a live screen. */
    void sell(VaultApiClient client, String subcategory, Button button) {
        dispatchTrade(client, SELL_KEY_PREFIX + subcategory, button,
            "Selling 1 " + subcategory + "...",
            "Sold 1 " + subcategory + ".",
            "Sell failed",
            c -> c.sellShopItem(GAME_ID, subcategory, TRADE_QUANTITY));
    }

    /** Package-private so {@code ShopTabTest} can drive a trade without a live screen. */
    void buy(VaultApiClient client, String subcategory, Button button) {
        dispatchTrade(client, BUY_KEY_PREFIX + subcategory, button,
            "Buying 1 " + subcategory + "...",
            "Bought 1 " + subcategory + ". Claim it from the Checkout tab.",
            "Buy failed",
            c -> c.buyShopItem(GAME_ID, subcategory, TRADE_QUANTITY));
    }

    /**
     * Disables the row now, runs the vault call on {@link #tradeExecutor}, and
     * re-enables it from the render thread once the answer is in — whether that
     * answer is a success, a rejection or a transport failure. The button always
     * ends up back in a clickable state, because unlike {@link ImportTab} and
     * {@link CheckoutTab} a trade has no side effect that a retry could duplicate:
     * nothing is given to or taken from the player's inventory, and a rejected
     * trade changed nothing vault-side either.
     *
     * <p>The client is resolved by the caller, on the render thread, rather than
     * inside the background task — {@code VaultScreen.client()} lazily builds and
     * caches, and doing that from two threads would be a data race.
     *
     * <p>The pending status line is a single shared line, so trading two rows in
     * quick succession shows only the later one. The per-row disable is what
     * actually communicates which requests are outstanding; the status line is
     * for the result.
     */
    private void dispatchTrade(
        VaultApiClient client,
        String key,
        Button button,
        String pendingStatus,
        String successStatus,
        String failurePrefix,
        TradeCall call
    ) {
        if (!inFlight.add(key)) {
            // Already running for this row and direction. Not reachable by
            // clicking: the disable below plus build()'s inFlight check mean no
            // enabled button ever maps to a key that is in flight. It is here as
            // the enforcement of that invariant rather than as a hope about it —
            // one set lookup to guarantee at most one outstanding request per
            // key, which is what makes the single re-enable in finishTrade
            // correct.
            return;
        }
        button.active = false;
        setStatus(pendingStatus, false);

        tradeExecutor.execute(() -> {
            String message;
            boolean isError;
            try {
                call.run(client);
                message = successStatus;
                isError = false;
            } catch (InterruptedException e) {
                // Re-assert rather than swallow, matching the rest of this
                // package — whatever owns this thread's interruption policy
                // still needs it. This thread is the shared trade executor's,
                // so leaving the flag set is what lets it wind down properly.
                Thread.currentThread().interrupt();
                message = failurePrefix + " (interrupted).";
                isError = true;
            } catch (Exception e) {
                message = failurePrefix + ": " + e.getMessage();
                isError = true;
            }
            String finalMessage = message;
            boolean finalIsError = isError;
            renderThreadExecutor.execute(() -> finishTrade(key, button, finalMessage, finalIsError));
        });
    }

    /**
     * Runs on the render thread. See the class javadoc for why a stale instance is
     * safe here.
     *
     * <p>{@link #tradeButtons} wins over {@code pressed} because a rebuild since
     * the click will have replaced the row's button, and re-enabling the replaced
     * one would leave the visible one disabled forever. The fallback covers the
     * row no longer having a button at all — a resize that shrank
     * {@link #visibleCount} past this row drops it from the map — where enabling
     * the button that was clicked is both the best available answer and a no-op,
     * since that widget is no longer in the screen's renderables.
     */
    private void finishTrade(String key, Button pressed, String message, boolean isError) {
        inFlight.remove(key);
        tradeButtons.getOrDefault(key, pressed).active = true;
        setStatus(message, isError);
    }

    private static void setStatus(String message, boolean isError) {
        statusMessage = message;
        statusIsError = isError;
    }

    /**
     * Test-only reset of the shared static state described in the class
     * javadoc's third stale-widget case. Production code never needs this —
     * the process only ever runs one {@code ShopTab} lineage — but a test
     * suite that constructs a fresh {@code ShopTab} per method would otherwise
     * see state leak across tests, since the fields it would naturally expect
     * to be reinitialised now belong to the class, not the instance.
     */
    static void resetSharedStateForTests() {
        inFlight.clear();
        tradeButtons.clear();
        statusMessage = "";
        statusIsError = false;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    String statusMessage() {
        return statusMessage;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    boolean statusIsError() {
        return statusIsError;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }

        int y = ROW_START_Y;
        for (int i = 0; i < visibleCount; i++) {
            VaultApiClient.ShopListing listing = listings.get(i);
            String row = listing.subcategory()
                + " — sell " + listing.sellPrice()
                + " / buy " + listing.buyPrice();
            graphics.text(currentScreen.font(), Component.literal(row), LABEL_X, y + LABEL_Y_OFFSET, COLOR_TEXT);
            y += ROW_HEIGHT;
        }

        if (!statusMessage.isEmpty()) {
            graphics.text(currentScreen.font(), Component.literal(statusMessage),
                SELL_BUTTON_X, y + LABEL_Y_OFFSET, statusIsError ? COLOR_ERROR : COLOR_SUCCESS);
        } else if (listings.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            graphics.text(currentScreen.font(), Component.literal("The shop has no listings."),
                SELL_BUTTON_X, y + LABEL_Y_OFFSET, COLOR_MUTED);
        } else if (visibleCount < listings.size()) {
            graphics.text(currentScreen.font(),
                Component.literal("...and " + (listings.size() - visibleCount) + " more (resize to see them)"),
                SELL_BUTTON_X, y + LABEL_Y_OFFSET, COLOR_MUTED);
        }
    }
}
