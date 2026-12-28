package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.MmoCpgMod;
import dev.nategriff.mmocpg.PendingRequests;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Pushes chosen stacks from the player's inventory into the vault: a scrollable
 * list of everything the scan found, one checkbox per stack, and one button
 * that sends whatever is ticked.
 *
 * <h2>Why one HTTP call per stack instead of one batched call</h2>
 *
 * <p>{@code POST /api/players/me/items/import} takes a batch and answers with
 * two <em>separate</em> lists — {@code imported} and {@code rejected} — neither
 * of which carries an index or any other handle back to the request position it
 * came from. {@code rejected} entries carry only a {@code nativeItemId} and a
 * reason. That is unambiguous only while every item in the batch has a distinct
 * {@code nativeItemId}, which is exactly what a real inventory does not look
 * like: two damaged pickaxes, or four stacks of cobblestone spread across
 * different slots, all share one {@code nativeItemId}. The server imports items
 * one at a time and can start rejecting partway through the batch (its capacity
 * check runs per item, so "vault full" hits mid-batch), so a batch really can
 * come back with some of the {@code minecraft:cobblestone} entries imported and
 * others rejected — and nothing in the response says which slots those were.
 *
 * <p>Both ways of guessing are destructive. Removing a slot that was actually
 * rejected destroys an item that never reached the vault; leaving a slot that
 * was actually imported leaves a physical copy behind that a later import turns
 * into a genuine vault-side duplicate. So this sends each selected stack as its
 * own single-element batch: a response of exactly one imported and zero
 * rejected can only refer to the one stack that was sent, and
 * {@link InventoryScanner#removeImportedStack} is called for that slot alone.
 *
 * <p>The cost is still N sequential requests — {@link #dispatchImportStack}
 * only ever has one mint call outstanding at a time, by construction, the same
 * as before — but issue #66 moved that call (and the removal-confirmation
 * read-back ahead of it, issues #76/#78) off the render thread, so the game no
 * longer freezes while they run one after another; see {@link #mintExecutor}'s
 * own javadoc for the mechanics. {@link MyVaultTab} was converted the same way
 * by issue #46; {@link LinkTab} never needed it, since it makes no vault call
 * from {@link VaultTab#build}. The loop still aborts on the first
 * transport-level failure, so an unreachable vault still costs one connect
 * timeout rather than N of them — just no longer a timeout the player has to
 * sit through a frozen screen for. Letting the player untick most of the list
 * is also the cheapest way to make that cost smaller, which it was not when the
 * only option was "send everything".
 *
 * <h2>Where the selection lives</h2>
 *
 * <p>{@link #selectedSlots} — a set of raw inventory slot indices — is the
 * source of truth, not the {@link Checkbox} widgets. That is forced rather than
 * chosen: MC 26.2's {@code Checkbox} exposes {@code selected()} but no setter,
 * so "Select None" cannot flip the boxes that are on screen, it can only build
 * new ones; and a row scrolled out of view has its widget removed entirely, so
 * a tick stored in the widget would vanish with it and silently come back
 * ticked. Keeping the set on the tab makes both cases fall out for free — the
 * boxes are rebuilt from it, never read back into it except through
 * {@link #setSelected}, which is what a click on one calls.
 *
 * <p>A slot index is the right key because {@code scanForImport} produces one
 * per occupied slot, so it is unique within a scan even when two slots hold
 * items that are identical on the wire — the same duplicate-{@code nativeItemId}
 * problem the batching section above is about, which is why the label a row
 * shows is emphatically not what the selection is keyed by.
 *
 * <p>Everything about the selection resets on {@link #build}: every scanned
 * stack starts ticked, which keeps "open the tab, press send" doing exactly
 * what it did before this was selectable. A deselection is deliberately not
 * carried across a rebuild, because a rebuild is a fresh scan and slot 7 may
 * hold something else entirely by then — carrying the tick across by index
 * would silently transfer the player's decision to a different item.
 *
 * <h2>Scrolling</h2>
 *
 * <p>Only {@link #rowCapacity} rows fit between the control line and the strip
 * reserved for "Back to Game", and an inventory is routinely longer than that.
 * {@link #scrollOffset} is the index of the stack drawn on the first row, so
 * the rows are a moving window ({@link #visibleStacks}) over the scan rather
 * than its head, and the wheel moves it via {@link #mouseScrolled}. The
 * geometry is {@link ScrollWindow}, shared with {@link ShopTab}.
 *
 * <p>A scroll rebuilds the row checkboxes through
 * {@code VaultScreen.removeWidget}/{@code addRenderableWidget} rather than
 * {@code Screen.rebuildWidgets()}. Not because rebuilding is expensive here —
 * unlike {@link ShopTab} and {@link MyVaultTab}, this tab's {@code build()}
 * makes no vault call, so the cost would only be a re-scan — but because it
 * would be <em>wrong</em>: {@code rebuildWidgets()} re-runs {@code build()},
 * which re-scans and re-ticks everything, so every wheel notch would throw away
 * the player's deselections. It is also not reachable from here, since
 * {@code Screen.rebuildWidgets} is protected and {@code VaultScreen} widens
 * {@code removeWidget}/{@code addRenderableWidget} instead precisely so a tab
 * can move its own rows without going through it.
 */
public class ImportTab implements VaultTab {
    /** Rows start below the control line — see {@link #CONTROL_Y}. */
    private static final int ROW_START_Y = 64;
    /**
     * A checkbox is {@code Checkbox.getBoxSize(font)} = 17px tall for a
     * single-line label on the standard 9px font, so this leaves 3px between
     * rows.
     */
    private static final int ROW_HEIGHT = 20;
    private static final int ROW_X = 20;

    /** Sits in the gap between the tab bar (bottom edge y=40) and {@link #ROW_START_Y}. */
    private static final int CONTROL_Y = 42;
    private static final int CONTROL_HEIGHT = 16;
    private static final int CONTROL_GAP = 4;
    private static final int SELECT_ALL_WIDTH = 60;
    private static final int SELECT_NONE_WIDTH = 66;
    /** Gap between the two select-everything toggles and the send button. */
    private static final int SEND_BUTTON_GAP = 8;
    private static final int SEND_BUTTON_WIDTH = 140;

    /**
     * Vertical space kept clear at the bottom for {@code VaultScreen}'s "Back to
     * Game" button, whose top edge sits at {@code height - 26}. Same budget
     * {@link ShopTab} and {@link MyVaultTab} use, and it matters here for the
     * same reason it does in {@code ShopTab}: these rows are clickable widgets,
     * so a row drawn past the bottom would sit on top of the close button and
     * steal its clicks.
     */
    private static final int BOTTOM_RESERVED = 34;
    /**
     * Rows held back from {@link #rowCapacity} for the status line. Two, not
     * {@code ShopTab}'s one, because this tab's status routinely wraps: it names
     * every distinct rejection reason a run collected.
     */
    private static final int STATUS_RESERVED_ROWS = 2;
    private static final int STATUS_MAX_WIDTH = 280;
    private static final int STATUS_SIDE_MARGIN = 20;
    private static final int STATUS_TOP_GAP = 4;
    private static final int OPAQUE_WHITE = 0xFFFFFFFF;
    private static final int COLOR_MUTED = 0xFFAAAAAA;

    /** Label the send button wears once a run has removed something — see {@link #importSelected}. */
    private static final String LOCKED_LABEL = "Imported — reopen tab";

    /**
     * Deliberately <em>not</em> {@code volatile}, unlike {@link LinkTab}'s
     * field of the same name. Every write happens either in {@link #build},
     * inside a button's {@code onPress}, or inside a completion callback
     * dispatched through {@link #renderThreadExecutor} — and the only read is
     * in {@link #renderExtra}. All of those run on the render thread: issues
     * #76/#78 moved the import loop off strict same-call-stack synchronicity
     * (it now waits on a background-scheduled read-back between sending a
     * removal and calling the vault — see {@link #importSelected}), but every
     * hop back into code that touches this field is still marshalled through
     * {@link #renderThreadExecutor}, so there remains no cross-thread write to
     * this field and {@code volatile} would still be cargo cult. {@code
     * LinkTab} needs {@code volatile} because {@code LinkManager} fires its
     * callbacks directly from a background poll thread with no such
     * marshalling. The same reasoning covers every other field on this class,
     * including the plain {@link HashSet} below.
     */
    private static final String STILL_WAITING = " earlier import(s) or sale(s) still waiting for the vault.";

    private String statusMessage = "";

    /** The last scan, in slot order. The window and the selection are both indexed off this. */
    private List<InventoryScanner.ScannedStack> scanned = List.of();

    /** Slot indices the player has ticked — see the class javadoc for why this is not read off the widgets. */
    private final Set<Integer> selectedSlots = new HashSet<>();

    /** Index into {@link #scanned} of the stack drawn on the first row. */
    private int scrollOffset;

    /** How many rows the window is wide; {@code min(scan size, row capacity)}. */
    private int visibleCount;

    /**
     * Set by a run that removed at least one stack, cleared only by
     * {@link #build}. Separate from the button's own {@code active} flag because
     * {@link #refreshSendButton} recomputes that from the selection every time a
     * checkbox moves, and a lock must survive the player carrying on ticking
     * rows afterwards.
     */
    private boolean sendLocked;

    /**
     * Set the instant {@link #importSelected} dispatches its (now
     * asynchronous — issues #76/#78) run and cleared, unconditionally, only
     * once that run actually finishes — see {@link #finishImportRun}.
     * Distinct from {@link #sendLocked}, which is the <em>after</em>-a-run
     * state: this one exists so a second press cannot start a second run
     * while the first is still waiting on a removal confirmation or a vault
     * call, the same "not reachable by clicking, here as enforcement" guard
     * {@code ShopTab.inventorySellInFlight} is for its own bulk sell.
     *
     * <p><b>Race-fix Finding 1 (see {@code
     * sdd/issues-76-78-race-fix-brief.md}):</b> deliberately <em>not</em>
     * reset by {@link #layout} — unlike {@link #sendLocked}, the selection or
     * the scan, this field tracks whether a real, already-dispatched
     * asynchronous chain is still executing anywhere between
     * {@link #dispatchImportStack} starting and {@link #finishImportRun}
     * running, which a UI rebuild cannot change the truth of. The original
     * #76/#78 fix reset this in {@link #layout} alongside the UI fields, which
     * let {@code VaultScreen.switchTo} re-selecting this already-active tab —
     * a rebuild on the very same live instance, not a fresh one — re-arm the
     * send button and start a second run while the first was still genuinely
     * waiting on a background read-back (up to ~16s: 250ms doubling to 8000ms across
     * 6 attempts). Both chains' removals would then target the same slots,
     * and once the (idempotent) removal landed, both confirmations could
     * succeed and both mint into the vault — duplication, not merely stale
     * UI. This field now changes only at the two points named above: set the
     * instant a chain actually starts, cleared the instant it actually ends,
     * regardless of how many rebuilds happened in between.
     *
     * <p><b>B3 — {@code static}, not per-instance.</b> Race-fix Finding 1
     * above only closes the gap for a rebuild of the <em>same</em> {@code
     * ImportTab} instance (a tab switch away and back). {@code VaultScreen}'s
     * constructor builds a fresh tab list — a fresh {@code ImportTab} among
     * them — every time the vault screen opens (keybind or {@code /vault}),
     * so a plain instance field left this guard unable to see a run a
     * <em>different</em>, now-superseded instance had already dispatched:
     * pressing Esc mid-run and reopening with the keybind handed the player a
     * brand-new {@code ImportTab} whose fresh, {@code false}
     * {@code importRunInFlight} knew nothing about it, and a fresh scan (not
     * yet caught up to a removal still mid-flight — see the class javadoc's
     * "Where the selection lives" section) could still show the very stack
     * already being sent. A second "Send Selected" click there dispatched a
     * second, independent {@code removeAndConfirm}/{@code importItems} chain
     * for the same physical item; the removal command is idempotent, so both
     * chains' read-backs could report confirmed and both mint into the vault
     * — credited twice for one item. Mirrors {@code ShopTab}'s identical fix
     * for its own "Sell inventory" bulk button ({@code
     * ShopTab.inventorySellInFlight}), which the same review that caught this
     * cites verbatim: {@code ShopTab}'s comment there names <em>why</em> its
     * own instance does not survive a screen close and reopen, and this
     * class's "Send Selected" is structurally identical to that button, not
     * to {@code ShopTab}'s per-row Buy/Sell ({@code ShopTab.inFlight}, keyed
     * per {@code sell:<subcategory>}/{@code buy:<subcategory>}) — one click
     * here always dispatches one run over however many slots are ticked, the
     * same "one bulk action, one outstanding-run slot" shape {@code
     * ShopTab.inventorySellInFlight} has, not "one outstanding slot per
     * independently-clickable row" the way {@code ShopTab.inFlight} is keyed.
     * A per-slot guard was considered (the brief that reported this asked
     * for one "if practical") and rejected for the same reason {@code
     * ShopTab} rejected a finer-grained lock for its own bulk sell path
     * (see {@code ShopTab.sellRowFromInventory}'s javadoc): this run is a
     * single sequential dispatch chain over the whole selection, not N
     * independently-lockable ones, so a per-slot set would only ever be
     * fully held or fully empty in practice while adding real complexity
     * (acquiring/releasing per slot as {@link #dispatchImportStack}'s
     * recursion reaches and finishes each one) for no genuine increase in
     * concurrency.
     */
    private static boolean importRunInFlight;

    /**
     * The <em>current</em> "Send Selected" button, replaced by every {@link
     * #buildControls} — including a fresh {@code ImportTab}'s first {@link
     * #build()} after a screen reopen. B3's cross-instance counterpart to
     * {@link #sendButton}: {@link #finishImportRun}'s completion can land
     * after the instance that dispatched it has been superseded by a screen
     * close/reopen, and re-enabling only {@code this} (stale) instance's own,
     * now off-screen {@link #sendButton} would leave the <em>live</em>
     * button — built by whichever instance is actually on screen when the
     * run finishes — stuck disabled forever, since nothing else would ever
     * flip it back on. Mirrors {@code ShopTab.currentInventorySellButton}
     * exactly, for the identical reason. {@code null} until the first {@link
     * #buildControls}, or in a test that never called it — {@link
     * #useSendButtonForTests} sets both this and {@link #sendButton}
     * together so every pre-existing single-instance test keeps seeing
     * {@code this} as its own live instance, unchanged.
     */
    private static Button currentSendButton;

    /**
     * {@code true} exactly when a <em>different, now-superseded</em>
     * instance's stale run locked {@link #currentSendButton} on its way out
     * — the cross-instance branch of {@link #finishImportRun} — and the
     * <em>live</em> instance's own {@link #sendLocked} has no way to know
     * it. Without this, {@link #refreshSendButton} recomputes {@code
     * button.active} solely from {@code this} instance's own {@link
     * #sendLocked}/{@link #selectedSlots}, which the cross-instance branch
     * never touches (it cannot safely touch a different instance's private
     * fields) — so the very next ordinary interaction on the live instance
     * ({@link #setSelected}, any checkbox click, or {@link
     * #setAllSelected}) calls {@link #refreshSendButton} and silently
     * re-arms a button {@link #finishImportRun} just locked, since {@code
     * this.sendLocked} is still {@code false}. A player who then clicks
     * "Send Selected" dispatches {@code removeAndConfirm} against a slot
     * the stale run already emptied — idempotent-command shaped, so it
     * confirms empty on the first read-back and mints the same physical
     * item a second time. Exactly the family of duplication B3 exists to
     * close, reachable by an entirely ordinary next click, not a rebuild.
     *
     * <p>Static for the same reason {@link #importRunInFlight} and {@link
     * #currentSendButton} are: it describes a fact about the shared,
     * currently-live button, not about any one instance. Set in the
     * cross-instance branch of {@link #finishImportRun} (mirroring whatever
     * it decides {@link #currentSendButton}'s own state should be), read by
     * {@link #refreshSendButton} alongside {@link #sendLocked}, and cleared
     * only by {@link #layout} — exactly {@link #sendLocked}'s own "dead
     * until the next build" contract, extended to cover a lock this
     * instance did not itself set.
     */
    private static boolean staleRunLockedSend;

    /**
     * Bumped every time {@link #layout} runs — i.e. every {@link #build} and
     * every direct test call — and captured by {@link #importSelected} at the
     * start of a run. An in-flight run's completion callbacks compare their
     * captured value against this field before touching {@link #sendLocked}
     * or {@link #statusMessage}, and skip those two writes if it no longer
     * matches — but, per {@link #importRunInFlight}'s own javadoc (race-fix
     * Finding 1), the completion callback still clears {@code
     * importRunInFlight} and refreshes the send button unconditionally,
     * generation match or not: that field tracks whether any chain, current
     * or superseded, is still genuinely running, not this build's displayed
     * UI state, so gating its clear on a generation match that a rebuild can
     * change out from under it would leave it stuck true forever the first
     * time a rebuild happened mid-run.
     *
     * <p>This exists because issues #76/#78 gave this class a real
     * asynchronous gap for the first time: a run now waits on a
     * background-scheduled read-back (see {@link #importSelected}) before
     * calling the vault for each stack, so a player can switch away from
     * Import and back — which calls {@link #build} again on this <em>same</em>
     * instance, per {@code VaultScreen.switchTo} — while a run from before
     * the switch is still waiting. Without this guard, that stale run's
     * eventual completion would clobber the fresh build's reset state. This
     * follows {@code LinkManager}'s {@code generation} and {@code
     * ShopTab.buildGeneration}'s shape rather than {@code ShopTab}'s other
     * static, cross-instance-surviving fields ({@code inFlight}, {@code
     * tradeButtons}): unlike a vault trade, an in-flight import run whose
     * <em>screen</em> is closed and reopened (not just tab-switched) still
     * needs to run to completion against the live player and vault — the
     * command was already sent by the time confirmation starts, so abandoning
     * the vault call after a confirmed removal would be a guaranteed loss,
     * not just a redundant retry — it only needs to stop touching a
     * particular {@code ImportTab} instance's own now-superseded UI state,
     * which a per-instance counter is enough for.
     */
    private int buildGeneration;

    /** The row checkboxes currently on screen, so a scroll can take them off it again. */
    private final List<Checkbox> rowCheckboxes = new ArrayList<>();

    /**
     * The current send button. Held rather than passed through
     * {@code Button.OnPress} because the selection can change without a press —
     * every checkbox click has to move this button's label and enabled state.
     */
    private Button sendButton;

    /** Stashed in {@link #build} because {@link #renderExtra} needs the font and dimensions. */
    private VaultScreen screen;

    /**
     * Marshals a finished removal confirmation (or, in production, a
     * background {@code ScheduledExecutorService} tick) onto the render
     * thread — see {@link InventoryScanner#confirmSlotState}. Same shape
     * {@code ShopTab.RENDER_THREAD} uses.
     */
    private static final Executor RENDER_THREAD = task -> Minecraft.getInstance().execute(task);

    /**
     * Runs the vault-mint HTTP call ({@code client.importItems(...)}) that
     * {@link #dispatchImportStack} makes once a stack's removal is confirmed —
     * issue #66's fix. Before this, that call ran synchronously inside the
     * removal-confirmation callback, which in production lands on the render
     * thread (see {@link InventoryScanner#confirmSlotState}'s {@code
     * renderThreadExecutor.execute(...)} hand-off) — so the mint call, exactly
     * like every other vault call this mod makes, still blocked the whole game
     * for its round trip despite issues #76/#78 already having moved the
     * <em>removal</em> confirmation off strict same-call-stack synchronicity.
     *
     * <p>A single daemon thread, created lazily on the first stack actually
     * dispatched — {@code ShopTab.TRADE_EXECUTOR}'s original, pre-issue-#81
     * shape (a single thread, not the pool #81 later widened it to), chosen
     * deliberately rather than copied by default. Issue #81 widened {@code
     * ShopTab}'s trade executor because <em>independent</em> row trades —
     * sharing no mutable state — could otherwise queue behind one slow
     * request and read as the whole Shop screen freezing. Nothing here is
     * independent in that sense: {@link #dispatchImportStack}'s chain is
     * sequential by construction (recursion only reaches {@code index + 1}
     * once the current stack's own callback — confirmation, then mint, then
     * reconciliation — has completed), so there is never more than one mint
     * call actually queued against this executor at a time regardless of how
     * many threads back it. {@link #importRunInFlight} additionally guarantees
     * only one run is ever in flight across the whole tab, so there is no
     * independent-parallel-request scenario here for a wider pool to help
     * with — widening it would only ever grow an idle pool, never shorten the
     * queue, so a single thread is not an oversight but the correctly-sized
     * answer for this call site.
     *
     * <p>Static, matching {@code ShopTab.TRADE_EXECUTOR}: {@link #build}
     * (and therefore this tab's constructor) reruns on every tab switch and
     * screen re-layout, and {@link VaultTab} has no teardown hook to shut a
     * per-instance executor down from, so an executor created per instance
     * would accumulate threads across rebuilds. One process-wide daemon
     * thread costs nothing when idle and never needs shutting down.
     */
    private static final Executor MINT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mmocpg-import-mint");
        t.setDaemon(true);
        return t;
    });

    private final InventoryScanner.DelayScheduler confirmScheduler;
    private final Executor renderThreadExecutor;
    private final Executor mintExecutor;

    public ImportTab() {
        this(InventoryScanner.PRODUCTION_DELAY_SCHEDULER, RENDER_THREAD, MINT_EXECUTOR);
    }

    /**
     * Package-private seam for {@code ImportTabTest}: production's real
     * {@link InventoryScanner.DelayScheduler} runs on a real background
     * scheduler, the real render-thread executor needs a running game, and
     * the real {@link #mintExecutor} completes on its own schedule against a
     * real HTTP call — none of which a unit test can step through. Same
     * testability concession {@code ShopTab}'s multi-arg constructor takes,
     * and for the same reason.
     */
    ImportTab(InventoryScanner.DelayScheduler confirmScheduler, Executor renderThreadExecutor, Executor mintExecutor) {
        this.confirmScheduler = confirmScheduler;
        this.renderThreadExecutor = renderThreadExecutor;
        this.mintExecutor = mintExecutor;
    }

    @Override
    public String label() {
        return "Import";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        // The screen cleared its widget set before calling this, so every widget
        // reference held here is already off the screen. Dropping them now means
        // buildRows' removal loop only ever has real work to do on the scroll
        // path, and that a build which bails out below cannot leave
        // refreshSendButton writing to a button nothing renders.
        rowCheckboxes.clear();
        sendButton = null;

        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            // Can't happen via the in-game keybind, but VaultScreen has no hard
            // guarantee it was opened from a world, and a silently empty tab
            // reads as a bug during the manual checkpoint.
            statusMessage = "No player in world — open this from in-game.";
            layout(List.of(), 0);
            return;
        }

        layout(InventoryScanner.scanForImport(player), rowCapacity(screen.height));
        buildControls(screen);
        buildRows(screen);
        String missed = HeldRemovals.takeUnseen();
        if (missed != null) {
            statusMessage = missed;
        }
    }

    /**
     * Puts a scan on the tab: everything ticked, window back at the top, no
     * lock. The half of {@link #build} that needs neither a player nor a screen,
     * which is what lets {@code ImportTabTest} drive the real code path rather
     * than a stand-in — same testability seam {@link ShopTab#layoutForTests}
     * provides, except that this one is on the production path too.
     */
    void layout(List<InventoryScanner.ScannedStack> scanned, int rowCapacity) {
        // Invalidates any run dispatched before this call — see buildGeneration's
        // own javadoc. Bumped unconditionally, including on a test's direct
        // call: a test that calls layout() a second time mid-run is asking for
        // exactly the same "this is a fresh state" semantics a real rebuild gets.
        ++buildGeneration;
        this.scanned = List.copyOf(scanned);
        this.selectedSlots.clear();
        for (InventoryScanner.ScannedStack stack : this.scanned) {
            if (stack.dataNotKept() == null) {
                this.selectedSlots.add(stack.slotIndex());
            }
        }
        this.visibleCount = Math.min(this.scanned.size(), Math.max(0, rowCapacity));
        this.scrollOffset = 0;
        this.sendLocked = false;
        int unsent = PendingRequests.INSTANCE.waitingCount();
        if (statusMessage.isEmpty() || statusMessage.endsWith(STILL_WAITING)) {
            statusMessage = unsent > 0 ? unsent + STILL_WAITING : "";
        }
        // B3 fix (Important #1): a stale, cross-instance lock must not
        // survive past the next build the way sendLocked itself does not --
        // a fresh layout() means a fresh scan, so whatever an earlier,
        // now-superseded instance's run locked this button over is no
        // longer relevant to what THIS scan shows. See staleRunLockedSend's
        // own javadoc.
        staleRunLockedSend = false;
        // importRunInFlight is deliberately NOT reset here -- see its own
        // javadoc (race-fix Finding 1, sdd/issues-76-78-race-fix-brief.md).
        // Resetting it on every rebuild -- including VaultScreen.switchTo
        // re-selecting this already-active tab, which discards and rebuilds
        // on this SAME live instance -- let a run genuinely still waiting on
        // a background read-back get re-armed and started a second time over
        // the same physical slots: closeable duplication, not merely stale
        // UI. It only changes at dispatchImportStack's first call and
        // finishImportRun's unconditional clear.
    }

    /**
     * The control line: two select-everything toggles and the send button.
     * Added straight from {@link #build} and never rebuilt — unlike the rows,
     * nothing about their bounds depends on state a scroll can move, and the
     * send button is mutated in place by {@link #refreshSendButton} rather than
     * replaced, so that {@link #sendLocked} has something stable to hold onto.
     */
    private void buildControls(VaultScreen screen) {
        screen.addRenderableWidget(Button.builder(Component.literal("Select All"), b -> setAllSelected(true))
            .bounds(ROW_X, CONTROL_Y, SELECT_ALL_WIDTH, CONTROL_HEIGHT)
            .build());
        screen.addRenderableWidget(Button.builder(Component.literal("Select None"), b -> setAllSelected(false))
            .bounds(selectNoneLeft(), CONTROL_Y, SELECT_NONE_WIDTH, CONTROL_HEIGHT)
            .build());

        sendButton = Button.builder(Component.literal(""), b -> runImport())
            .bounds(sendButtonLeft(), CONTROL_Y, SEND_BUTTON_WIDTH, CONTROL_HEIGHT)
            .build();
        // B3: this instance's button is now the live one -- see
        // currentSendButton's own javadoc.
        currentSendButton = sendButton;
        screen.addRenderableWidget(sendButton);
        refreshSendButton();
    }

    /**
     * Replaces the row checkboxes with the ones the current
     * {@link #scrollOffset} calls for. Called from {@link #build} — where the
     * removals are no-ops, since the screen cleared its widget set before
     * calling it — and from every scroll or select-all that changes what a row
     * should show, where they are not.
     *
     * <p>Rebuilt rather than relabelled or re-ticked for two independent
     * reasons: a checkbox <em>is</em> its slot, since the slot index is baked
     * into its {@code onValueChange} handler and reusing the widget for another
     * row would re-point that; and {@code Checkbox} has no setter for its own
     * tick, so there is no way to move an existing one anyway.
     */
    private void buildRows(VaultScreen screen) {
        for (Checkbox stale : rowCheckboxes) {
            screen.removeWidget(stale);
        }
        rowCheckboxes.clear();

        int y = ROW_START_Y;
        for (InventoryScanner.ScannedStack stack : visibleStacks()) {
            int slotIndex = stack.slotIndex();
            Checkbox box = Checkbox.builder(Component.literal(rowLabel(stack)), screen.font())
                .pos(ROW_X, y)
                .selected(selectedSlots.contains(slotIndex))
                // Checkbox.onPress flips its own state first and hands the new
                // value here, so this only has to record it.
                .onValueChange((checkbox, selected) -> setSelected(slotIndex, selected))
                .build();
            box.active = stack.dataNotKept() == null;
            rowCheckboxes.add(box);
            screen.addRenderableWidget(box);
            y += ROW_HEIGHT;
        }
    }

    /**
     * What a row says. The raw {@code nativeItemId} rather than a friendly name
     * because a client-side friendly-name lookup is not something this mod has
     * for Phase 1, and it matches the plain rows {@link MyVaultTab} already
     * draws. It is display only — the selection is keyed by slot index, so two
     * rows reading {@code minecraft:coal x64} are still two independently
     * tickable stacks.
     */
    static String rowLabel(VaultApiClient.ImportItem item) {
        return item.nativeItemId() + " x" + item.quantity();
    }

    /** A row for a stack that cannot be imported says why. */
    static String rowLabel(InventoryScanner.ScannedStack stack) {
        return stack.dataNotKept() == null
            ? rowLabel(stack.item())
            : rowLabel(stack.item()) + " (kept: " + stack.dataNotKept() + " would be lost)";
    }

    /** Records a checkbox's new state. The only path from a widget back into {@link #selectedSlots}. */
    void setSelected(int slotIndex, boolean selected) {
        if (selected) {
            selectedSlots.add(slotIndex);
        } else {
            selectedSlots.remove(slotIndex);
        }
        refreshSendButton();
    }

    /**
     * Ticks or unticks every scanned stack, including the ones scrolled out of
     * view. The visible rows have to be rebuilt rather than updated because
     * {@code Checkbox} has no setter — see the class javadoc.
     */
    void setAllSelected(boolean selected) {
        selectedSlots.clear();
        if (selected) {
            for (InventoryScanner.ScannedStack stack : scanned) {
                if (stack.dataNotKept() == null) {
                    selectedSlots.add(stack.slotIndex());
                }
            }
        }
        refreshSendButton();
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            buildRows(currentScreen);
        }
    }

    /**
     * Keeps the send button honest about what a press would do right now. The
     * lock wins over the count: a run that removed stacks leaves the button dead
     * until the next {@link #build}, and ticking more rows afterwards must not
     * quietly re-arm it. {@link #importRunInFlight} wins too — not reachable by
     * clicking (the button is already disabled the instant a run starts), but
     * enforced here the same way {@code ShopTab.buildInventorySellButton} enforces
     * its own in-flight flag, rather than merely hoped for.
     *
     * <p>Touches only {@code this} instance's own {@link #sendButton}, {@link
     * #sendLocked} and {@link #selectedSlots} — correct whenever {@code this}
     * is the live instance (every call site except one: a press, a build, or
     * this same instance's own run finishing), which is also the only case
     * where those per-instance fields are the right ones to read from at
     * all. {@link #finishImportRun} is the one call site that is not
     * guaranteed to be the live instance (B3) and handles the cross-instance
     * case separately, through {@link #currentSendButton}, rather than here.
     *
     * <p>{@link #staleRunLockedSend} wins alongside {@link #sendLocked} —
     * Important #1's fix: a lock a <em>different</em> instance's stale run
     * placed on this same live button must survive an ordinary checkbox
     * click ({@link #setSelected}/{@link #setAllSelected} both call this),
     * not just a rebuild's own {@link #sendLocked}. See that field's own
     * javadoc for the exact duplication this closes.
     */
    private void refreshSendButton() {
        Button button = this.sendButton;
        if (button == null) {
            return;
        }
        boolean locked = sendLocked || staleRunLockedSend;
        button.setMessage(Component.literal(
            locked ? LOCKED_LABEL : "Send Selected (" + selectedSlots.size() + ")"));
        button.active = !locked && !importRunInFlight && !selectedSlots.isEmpty();
    }

    /** The stacks the window currently puts on screen. */
    List<InventoryScanner.ScannedStack> visibleStacks() {
        return scanned.subList(scrollOffset, scrollOffset + visibleCount);
    }

    /**
     * The ticked stacks, in slot order — on screen or not. Scrolling is a view,
     * not a filter: a row the player ticked and then scrolled past still goes.
     */
    private List<InventoryScanner.ScannedStack> selectedStacks() {
        List<InventoryScanner.ScannedStack> selected = new ArrayList<>(selectedSlots.size());
        for (InventoryScanner.ScannedStack stack : scanned) {
            if (selectedSlots.contains(stack.slotIndex())) {
                selected.add(stack);
            }
        }
        return selected;
    }

    /**
     * Rows that fit between the first row and the strip reserved for "Back to
     * Game", less the ones held back for the status line.
     *
     * <p>Takes the height rather than the screen so {@code ImportTabTest} can
     * check the budget without a live game.
     */
    static int rowCapacity(int screenHeight) {
        int fits = (screenHeight - ROW_START_Y - BOTTOM_RESERVED) / ROW_HEIGHT;
        return Math.max(0, fits - STATUS_RESERVED_ROWS);
    }

    /**
     * Moves the window by whole rows on a wheel turn. Returns whether the event
     * was consumed, so an inventory that fits on screen leaves the wheel to
     * whatever else might want it.
     *
     * <p>Only the sign of {@code scrollY} is used: a mouse reports ±1 per notch
     * but a trackpad reports arbitrary fractions, and a fractional row has no
     * meaning when a row is a checkbox.
     */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY == 0) {
            return false;
        }
        int rows = scrollY > 0 ? -ScrollWindow.ROWS_PER_NOTCH : ScrollWindow.ROWS_PER_NOTCH;
        int target = ScrollWindow.clamp(scrollOffset + rows, scanned.size(), visibleCount);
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

    /** What one import run did. {@code abortReason} is null when the run reached the end of the selection. */
    record ImportRunResult(int importedCount, int rejectedCount, String abortReason) {}

    /**
     * Confirms a slot's removal command actually took effect and reports the
     * outcome — the seam {@link #importSelected} dispatches through for each
     * selected stack, so its own dispatch loop stays drivable from a unit
     * test without a live {@code LocalPlayer}. Production wires this to
     * {@link InventoryScanner#removeImportedStackAndConfirm}; {@code
     * ImportTabTest} wires it to a fake that decides confirmed/not-confirmed
     * synchronously per slot, the same "a live-player dependency becomes a
     * plain functional seam" split {@code ShopTab.StackAdjuster} already uses.
     */
    @FunctionalInterface
    interface ConfirmingRemover extends RemovalContext {
        void removeAndConfirm(int slotIndex, Consumer<Boolean> onConfirmed);
    }

    /**
     * Resolves the player and hands the selection to {@link #importSelected}.
     * The production half of the pair: everything that needs a live game — the
     * player and the removal command — lives here, so the loop itself stays
     * drivable from a unit test.
     *
     * <p>Deliberately does <em>not</em> re-scan. The old all-or-nothing button
     * did, because its only input was "whatever is in the inventory right now";
     * this one's input is the set of rows the player ticked, and those rows name
     * the stacks from {@link #build}'s scan. Re-scanning would either re-key the
     * selection against slots the player never looked at or throw the selection
     * away, and neither is what the ticks meant. Sending a stale slot is safe on
     * its own terms: the removal is confirmed by a read-back before anything is
     * sent to the vault (see {@link #importSelected}), and the removal names a
     * slot rather than a stack, so the worst a stale entry can do is import an
     * item the player has since moved into that slot — the same exposure the
     * previous version had between its scan and its first request.
     *
     * <p>Also where issue #59's permission gate lives: {@link
     * PermissionGate#hasGamemasterPermission} is checked once here, fresh
     * every call, before {@link #importSelected} runs at all — see {@link
     * PermissionGate}'s class javadoc for why this specific gate is the
     * fix. Placing it here rather than inside {@link #importSelected} keeps
     * that method's own unit tests free of any live-player dependency,
     * matching the split the rest of this javadoc already describes.
     */
    private void runImport() {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            statusMessage = "No player in world — nothing to import.";
            return;
        }
        // Issue #59: /item replace, which the ConfirmingRemover below eventually
        // sends, is gated server-side at Commands.LEVEL_GAMEMASTERS — see
        // PermissionGate's javadoc for the javap corroboration. Checked fresh
        // here, before importSelected sends anything, rather than cached: a
        // lacking permission means the removal would silently no-op, which
        // issues #76/#78's read-back confirmation now correctly detects and
        // reports — but there is no reason to make the player wait through that
        // detection when the answer is already knowable up front.
        if (!PermissionGate.hasGamemasterPermission(player.permissions())) {
            statusMessage = "Insufficient permission to import — this requires cheats enabled "
                + "(singleplayer) or operator status (server).";
            return;
        }
        boolean useNamespacedCommands = currentScreen.linkManager().useNamespacedCommands();
        // What each ticked slot held at the click. The vault preview runs before
        // any removal, so the player has time to move things around.
        Map<Integer, VaultApiClient.ImportItem> expected = new HashMap<>();
        for (InventoryScanner.ScannedStack stack : selectedStacks()) {
            expected.put(stack.slotIndex(), stack.item());
        }
        IntegratedServer server = WorldSave.hostedServer();
        HeldRemovals held = new HeldRemovals(currentScreen.client()::holdItem, mintExecutor, renderThreadExecutor);
        importSelected(currentScreen.client(), new ConfirmingRemover() {
            @Override
            public String unconfirmedNote() {
                return held.note();
            }

            @Override
            public boolean playerStillHere() {
                return InventoryScanner.isLivingPlayer(player);
            }

            @Override
            public boolean saveWorld() {
                return WorldSave.saveAndWait(server);
            }

            @Override
            public boolean savesWorld() {
                return server != null;
            }

            @Override
            public void removeAndConfirm(int slotIndex, Consumer<Boolean> onConfirmed) {
                if (!InventoryScanner.slotStillHolds(player, slotIndex, expected.get(slotIndex))) {
                    held.notRemoved(onConfirmed);
                    return;
                }
                InventoryScanner.removeImportedStackAndConfirm(
                    player, slotIndex, useNamespacedCommands, confirmScheduler, renderThreadExecutor,
                    outcome -> held.settle(outcome, expected.get(slotIndex), onConfirmed));
            }
        });
    }

    /**
     * Imports one selected stack at a time, in slot order, and reports the
     * finished run's tally through {@code onComplete} rather than a
     * synchronous return value.
     *
     * <h2>The fix (issues #76/#78)</h2>
     *
     * <p>Before this fix, a stack was minted into the vault first and removed
     * from the inventory second — so a removal that silently failed (a
     * permission gap, or a command a server plugin shadows; see {@code
     * InventoryScanner}'s and {@code PermissionGate}'s own javadoc) left the
     * player holding both the physical item and a fresh vault copy.
     * Reordering alone does not fix this: {@code sendCommand} is
     * fire-and-forget, so sending the removal first and immediately minting
     * next still assumes success blindly, just in the other order. The real
     * fix is confirmation — for each selected stack, {@code remover} (in
     * production, {@link InventoryScanner#removeImportedStackAndConfirm})
     * sends the removal and then re-reads the same slot back, on a short
     * delay with a couple of retries, before this method decides anything:
     *
     * <ul>
     *   <li><b>Confirmed empty</b> — {@code client.importItems(...)} is called
     *       for that stack, exactly as before.</li>
     *   <li><b>Not confirmed</b> — the vault is never called for that stack.
     *       Nothing was removed (the read-back never matched), so the item is
     *       still exactly where it started; the run counts it alongside an
     *       ordinary vault rejection and moves on to the next selected stack,
     *       the same "one bad item does not end the run" rule the vault-side
     *       rejection branch below already followed.</li>
     * </ul>
     *
     * <p>One residual risk this reordering cannot fully close: once a
     * removal <em>is</em> confirmed, the stack is genuinely gone before the
     * vault has been asked about it. Two different things can then happen,
     * and this method treats them differently on purpose:
     *
     * <ul>
     *   <li><b>The vault rejects it in-band</b> ({@code imported} empty,
     *       {@code rejected} non-empty). Ordinary refusals are caught by the
     *       preview before anything is removed (issue #118), so one arriving
     *       here means the vault changed since the preview. The stack is lost,
     *       and the run stops.</li>
     *   <li><b>The vault call itself fails</b> (a thrown exception — a
     *       network blip, the vault down, or an unexpected response shape).
     *       This is not an ordinary per-item outcome; it is a sign the vault
     *       itself may be unhealthy, so the run stops here rather than
     *       risking the same loss again on every remaining stack.</li>
     * </ul>
     *
     * <p>Neither of these is an oversight: the alternative (crediting the
     * vault before confirming removal, or removing after) is exactly the
     * duplication bug this fix exists to close, and duplication — repeatable,
     * at-will value creation — is the more damaging failure mode for a shared
     * economy than an occasional, non-repeatable loss on an item the vault
     * was never going to accept anyway. See {@code sdd/issues-76-78-report.md}
     * for the full reasoning.
     *
     * <p>Package-private, taking a {@link ConfirmingRemover} rather than a
     * {@code LocalPlayer}, so {@code ImportTabTest} can drive it: a {@code
     * ScannedStack} is a record over an int and a DTO, but a player needs a
     * running game. Same seam {@link ShopTab#sellFromInventory} takes for its
     * own removal callback.
     */
    void importSelected(VaultApiClient client, ConfirmingRemover remover) {
        importSelected(client, remover, result -> { });
    }

    /**
     * The five-argument counterpart {@code ImportTabTest} actually drives:
     * {@code onComplete} is the seam a synchronous return value used to be,
     * back when this method could finish (and report a tally) before
     * returning to its caller. Production has nothing to do with the result
     * — the tab's own fields are already updated by the time this fires, the
     * same convention {@code ShopTab.sellFromInventory}'s four/five-argument
     * split uses.
     */
    void importSelected(VaultApiClient client, ConfirmingRemover remover, Consumer<ImportRunResult> onComplete) {
        if (ServerGateway.active()) {
            statusMessage = ServerGateway.USE_SERVER;
            onComplete.accept(new ImportRunResult(0, 0, ServerGateway.USE_SERVER));
            return;
        }
        List<InventoryScanner.ScannedStack> selected = selectedStacks();
        if (selected.isEmpty()) {
            statusMessage = scanned.isEmpty()
                ? "Nothing in your inventory to import."
                : "Nothing selected — tick the items you want to send.";
            onComplete.accept(new ImportRunResult(0, 0, null));
            return;
        }
        if (importRunInFlight) {
            // Not reachable by clicking — refreshSendButton disables the
            // button for as long as this is true — here as enforcement of
            // that invariant rather than a hope about it, mirroring
            // ShopTab.sellFromInventory's identical guard.
            return;
        }
        String busy = InventoryBusy.running();
        if (busy != null) {
            statusMessage = InventoryBusy.waitMessage(busy);
            return;
        }
        importRunInFlight = true;
        refreshSendButton();
        statusMessage = "Checking with the vault...";
        previewThenImport(client, remover, selected, buildGeneration, onComplete);
    }

    /**
     * Issue #118: asks the vault which selected stacks it would accept before
     * any of them is removed. Refused stacks stay in the inventory. If the
     * vault cannot answer, nothing is removed at all.
     */
    private void previewThenImport(
        VaultApiClient client,
        ConfirmingRemover remover,
        List<InventoryScanner.ScannedStack> selected,
        int myGeneration,
        Consumer<ImportRunResult> onComplete
    ) {
        List<VaultApiClient.ImportItem> items = selected.stream().map(InventoryScanner.ScannedStack::item).toList();
        mintExecutor.execute(() -> {
            VaultApiClient.ImportPreview preview = null;
            String failure = null;
            try {
                preview = client.previewImport(items);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failure = "the vault check was interrupted";
            } catch (VaultApiClient.VaultApiException e) {
                failure = e.statusCode == 404
                    ? "this vault is older than the mod, so update the vault first"
                    : "the vault check failed (" + e.getMessage() + ")";
            } catch (Exception e) {
                failure = "the vault check failed (" + e.getMessage() + ")";
            }

            VaultApiClient.ImportPreview finalPreview = preview;
            String finalFailure = failure;
            renderThreadExecutor.execute(() -> {
                if (finalFailure != null) {
                    finishImportRun(0, 0, new LinkedHashSet<>(), finalFailure + " — nothing was removed",
                        myGeneration, onComplete);
                    return;
                }
                boolean[] accepted = new boolean[selected.size()];
                Set<String> reasons = new LinkedHashSet<>();
                if (finalPreview != null && size(finalPreview.results()) == selected.size()) {
                    for (VaultApiClient.ImportVerdict verdict : finalPreview.results()) {
                        if (verdict.index() < 0 || verdict.index() >= selected.size()) {
                            continue;
                        }
                        accepted[verdict.index()] = verdict.accepted();
                        if (!verdict.accepted()) {
                            reasons.add((verdict.reason() == null ? "refused" : verdict.reason())
                                + " (kept in your inventory)");
                        }
                    }
                } else {
                    finishImportRun(0, 0, reasons, "unexpected response from vault — nothing was removed",
                        myGeneration, onComplete);
                    return;
                }
                List<InventoryScanner.ScannedStack> toSend = new ArrayList<>(selected.size());
                for (int i = 0; i < selected.size(); i++) {
                    if (accepted[i]) {
                        toSend.add(selected.get(i));
                    }
                }
                dispatchImportStack(client, remover, toSend, 0, 0, selected.size() - toSend.size(), reasons,
                    myGeneration, onComplete);
            });
        });
    }

    /**
     * Sends and confirms {@code selected.get(index)}'s removal, then — only
     * once that confirmation answers — either dispatches the mint call and
     * moves on, or (not confirmed) moves on without ever calling the vault.
     * See {@link #importSelected}'s javadoc for the full reasoning behind
     * this order and for the one residual risk it does not close.
     *
     * <p>Reads as recursion but never grows the call stack in production: a
     * real {@link ConfirmingRemover} always hands its callback to an {@link
     * java.util.concurrent.Executor} rather than invoking it inline, so the
     * stack unwinds between stacks regardless of how many are selected — the
     * same shape {@code ShopTab.dispatchInventorySellStack} uses. A test's
     * fake remover is free to call back synchronously instead, which is what
     * lets most of {@code ImportTabTest} stay as direct, synchronous
     * assertions despite this method's production asynchrony.
     *
     * <h2>The mint call itself runs off the render thread too (issue #66)</h2>
     *
     * <p>Once a removal is confirmed, the vault-mint call ({@code
     * client.importItems(...)}) is dispatched to {@link #mintExecutor} rather
     * than made inline — before this fix it was the one piece of this chain
     * still running synchronously wherever the confirmation callback landed,
     * which in production is the render thread (see {@link
     * InventoryScanner#confirmSlotState}). This mirrors {@code
     * ShopTab.dispatchRowSellStack} exactly: the confirmation callback (already
     * async) dispatches the HTTP call to a background executor, that background
     * lambda catches {@code InterruptedException} (re-asserting the interrupt
     * flag) and any other {@code Exception} separately and captures the outcome
     * into local variables, and the outcome is marshalled back onto {@link
     * #renderThreadExecutor} — mutating {@code rejectionReasons} and recursing
     * into {@code index + 1}, or calling {@link #finishImportRun} — before any
     * of that render-thread-owned state is touched. The three branches
     * (in-band success, in-band rejection, thrown exception) are otherwise
     * unchanged from before this fix; only the thread each runs on changed.
     *
     * <p>{@code myGeneration} guards every write this method (or its
     * callback) makes to {@link #sendLocked} or {@link #statusMessage} — see
     * {@link #buildGeneration}'s own javadoc for why a stale run must stop
     * touching those fields, but must still finish sending the commands and
     * calling the vault it already started (nothing here is skipped by the
     * generation check except the bookkeeping writes at the very end of each
     * branch). {@link #importRunInFlight} is deliberately excluded from that
     * list — see its own javadoc (race-fix Finding 1): it clears
     * unconditionally in {@link #finishImportRun} regardless of generation,
     * because it tracks whether any chain is still running at all, not this
     * build's displayed state. Adding the {@link #mintExecutor} hop above does
     * not change either guard's semantics: it is one more asynchronous step
     * inside the same already-guarded window between {@link #importSelected}
     * setting {@link #importRunInFlight} and {@link #finishImportRun} clearing
     * it, and {@code myGeneration} is still captured once, at the top of that
     * window, and simply carried through one more executor hop before the
     * render-thread continuation checks it — exactly as it was already carried
     * through the pre-existing removal-confirmation hop.
     */
    private void dispatchImportStack(
        VaultApiClient client,
        ConfirmingRemover remover,
        List<InventoryScanner.ScannedStack> selected,
        int index,
        int importedCount,
        int rejectedCount,
        Set<String> rejectionReasons,
        int myGeneration,
        Consumer<ImportRunResult> onComplete
    ) {
        if (index >= selected.size()) {
            finishImportRun(importedCount, rejectedCount, rejectionReasons, null, myGeneration, onComplete);
            return;
        }
        if (!remover.playerStillHere()) {
            finishImportRun(importedCount, rejectedCount, rejectionReasons, RemovalContext.PLAYER_LEFT,
                myGeneration, onComplete);
            return;
        }
        InventoryScanner.ScannedStack stack = selected.get(index);
        remover.removeAndConfirm(stack.slotIndex(), confirmed -> {
            if (!confirmed) {
                // The read-back never matched the expected post-removal state
                // — the command may have been silently blocked (no permission,
                // a shadowed /item — see InventoryScanner's javadoc) or simply
                // not landed in time. Either way nothing was removed, so this
                // is safe to treat like an ordinary vault rejection: leave the
                // stack alone, say why, and move on to the next one rather than
                // ending the whole run over what may be one flaky slot.
                // If the item may be gone after all, the note says what became of it.
                String note = remover.unconfirmedNote();
                rejectionReasons.add(note != null ? note
                    : "could not confirm the item left your inventory — nothing was sent to the vault");
                dispatchImportStack(client, remover, selected, index + 1, importedCount, rejectedCount + 1,
                    rejectionReasons, myGeneration, onComplete);
                return;
            }
            // Issue #66: the mint call itself — the actual HTTP round trip —
            // no longer runs inline on whatever thread the confirmation
            // callback landed on (the render thread, in production). It is
            // dispatched to mintExecutor, and only the outcome is marshalled
            // back through renderThreadExecutor below, mirroring
            // ShopTab.dispatchRowSellStack's identical shape.
            mintExecutor.execute(() -> {
                VaultApiClient.ImportResult result = null;
                boolean interrupted = false;
                Exception failure = null;
                boolean saved = remover.saveWorld();
                PendingRequests pending = PendingRequests.INSTANCE;
                String key = VaultApiClient.newRequestKey();
                try {
                    if (saved && remover.savesWorld()) {
                        pending.keep(client, PendingRequests.Kind.IMPORT, stack.item(), key);
                    }
                    result = client.importItems(List.of(stack.item()), key);
                } catch (VaultApiClient.VaultApiException e) {
                    failure = e;
                    if (PendingRequests.isFinalRefusal(e)) {
                        pending.settle(key);
                    }
                } catch (InterruptedException e) {
                    // Re-assert rather than swallow, matching every other
                    // executor callback in this codebase — this thread is
                    // mintExecutor's own, so leaving the flag set is what lets
                    // it wind down properly.
                    Thread.currentThread().interrupt();
                    interrupted = true;
                } catch (Exception e) {
                    failure = e;
                }
                // Any answer ends it, except a full vault, which can make room.
                if (result != null && !isVaultFull(result)) {
                    pending.settle(key);
                }
                // False once settled, here or by the refusal above.
                boolean waiting = pending.release(key);

                VaultApiClient.ImportResult finalResult = result;
                boolean finalInterrupted = interrupted;
                Exception finalFailure = failure;
                renderThreadExecutor.execute(() -> {
                    if (waiting) {
                        finishImportRun(importedCount, rejectedCount, rejectionReasons,
                            rowLabel(stack.item()) + " was removed from your inventory, but the vault did not "
                                + "take it yet — it is saved and will be sent again automatically",
                            myGeneration, onComplete);
                        return;
                    }
                    if (finalInterrupted) {
                        finishImportRun(importedCount, rejectedCount, rejectionReasons,
                            rowLabel(stack.item()) + " was removed from your inventory, but "
                                + "confirming the vault transfer was "
                                + "interrupted — this item may be lost, please report this",
                            myGeneration, onComplete);
                        return;
                    }
                    if (finalFailure != null) {
                        // A thrown exception is transport- or server-level, and
                        // — as above — the removal already happened, so this
                        // stack is a loss rather than a safe skip. Stopping
                        // here also keeps an unreachable vault to one connect
                        // timeout instead of one per remaining selected stack.
                        finishImportRun(importedCount, rejectedCount, rejectionReasons,
                            rowLabel(stack.item()) + " was removed from your inventory, but "
                                + "the vault call failed ("
                                + finalFailure.getMessage() + ") — this item may be lost, please report this",
                            myGeneration, onComplete);
                        return;
                    }
                    if (finalResult != null && size(finalResult.imported()) == 1 && size(finalResult.rejected()) == 0) {
                        if (!saved) {
                            finishImportRun(importedCount + 1, rejectedCount, rejectionReasons,
                                RemovalContext.NOT_SAVED, myGeneration, onComplete);
                            return;
                        }
                        // A single-element request can only produce a single-element
                        // response, so this imported item is unambiguously the stack
                        // that was just confirmed removed. Nothing to reconcile.
                        dispatchImportStack(client, remover, selected, index + 1, importedCount + 1, rejectedCount,
                            rejectionReasons, myGeneration, onComplete);
                    } else {
                        // The preview accepted this stack and the real import
                        // refused it, so the vault changed in between (for
                        // example another client filled the last slot). The
                        // stack is already removed. Stop here, because the rest
                        // of the preview can no longer be trusted (issue #118).
                        Set<String> lossReasons = new LinkedHashSet<>();
                        collectReasons(finalResult, lossReasons);
                        finishImportRun(importedCount, rejectedCount + 1, rejectionReasons,
                            rowLabel(stack.item()) + " was removed from your inventory, but "
                                + "the vault did not accept it ("
                                + String.join("; ", lossReasons) + ") — this item may be lost, please report this",
                            myGeneration, onComplete);
                    }
                });
            });
        });
    }

    /**
     * Runs exactly once per import run, whether it reached the end of the
     * selection, ran out of unconfirmed-removal patience, or hit a
     * post-confirmation vault failure. See {@link #dispatchImportStack}'s
     * javadoc for why {@code myGeneration} guards {@link #statusMessage} and
     * {@link #sendLocked} here.
     *
     * <p><b>Race-fix Finding 1:</b> {@link #importRunInFlight}'s own clear
     * (and the {@link #refreshSendButton} that follows it) is deliberately
     * <em>outside</em> that generation check, unlike those two fields — see
     * {@link #importRunInFlight}'s javadoc for why. A run whose generation
     * has been superseded by a rebuild still genuinely finishes here (its
     * commands were already sent, its vault calls already made), and this
     * is the only place that clears the flag, so clearing it has to happen
     * regardless of whether this run's generation is still the current one.
     */
    private void finishImportRun(
        int importedCount,
        int rejectedCount,
        Set<String> rejectionReasons,
        String abortReason,
        int myGeneration,
        Consumer<ImportRunResult> onComplete
    ) {
        if (abortReason != null) {
            // The status below is only shown on the tab view that started the
            // run, so a run that outlives it would otherwise lose an item
            // without a trace.
            MmoCpgMod.LOGGER.warn("import stopped early: {}", abortReason);
        }
        if (myGeneration == buildGeneration) {
            StringBuilder status = new StringBuilder()
                .append("Imported ").append(importedCount)
                .append(", rejected ").append(rejectedCount).append('.');
            if (!rejectionReasons.isEmpty()) {
                status.append(" Reason(s): ").append(String.join("; ", rejectionReasons)).append('.');
            }
            if (abortReason != null) {
                status.append(" Stopped early: ").append(abortReason);
            }
            statusMessage = status.toString();

            // At least one removal was confirmed this run — see importSelected's
            // javadoc for why that makes an immediate second run unsafe. A run
            // that imported nothing removed nothing, so the inventory is exactly
            // what it was when the press started and an immediate retry costs
            // nothing.
            sendLocked = importedCount > 0;
        }
        // importRunInFlight must clear here regardless of the generation check
        // above: it tracks whether ANY dispatched chain -- current or stale --
        // is still running, not this build's UI state, and layout() deliberately
        // never resets it (see its own javadoc, race-fix Finding 1). Gating this
        // on the generation match too would leave the flag stuck true forever
        // the first time a rebuild happened mid-run, since nothing else would
        // ever clear it -- refusing every future run, not just the racing one
        // this guard exists to stop. Now that importRunInFlight is static
        // (B3), clearing it here unblocks every ImportTab instance, not just
        // this one.
        importRunInFlight = false;
        if (currentSendButton == null || currentSendButton == sendButton) {
            // this is still the live instance (the ordinary case, and the one
            // every pre-existing test exercises) -- refreshSendButton() reads
            // the CURRENT sendLocked/selectedSlots either way, so re-arming
            // the button here is correct for whichever build is actually
            // live now, stale generation or not.
            refreshSendButton();
        } else {
            // B3: a screen close/reopen replaced this instance (and its own
            // sendButton) with a different, live one while this run was
            // still outstanding -- refreshSendButton() above would only ever
            // touch this now-superseded instance's own, off-screen button,
            // which matters for nothing once the screen has moved on (see
            // ShopTab's "the screen was closed" case for why that alone is
            // harmless). The live button belongs to an instance this one has
            // no reference to and cannot safely read sendLocked/selectedSlots
            // from -- but the live instance's own scan was necessarily taken
            // AFTER this run started (a fresh ImportTab always re-scans on
            // construction), so it already reflects whatever this run has
            // physically done to the inventory by now; the only thing this
            // run's own completion can still leave stale on it is the
            // disabled flag importRunInFlight itself forced at that build.
            // Mirrors ShopTab.finishTrade's preference for the live button
            // over a stale captured one. Conservatively locked (not simply
            // re-enabled) when this run confirmed a removal, for the same
            // reason sendLocked itself is set below: the live instance's
            // already-taken scan cannot know about a removal this run
            // confirms AFTER that scan happened, so treating it as an
            // unresolved physical change -- exactly what sendLocked already
            // means -- is the safe default rather than guessing it is fine
            // to re-arm immediately.
            //
            // staleRunLockedSend is set/cleared alongside the button itself
            // (Important #1's fix): setting only the Button's own active
            // flag here left it re-armable by the live instance's very next
            // ordinary interaction, since refreshSendButton() recomputes
            // active from the LIVE instance's own sendLocked (still false --
            // it never ran this stale run) rather than from anything this
            // branch touches. See staleRunLockedSend's own javadoc for the
            // exact duplication that gap reopened.
            if (importedCount > 0) {
                currentSendButton.setMessage(Component.literal(LOCKED_LABEL));
                currentSendButton.active = false;
                staleRunLockedSend = true;
            } else {
                currentSendButton.active = true;
                staleRunLockedSend = false;
            }
        }
        // The completion callback still fires even for a superseded run: a test
        // driving dispatchImportStack directly (without going through a second
        // layout() call) never sees myGeneration diverge, and production's own
        // no-op default callback makes this branch inert there regardless.
        onComplete.accept(new ImportRunResult(importedCount, rejectedCount, abortReason));
    }

    private static boolean isVaultFull(VaultApiClient.ImportResult result) {
        return result.rejected() != null
            && result.rejected().stream().anyMatch(r -> "vault full".equals(r.reason()));
    }

    private static void collectReasons(VaultApiClient.ImportResult result, Set<String> into) {
        if (result == null || result.rejected() == null || result.rejected().isEmpty()) {
            into.add("unexpected response from vault");
            return;
        }
        for (VaultApiClient.ImportRejection rejection : result.rejected()) {
            into.add(rejection.reason() == null ? "unknown" : rejection.reason());
        }
    }

    private static int size(List<?> list) {
        return list == null ? 0 : list.size();
    }

    // ------------------------------------------------------------------
    // Layout arithmetic, split out so ImportTabTest can check the placement
    // without a live screen — the collisions that matter here (the tab bar
    // above, the first row below, the scrollbar gutter to the right on the
    // narrowest window) are only visible while playing.
    // ------------------------------------------------------------------

    static int controlLineTop() {
        return CONTROL_Y;
    }

    static int controlLineBottom() {
        return CONTROL_Y + CONTROL_HEIGHT;
    }

    static int rowStartY() {
        return ROW_START_Y;
    }

    static int selectNoneLeft() {
        return ROW_X + SELECT_ALL_WIDTH + CONTROL_GAP;
    }

    static int sendButtonLeft() {
        return selectNoneLeft() + SELECT_NONE_WIDTH + SEND_BUTTON_GAP;
    }

    static int sendButtonRight() {
        return sendButtonLeft() + SEND_BUTTON_WIDTH;
    }

    // ------------------------------------------------------------------
    // Package-private accessors for ImportTabTest. renderExtra and the button
    // handlers are the only production readers.
    // ------------------------------------------------------------------

    String statusMessage() {
        return statusMessage;
    }

    int scrollOffset() {
        return scrollOffset;
    }

    int selectedCount() {
        return selectedSlots.size();
    }

    boolean isSelected(int slotIndex) {
        return selectedSlots.contains(slotIndex);
    }

    /**
     * Test-only stand-in for the button {@link #buildControls} creates, which a
     * test cannot get at because it cannot construct a {@link VaultScreen}. A
     * {@link Button} on its own needs nothing but the game registries, so the
     * test builds a real one and this hands it to the same
     * {@link #refreshSendButton} the production button goes through.
     *
     * <p>Also marks {@code this} as the live instance ({@link
     * #currentSendButton}, B3), the same way {@link #buildControls} does —
     * so every pre-existing single-instance test keeps seeing {@code this} as
     * its own live instance, and only a test that deliberately builds a
     * <em>second</em> instance (to stand in for a screen close/reopen) needs
     * to call this again on that second instance to move liveness onto it,
     * exactly as a real reopen would.
     */
    void useSendButtonForTests(Button button) {
        this.sendButton = button;
        currentSendButton = button;
        refreshSendButton();
    }

    /**
     * Test-only reset of the shared static state B3 introduced ({@link
     * #importRunInFlight}, {@link #currentSendButton}, {@link
     * #staleRunLockedSend}) — the same convention {@code
     * ShopTab.resetSharedStateForTests} follows for its own analogous
     * fields. Production code never needs this — the process only ever runs
     * one {@code ImportTab} lineage — but a test suite that constructs a
     * fresh {@code ImportTab} per method would otherwise see one test's
     * in-flight run, button, or lock leak into the next, since these fields
     * now belong to the class, not the instance.
     */
    static boolean importRunning() {
        return importRunInFlight;
    }

    static void resetSharedStateForTests() {
        importRunInFlight = false;
        currentSendButton = null;
        staleRunLockedSend = false;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }

        // The rows themselves are Checkbox widgets and draw themselves; only the
        // scroll indicator and the status line are drawn by hand.
        ScrollWindow.draw(graphics, currentScreen.width, ROW_START_Y,
            visibleCount * ROW_HEIGHT, scrollOffset, visibleCount, scanned.size());

        int y = ROW_START_Y + visibleCount * ROW_HEIGHT + STATUS_TOP_GAP;
        if (scanned.isEmpty() && statusMessage.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            graphics.text(currentScreen.font(),
                Component.literal("Nothing in your inventory to import."), ROW_X, y, COLOR_MUTED);
            return;
        }
        if (statusMessage.isEmpty()) {
            return;
        }
        // Word-wrapped for the same reason LinkTab's status is: a rejection
        // reason list or a whole VaultApiException message ("vault API error
        // 500: <body>") would otherwise run off both edges.
        int wrapWidth = Math.min(STATUS_MAX_WIDTH, Math.max(80, currentScreen.width - 2 * STATUS_SIDE_MARGIN));
        graphics.textWithWordWrap(
            currentScreen.font(),
            Component.literal(statusMessage),
            ROW_X,
            y,
            wrapWidth,
            OPAQUE_WHITE
        );
    }
}
