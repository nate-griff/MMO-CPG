package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;

/**
 * Buys and sells the vault's allowlisted resources.
 *
 * <p>Every row's Sell/Buy buttons trade at a quantity chosen once for the
 * whole tab, via the small selector above the rows, rather than a per-row
 * quantity field: a {@code EditBox} per row remains more complexity than
 * issue #28 actually asked for — "increments of 16 and 64" reads as a
 * handful of preset quantities, not a free-form amount per listing — and a
 * single shared choice keeps every row's label an honest description of what
 * a click on it does. See the Quantity selector section below for where the
 * field that holds this choice lives and why.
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
 *
 * <h2>Scrolling</h2>
 *
 * <p>Only {@link #rowCapacity} rows fit above the close button, and a shop with
 * more listings than that used to end in "...and N more (resize to see them)" —
 * useless advice in a fullscreen game. {@link #scrollOffset} is the index of the
 * listing drawn on the first row, so the rows are a moving window
 * ({@link #visibleListings}) over the listing set rather than its head, and the
 * wheel moves it via {@link #mouseScrolled}.
 *
 * <p>Unlike everything above, {@code scrollOffset} is a plain instance field.
 * The static fields are static because a trade dispatched by one {@code ShopTab}
 * must still be reconciled by whichever instance is live when it lands; a scroll
 * position has no such obligation, and starting back at the top of the shop
 * after closing and reopening the screen is ordinary GUI behaviour rather than a
 * bug. It does survive {@link #build}, so a tab switch or a window resize keeps
 * the player's place — {@code build} re-clamps it, which is what stops a resize
 * that shrinks the window from leaving the view scrolled past the end.
 *
 * <p>Moving the window rebuilds the row buttons rather than relabelling them,
 * because a button <em>is</em> its listing here: the subcategory is baked into
 * its press handler and into the {@link #inFlight} / {@link #tradeButtons} key
 * it was registered under. Reusing a button for a different row would silently
 * re-point both. {@link #buildRows} is therefore the single place rows are
 * created, called from {@code build} and again from every scroll that changes
 * the offset, and it re-establishes exactly the invariant {@code build} always
 * did: {@code tradeButtons} maps each visible key to the button now showing it,
 * and a row whose request is still outstanding comes back disabled. A row that
 * scrolls out of view has its button removed from the screen, which is the case
 * {@link #finishTrade}'s fallback already covers — the widget it re-enables is
 * no longer in any render or input path.
 *
 * <h2>Quantity selector</h2>
 *
 * <p>{@link #selectedQuantity} is a plain instance field, for the same reason
 * {@link #scrollOffset} is: it is "the current state of this player's shop
 * screen", not "the current state of an outstanding request", so nothing
 * about it needs to survive a screen close and reopen the way {@link
 * #inFlight} and {@link #tradeButtons} do. A fresh {@code ShopTab} — and
 * therefore a fresh {@link #build} — starts back at the default quantity,
 * which is ordinary GUI behaviour here: there is no in-flight trade whose key
 * a reset could orphan, because the quantity is read once, at the moment
 * {@link #sell} or {@link #buy} dispatches, and never consulted again while
 * that trade is outstanding.
 *
 * <p>{@link #selectQuantity} is the single place the choice changes, and like
 * a scroll it never touches the vault: it only updates the field and rebuilds
 * the quantity buttons (for the new selection state) and the row buttons (for
 * their now-stale "Sell 1"/"Buy 1" labels), reusing {@link #buildRows} exactly
 * as {@link #mouseScrolled} does rather than re-fetching {@link #listings}.
 * The active quantity's button is disabled rather than relabelled — the same
 * "not a click that does anything right now" language the row buttons already
 * use for an in-flight trade — so the other two stay the only ones a player
 * can press.
 *
 * <h2>Selling from inventory</h2>
 *
 * <p>Everything above trades vault contents. The "Sell inventory" button next
 * to the quantity toggles does not: it walks the player's actual inventory and
 * sells each stack outright, which is what issue #28 asked for — before it,
 * selling something you were carrying meant importing it first and then
 * selling the vault row it became. {@link #sellFromInventory} carries the
 * reasoning for the loop itself (one request per stack, remove only what the
 * vault confirmed, 400 means skip and anything else means stop). Three things
 * about it belong here, because they are about this class rather than that
 * method:
 *
 * <ul>
 *   <li><b>It is one button, not a per-row control.</b> The rows are shop
 *       listings; what the player is carrying is not a listing, and a "sell
 *       mine too" button on the Coal row would still only cover the one
 *       subcategory that row names. A single action that offers the whole
 *       inventory to the vault and lets the vault price what it recognises is
 *       both less UI and a better match for what the vault can actually
 *       answer.</li>
 *   <li><b>It ignores {@link #selectedQuantity}.</b> That field is the row
 *       buttons' trade size. The inventory run always sells a full stack, the
 *       same all-or-nothing-per-stack shape {@link ImportTab} uses, because
 *       the removal it triggers empties a slot rather than decrementing it —
 *       a partial sale would hand the vault 16 of a 64 stack and then destroy
 *       the other 48.</li>
 *   <li><b>Its status line and its button state are per-instance</b>, unlike
 *       {@link #statusMessage}, {@link #inFlight} and {@link #tradeButtons}.
 *       Those are static because a row trade is dispatched to a background
 *       thread and its callback can land after the {@code ShopTab} that
 *       started it is gone, so the state it reconciles has to outlive the
 *       instance. This run has no such window: it is synchronous, so it is
 *       over before the click handler returns and there is nothing outstanding
 *       for a later instance to find. What it leaves behind — a disabled
 *       button — is deliberately scoped to the current layout, since a
 *       {@code build()} is exactly the "you have had time to notice the result"
 *       signal that makes another run safe, and a static flag would have no
 *       event to clear it on.</li>
 * </ul>
 *
 * <p>The button shares the quantity selector's line rather than taking one of
 * its own, so nothing below it had to move: {@link #ROW_START_Y} and
 * {@link #rowCapacity} are untouched by this change. The placement clears the
 * tab bar above it (bottom edge y=40, versus this line's y=42), the first
 * listing row below it ({@link #quantitySelectorBottom} at 58, versus
 * {@link #ROW_START_Y} at 64) and — the one that is not obvious by eye — the
 * scrollbar gutter to its right, with 14px to spare at the 320px minimum
 * width Minecraft's GUI scaling produces. {@code ShopTabTest} pins all three,
 * since a collision there is only visible while playing.
 */
public class ShopTab implements VaultTab {
    /**
     * Rows start below the quantity selector rather than right under the tab
     * bar (whose buttons occupy y=20..40 in {@link VaultScreen}) now that the
     * selector sits between the two — see {@link #QUANTITY_SELECTOR_Y}.
     */
    private static final int ROW_START_Y = 64;
    private static final int ROW_HEIGHT = 22;
    private static final int SELL_BUTTON_X = 20;
    private static final int BUY_BUTTON_X = 90;
    private static final int TRADE_BUTTON_WIDTH = 60;
    private static final int TRADE_BUTTON_HEIGHT = 18;
    private static final int LABEL_X = 160;

    /**
     * Quantities offered by the toggle row; order fixes the buttons' left-to-
     * right layout. {@code long} to match {@link VaultApiClient#sellShopItem}
     * and {@link VaultApiClient#buyShopItem}'s {@code quantity} parameter, so
     * {@link #selectedQuantity} never needs a narrowing or widening
     * conversion on its way into a trade call.
     */
    private static final long[] QUANTITY_OPTIONS = {1L, 16L, 64L};
    /** Sits in the gap between the tab bar (bottom edge y=40) and {@link #ROW_START_Y}. */
    private static final int QUANTITY_SELECTOR_Y = 42;
    private static final int QUANTITY_BUTTON_WIDTH = 40;
    private static final int QUANTITY_BUTTON_HEIGHT = 16;
    private static final int QUANTITY_BUTTON_GAP = 4;

    /**
     * Gap between the last quantity toggle and the sell-from-inventory button,
     * which shares that line rather than claiming one of its own — see the
     * class javadoc's Selling from inventory section for the pixel budget this
     * placement is checked against.
     */
    private static final int INVENTORY_SELL_BUTTON_GAP = 8;
    private static final int INVENTORY_SELL_BUTTON_WIDTH = 140;
    /** Nudges the row label down to sit on the buttons' vertical centre. */
    private static final int LABEL_Y_OFFSET = 5;
    /**
     * Baseline-to-baseline spacing for the stacked status lines under the rows.
     * Minecraft's font is 9px tall, so this is that plus a pixel of leading.
     */
    private static final int STATUS_LINE_HEIGHT = 10;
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

    /**
     * Rows the window moves per wheel notch. One, because a row here is two
     * clickable buttons rather than a line of text: overshooting the row you
     * were aiming at costs a click to correct, and the lists this screen shows
     * are tens of entries, not thousands.
     */
    private static final int SCROLL_ROWS_PER_NOTCH = 1;
    private static final int SCROLLBAR_WIDTH = 4;
    /** Gap between the scrollbar and the right edge of the screen. */
    private static final int SCROLLBAR_RIGHT_MARGIN = 6;
    /** Floor on the thumb so a long shop still leaves something visible to read. */
    private static final int SCROLLBAR_MIN_THUMB = 8;
    private static final int COLOR_SCROLL_TRACK = 0xFF202020;
    private static final int COLOR_SCROLL_THUMB = 0xFFC6C6C6;

    private static final String GAME_ID = "minecraft";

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

    /**
     * Index into {@link #listings} of the row drawn first. Per-instance on
     * purpose — see the class javadoc's scrolling section for why this one does
     * not join the static fields above.
     */
    private int scrollOffset;

    /**
     * The quantity {@link #sell} and {@link #buy} trade at, read fresh each time
     * either dispatches. Per-instance and reset to {@code QUANTITY_OPTIONS[0]} by
     * {@link #build} — see the class javadoc's Quantity selector section for why
     * this does not join the static fields above.
     */
    private long selectedQuantity = QUANTITY_OPTIONS[0];

    /**
     * The trade buttons currently on the screen, in row order, so a scroll can
     * take them off it again. {@link #tradeButtons} cannot serve here: it is
     * keyed by trade key, and a row that scrolls out of view has to be removed
     * whether or not something later re-registers its key.
     */
    private final List<Button> rowButtons = new ArrayList<>();

    /** The quantity toggle buttons currently on screen, so {@link #selectQuantity} can rebuild them. */
    private final List<Button> quantityButtons = new ArrayList<>();

    /**
     * Result of the last sell-from-inventory run, reported on its own line
     * under the rows. Plain instance fields, unlike the static
     * {@link #statusMessage} beside them — see the class javadoc's Selling from
     * inventory section for why this one has nothing to survive.
     */
    private String inventorySellStatus = "";
    private boolean inventorySellIsError;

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
        // A fresh build (tab switch, screen reopen) starts back at the default
        // quantity — see the class javadoc's Quantity selector section for why
        // this is safe to reset, unlike inFlight/tradeButtons.
        selectedQuantity = QUANTITY_OPTIONS[0];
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

        visibleCount = Math.min(listings.size(), rowCapacity(screen.height));
        // A re-layout that shrank the window (or a shop that came back shorter)
        // must not leave the view parked past the end of the list.
        scrollOffset = clampScroll(scrollOffset, listings.size(), visibleCount);
        buildQuantitySelector(screen);
        buildInventorySellButton(screen);
        buildRows(screen);
    }

    /**
     * The one control that trades physical inventory rather than vault
     * contents. Added straight from {@link #build} and never rebuilt: unlike
     * the quantity toggles and the rows, nothing about its label or bounds
     * depends on state a scroll or a quantity change can move, and the one
     * thing that <em>does</em> change it — being disabled after a run that
     * removed stacks — is meant to last until the next {@code build()}.
     */
    private void buildInventorySellButton(VaultScreen screen) {
        screen.addRenderableWidget(Button.builder(
            Component.literal("Sell inventory"),
            // Button.OnPress hands back the button that was pressed, which is
            // how runInventorySell disables it after a run that sold something,
            // the same way ImportTab's does.
            this::runInventorySell
        ).bounds(
            inventorySellButtonLeft(),
            QUANTITY_SELECTOR_Y,
            INVENTORY_SELL_BUTTON_WIDTH,
            QUANTITY_BUTTON_HEIGHT
        ).build());
    }

    /**
     * Left edge of the sell-from-inventory button: clear of the quantity
     * toggles it shares a line with.
     *
     * <p>This and the four helpers below exist so {@code ShopTabTest} can check
     * the placement arithmetic without a live screen — the collisions that
     * matter here (the scrollbar gutter on the narrowest window, the first
     * listing row) are the kind that only show up when someone is actually
     * playing, which is exactly the kind of thing worth pinning in a test.
     */
    static int inventorySellButtonLeft() {
        return quantitySelectorRight() + INVENTORY_SELL_BUTTON_GAP;
    }

    static int inventorySellButtonRight() {
        return inventorySellButtonLeft() + INVENTORY_SELL_BUTTON_WIDTH;
    }

    /** Right edge of the last quantity toggle. */
    static int quantitySelectorRight() {
        return SELL_BUTTON_X
            + QUANTITY_OPTIONS.length * (QUANTITY_BUTTON_WIDTH + QUANTITY_BUTTON_GAP)
            - QUANTITY_BUTTON_GAP;
    }

    /** Bottom edge of the selector line, which the inventory button shares. */
    static int quantitySelectorBottom() {
        return QUANTITY_SELECTOR_Y + QUANTITY_BUTTON_HEIGHT;
    }

    static int rowStartY() {
        return ROW_START_Y;
    }

    /** Left edge of the scrollbar gutter for a given screen width. */
    static int scrollbarLeft(int screenWidth) {
        return screenWidth - SCROLLBAR_RIGHT_MARGIN - SCROLLBAR_WIDTH;
    }

    /**
     * Replaces the quantity toggle buttons with ones reflecting
     * {@link #selectedQuantity}. Called from {@link #build} and again from
     * {@link #selectQuantity} — the latter is what makes choosing x16 or x64
     * show up on the buttons immediately without a vault round-trip.
     */
    private void buildQuantitySelector(VaultScreen screen) {
        for (Button stale : quantityButtons) {
            screen.removeWidget(stale);
        }
        quantityButtons.clear();

        int x = SELL_BUTTON_X;
        for (long quantity : QUANTITY_OPTIONS) {
            Button button = Button.builder(Component.literal("x" + quantity), b -> selectQuantity(quantity))
                .bounds(x, QUANTITY_SELECTOR_Y, QUANTITY_BUTTON_WIDTH, QUANTITY_BUTTON_HEIGHT)
                .build();
            // The active quantity's button is disabled rather than relabelled —
            // the same "not a click that does anything right now" language the
            // row buttons use for an in-flight trade — so only the other two
            // remain pressable.
            button.active = quantity != selectedQuantity;
            quantityButtons.add(button);
            screen.addRenderableWidget(button);
            x += QUANTITY_BUTTON_WIDTH + QUANTITY_BUTTON_GAP;
        }
    }

    /**
     * Changes {@link #selectedQuantity} and redraws — the quantity selector for
     * its own new selection state, and the rows for their now-stale "Sell
     * 1"/"Buy 1" labels — without calling the vault. Package-private so
     * {@code ShopTabTest} can drive it without a live screen: when
     * {@link #screen} is {@code null} (a test that never called {@link #build})
     * this only updates the field, which is all {@link #sell} and {@link #buy}
     * read anyway.
     */
    void selectQuantity(long quantity) {
        if (quantity == selectedQuantity) {
            return;
        }
        selectedQuantity = quantity;
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            buildQuantitySelector(currentScreen);
            buildRows(currentScreen);
        }
    }

    /**
     * Replaces the row buttons with the ones the current {@link #scrollOffset}
     * calls for. Called from {@link #build} — where the removals are no-ops,
     * since the screen cleared its widget set before calling it — and from every
     * scroll that moves the window, where they are not.
     */
    private void buildRows(VaultScreen screen) {
        for (Button stale : rowButtons) {
            screen.removeWidget(stale);
        }
        rowButtons.clear();
        // The buttons this map pointed at are no longer on the screen; only
        // inFlight carries over.
        tradeButtons.clear();

        int y = ROW_START_Y;
        for (VaultApiClient.ShopListing listing : visibleListings()) {
            String subcategory = listing.subcategory();
            addTradeButton(screen, SELL_KEY_PREFIX + subcategory, "Sell " + selectedQuantity, SELL_BUTTON_X, y,
                b -> onSellPressed(subcategory, b));
            addTradeButton(screen, BUY_KEY_PREFIX + subcategory, "Buy " + selectedQuantity, BUY_BUTTON_X, y,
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
        rowButtons.add(button);
        screen.addRenderableWidget(button);
    }

    /**
     * The listings the current scroll position puts on screen. The one place
     * {@link #buildRows} and {@link #renderExtra} agree on which rows those are,
     * so a button and the label beside it can never describe different listings.
     *
     * <p>Package-private for {@code ShopTabTest}.
     */
    List<VaultApiClient.ShopListing> visibleListings() {
        return listings.subList(scrollOffset, scrollOffset + visibleCount);
    }

    /**
     * Rows that fit above the close button, less one kept back for the status
     * line so a full listing cannot push that text into the reserved strip.
     *
     * <p>Takes the height rather than the screen so {@code ShopTabTest} can check
     * the budget without a live game.
     */
    static int rowCapacity(int screenHeight) {
        int fits = (screenHeight - ROW_START_Y - BOTTOM_RESERVED) / ROW_HEIGHT;
        return Math.max(0, fits - 1);
    }

    /** Keeps the window inside the list: never negative, never past the last full page. */
    private static int clampScroll(int offset, int listingCount, int visibleCount) {
        return Math.max(0, Math.min(offset, listingCount - visibleCount));
    }

    /**
     * Moves the window by whole rows on a wheel turn. Returns whether the event
     * was consumed, so a shop that fits on screen leaves the wheel to whatever
     * else might want it.
     *
     * <p>Only the sign of {@code scrollY} is used: a mouse reports ±1 per notch
     * but a trackpad reports arbitrary fractions, and a fractional row has no
     * meaning when a row is a pair of buttons.
     */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY == 0) {
            return false;
        }
        int rows = scrollY > 0 ? -SCROLL_ROWS_PER_NOTCH : SCROLL_ROWS_PER_NOTCH;
        int target = clampScroll(scrollOffset + rows, listings.size(), visibleCount);
        if (target == scrollOffset) {
            return false;
        }
        scrollOffset = target;
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            buildRows(currentScreen);
        }
        return true;
    }

    /**
     * Height of the scrollbar thumb: the visible fraction of the list, floored so
     * a very long shop still draws something, and capped at the track so the
     * floor cannot push it past the end.
     */
    static int scrollThumbHeight(int trackHeight, int visibleCount, int listingCount) {
        int proportional = trackHeight * visibleCount / Math.max(1, listingCount);
        return Math.min(trackHeight, Math.max(SCROLLBAR_MIN_THUMB, proportional));
    }

    /**
     * How far below the top of the track the thumb sits: the scroll position as a
     * fraction of the reachable offsets, over the travel the thumb leaves free.
     */
    static int scrollThumbOffset(int trackHeight, int thumbHeight, int scrollOffset, int visibleCount, int listingCount) {
        int reachable = listingCount - visibleCount;
        if (reachable <= 0) {
            return 0;
        }
        return Math.max(0, trackHeight - thumbHeight) * scrollOffset / reachable;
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

    /**
     * Package-private so {@code ShopTabTest} can drive a trade without a live
     * screen. Reads {@link #selectedQuantity} once, into a local, so the status
     * strings and the trade call agree even though the field could in
     * principle change before the request completes — a rebuild moves the
     * <em>next</em> click's quantity, never a request already dispatched.
     */
    void sell(VaultApiClient client, String subcategory, Button button) {
        long quantity = selectedQuantity;
        dispatchTrade(client, SELL_KEY_PREFIX + subcategory, button,
            "Selling " + quantity + " " + subcategory + "...",
            "Sold " + quantity + " " + subcategory + ".",
            "Sell failed",
            c -> c.sellShopItem(GAME_ID, subcategory, quantity));
    }

    /** Package-private so {@code ShopTabTest} can drive a trade without a live screen. */
    void buy(VaultApiClient client, String subcategory, Button button) {
        long quantity = selectedQuantity;
        dispatchTrade(client, BUY_KEY_PREFIX + subcategory, button,
            "Buying " + quantity + " " + subcategory + "...",
            "Bought " + quantity + " " + subcategory + ". Claim it from the Checkout tab.",
            "Buy failed",
            c -> c.buyShopItem(GAME_ID, subcategory, quantity));
    }

    /**
     * What one sell-from-inventory run did. {@code abortReason} is null when
     * the run reached the end of the inventory, which is the only case where
     * {@code skippedCount} can be read as "and that was everything else".
     */
    record InventorySellResult(int soldCount, int skippedCount, String abortReason) {}

    /**
     * Scans the player's inventory and hands the whole thing to
     * {@link #sellFromInventory}. The production half of the pair: everything
     * that needs a live game — the player, the scan, the removal command —
     * lives here, so the loop itself stays drivable from a unit test.
     *
     * <p>Re-scans rather than reusing anything from {@link #build}, for the
     * reason {@link ImportTab#runImport} spells out: a snapshot taken when the
     * tab was opened may already be stale by the time the player clicks.
     */
    private void runInventorySell(Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            // Not reachable through the in-game keybind, but VaultScreen makes
            // no hard guarantee it was opened from a world.
            setInventorySellStatus("No player in world — nothing to sell.", true);
            return;
        }
        sellFromInventory(
            currentScreen.client(),
            InventoryScanner.scanForImport(player),
            slot -> InventoryScanner.removeImportedStack(player, slot),
            button
        );
    }

    /**
     * Sells each scanned stack outright, removing only the ones the vault
     * confirms it bought.
     *
     * <h2>Why one request per stack</h2>
     *
     * <p>The same reason {@link ImportTab} sends one item at a time, in its
     * sharper form: the answer to "did this stack sell?" decides whether to
     * destroy a real item the player owns. A batched call would come back
     * saying how many stacks sold without saying <em>which</em> — and an
     * inventory routinely holds several stacks of the same item, so there
     * would be nothing to match a refusal back to a slot. One request per
     * stack makes the answer unambiguous by construction: a 200 refers to the
     * one stack that was sent, and nothing else is ever removed.
     *
     * <p>A 400 is the vault saying this particular item is not sellable (no
     * catalog mapping, or a subcategory the shop does not price) — an ordinary
     * outcome for a player carrying a pickaxe, so the stack is left alone and
     * the run moves on. Anything else means the vault itself is unhappy, and
     * the run stops there rather than repeating the failure once per occupied
     * inventory slot — {@code VaultApiClient}'s 3s connect timeout would
     * otherwise be paid once per stack for a single unreachable vault, which
     * is the freeze this whole tab was rewritten to avoid.
     *
     * <p>The whole stack always sells. {@link #selectedQuantity} is
     * deliberately not consulted: it describes a vault-stored trade, and a
     * partial sale here would leave a remainder that
     * {@code removeImportedStack} — which empties a slot, not a count — would
     * then destroy for free.
     *
     * <p>Package-private, taking already-scanned stacks and a slot remover
     * rather than a {@code LocalPlayer}, so {@code ShopTabTest} can drive it:
     * a {@code ScannedStack} is a record over an int and a DTO, but a player
     * needs a running game. Same testability seam as the two-executor
     * constructor and {@link #layoutForTests}.
     *
     * <p>This runs synchronously on the render thread, unlike the row trades
     * above. It has to: {@code removeImportedStack} talks to the player's
     * connection, which is not safe off-thread, and interleaving N sells with
     * N removals across two threads would buy a much worse problem than the
     * pause it avoids. {@link ImportTab} makes the same call for the same loop.
     */
    InventorySellResult sellFromInventory(
        VaultApiClient client,
        List<InventoryScanner.ScannedStack> scanned,
        IntConsumer removeStack,
        Button button
    ) {
        if (scanned.isEmpty()) {
            setInventorySellStatus("Nothing in your inventory to sell.", false);
            return new InventorySellResult(0, 0, null);
        }

        int soldCount = 0;
        int skippedCount = 0;
        String abortReason = null;

        for (InventoryScanner.ScannedStack stack : scanned) {
            try {
                client.sellDirectItem(GAME_ID, stack.item().nativeItemId(), stack.item().quantity());
                // The vault answered 200 for this one stack and no other, so
                // the slot it came from is unambiguously the one that was paid
                // for. Nothing to reconcile.
                soldCount++;
                removeStack.accept(stack.slotIndex());
            } catch (VaultApiClient.VaultApiException e) {
                if (e.statusCode != 400) {
                    abortReason = String.valueOf(e.getMessage());
                    break;
                }
                // An expected refusal. The stack stays exactly where it is —
                // never remove on anything but a confirmed sale.
                skippedCount++;
            } catch (InterruptedException e) {
                // Re-assert rather than swallow, matching the rest of this
                // package: whatever owns this thread's interruption policy
                // still needs the flag. This is the render thread, so that
                // matters more here than on the trade executor.
                Thread.currentThread().interrupt();
                abortReason = "interrupted";
                break;
            } catch (Exception e) {
                abortReason = String.valueOf(e.getMessage());
                break;
            }
        }

        StringBuilder status = new StringBuilder()
            .append("Sold ").append(soldCount).append(" stack(s) from your inventory, ")
            .append(skippedCount).append(" not sellable.");
        if (abortReason != null) {
            status.append(" Stopped early: ").append(abortReason);
        }
        setInventorySellStatus(status.toString(), abortReason != null);

        if (soldCount > 0) {
            // At least one removal command went out, and per
            // InventoryScanner.removeImportedStack that send is fire-and-
            // forget: there is no way from here to know the server has applied
            // it. A second click now would re-scan a client-side inventory that
            // may still show the sold stacks and sell them again — paying the
            // player twice for one stack before the first removal even lands.
            // Disabling is the guard; switching tabs away and back calls
            // build(), which hands back a fresh, enabled button.
            button.active = false;
            button.setMessage(Component.literal("Sold — reopen tab"));
        }
        return new InventorySellResult(soldCount, skippedCount, abortReason);
    }

    private void setInventorySellStatus(String message, boolean isError) {
        inventorySellStatus = message;
        inventorySellIsError = isError;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    String inventorySellStatus() {
        return inventorySellStatus;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    boolean inventorySellIsError() {
        return inventorySellIsError;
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
     * {@link #visibleCount} past this row, or a scroll that carried the row out of
     * the window, drops it from the map — where enabling the button that was
     * clicked is both the best available answer and a no-op, since
     * {@link #buildRows} took that widget off the screen on its way out.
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

    /** Package-private for {@code ShopTabTest}. */
    int scrollOffset() {
        return scrollOffset;
    }

    /** Package-private for {@code ShopTabTest}. */
    long selectedQuantity() {
        return selectedQuantity;
    }

    /**
     * Test-only stand-in for {@link #build}: puts a listing set and a window size
     * on this tab without a {@link VaultScreen}, which a unit test cannot
     * construct — it needs a running game client, and {@code build} would fetch
     * over HTTP and lay out real widgets besides. Everything the scroll behaviour
     * depends on is these two numbers plus {@link #scrollOffset}, so this is
     * enough to drive {@link #mouseScrolled} exactly as the wheel does; the
     * {@code screen} stays null, which is the branch that skips the widget
     * rebuild. Same testability concession as the two-executor constructor and
     * {@link #resetSharedStateForTests}. Also resets {@link #selectedQuantity},
     * mirroring the reset {@link #build} does, so a test standing in for "the
     * tab was rebuilt" sees the same quantity reset a real rebuild would cause.
     */
    void layoutForTests(List<VaultApiClient.ShopListing> listings, int visibleCount) {
        this.listings = listings;
        this.visibleCount = visibleCount;
        this.scrollOffset = 0;
        this.selectedQuantity = QUANTITY_OPTIONS[0];
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }

        int y = ROW_START_Y;
        for (VaultApiClient.ShopListing listing : visibleListings()) {
            String row = listing.subcategory()
                + " — sell " + listing.sellPrice()
                + " / buy " + listing.buyPrice();
            graphics.text(currentScreen.font(), Component.literal(row), LABEL_X, y + LABEL_Y_OFFSET, COLOR_TEXT);
            y += ROW_HEIGHT;
        }

        drawScrollbar(graphics, currentScreen);

        // Two independent lines rather than one shared one: a row trade and an
        // inventory run report on different things, and the run is long enough
        // that overwriting a trade's result partway through it would read as
        // the trade having been undone.
        int statusY = y + LABEL_Y_OFFSET;
        if (!statusMessage.isEmpty()) {
            graphics.text(currentScreen.font(), Component.literal(statusMessage),
                SELL_BUTTON_X, statusY, statusIsError ? COLOR_ERROR : COLOR_SUCCESS);
            statusY += STATUS_LINE_HEIGHT;
        } else if (listings.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            graphics.text(currentScreen.font(), Component.literal("The shop has no listings."),
                SELL_BUTTON_X, statusY, COLOR_MUTED);
            statusY += STATUS_LINE_HEIGHT;
        }
        if (!inventorySellStatus.isEmpty()) {
            graphics.text(currentScreen.font(), Component.literal(inventorySellStatus),
                SELL_BUTTON_X, statusY, inventorySellIsError ? COLOR_ERROR : COLOR_SUCCESS);
        }
    }

    /**
     * Track plus thumb down the right-hand gutter, drawn only when there is
     * something off screen — otherwise the bar would fill its own track and say
     * nothing. Two filled rectangles rather than a widget: the wheel is the
     * interaction, and this is the indicator that tells the player how much of
     * the shop it still has to cover.
     */
    private void drawScrollbar(GuiGraphicsExtractor graphics, VaultScreen screen) {
        if (visibleCount <= 0 || listings.size() <= visibleCount) {
            return;
        }
        int trackHeight = visibleCount * ROW_HEIGHT;
        int left = screen.width - SCROLLBAR_RIGHT_MARGIN - SCROLLBAR_WIDTH;
        int right = left + SCROLLBAR_WIDTH;
        graphics.fill(left, ROW_START_Y, right, ROW_START_Y + trackHeight, COLOR_SCROLL_TRACK);

        int thumbHeight = scrollThumbHeight(trackHeight, visibleCount, listings.size());
        int thumbTop = ROW_START_Y
            + scrollThumbOffset(trackHeight, thumbHeight, scrollOffset, visibleCount, listings.size());
        graphics.fill(left, thumbTop, right, thumbTop + thumbHeight, COLOR_SCROLL_THUMB);
    }
}
