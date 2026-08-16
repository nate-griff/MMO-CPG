package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;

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
 * <p>The cost is N sequential requests on the render thread. That matches what
 * {@link MyVaultTab} and {@link LinkTab} already do for Phase 1 (localhost vault,
 * a brief freeze on a button press is accepted), and the loop aborts on the
 * first transport-level failure so an unreachable vault costs one connect
 * timeout rather than N of them. Letting the player untick most of the list is
 * also the cheapest way to make that cost smaller, which it was not when the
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
     * field of the same name. Every write happens either in {@link #build} or
     * inside a button's {@code onPress}, and the only read is in
     * {@link #renderExtra} — all three run on the render thread, since the
     * import loop below is fully synchronous and never hands work to another
     * thread. {@code LinkTab} needs {@code volatile} because {@code LinkManager}
     * fires its callbacks from a background poll thread; there is no such
     * second thread here, so there is no cross-thread visibility edge to
     * establish and {@code volatile} would be cargo cult. The same goes for
     * every other field on this class, including the plain {@link HashSet}
     * below.
     */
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
    }

    /**
     * Puts a scan on the tab: everything ticked, window back at the top, no
     * lock. The half of {@link #build} that needs neither a player nor a screen,
     * which is what lets {@code ImportTabTest} drive the real code path rather
     * than a stand-in — same testability seam {@link ShopTab#layoutForTests}
     * provides, except that this one is on the production path too.
     */
    void layout(List<InventoryScanner.ScannedStack> scanned, int rowCapacity) {
        this.scanned = List.copyOf(scanned);
        this.selectedSlots.clear();
        for (InventoryScanner.ScannedStack stack : this.scanned) {
            this.selectedSlots.add(stack.slotIndex());
        }
        this.visibleCount = Math.min(this.scanned.size(), Math.max(0, rowCapacity));
        this.scrollOffset = 0;
        this.sendLocked = false;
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
            Checkbox box = Checkbox.builder(Component.literal(rowLabel(stack.item())), screen.font())
                .pos(ROW_X, y)
                .selected(selectedSlots.contains(slotIndex))
                // Checkbox.onPress flips its own state first and hands the new
                // value here, so this only has to record it.
                .onValueChange((checkbox, selected) -> setSelected(slotIndex, selected))
                .build();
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
                selectedSlots.add(stack.slotIndex());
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
     * quietly re-arm it.
     */
    private void refreshSendButton() {
        Button button = this.sendButton;
        if (button == null) {
            return;
        }
        button.setMessage(Component.literal(
            sendLocked ? LOCKED_LABEL : "Send Selected (" + selectedSlots.size() + ")"));
        button.active = !sendLocked && !selectedSlots.isEmpty();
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
     * its own terms: the vault confirms an item before anything is removed, and
     * the removal names a slot rather than a stack, so the worst a stale entry
     * can do is import an item the player has since moved — the same exposure
     * the previous version had between its scan and its first request.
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
        // Issue #59: /item replace, which importSelected's removeStack callback
        // eventually sends, is gated server-side at Commands.LEVEL_GAMEMASTERS —
        // see PermissionGate's javadoc for the javap corroboration. Checked fresh
        // here, before importSelected mints anything vault-side, rather than
        // cached: a lacking permission means the removal would silently no-op and
        // the vault mint would still have gone through, leaving the player with
        // both the physical stack and a vault duplicate.
        if (!PermissionGate.hasGamemasterPermission(player.permissions())) {
            statusMessage = "Insufficient permission to import — this requires cheats enabled "
                + "(singleplayer) or operator status (server).";
            return;
        }
        boolean useNamespacedCommands = currentScreen.linkManager().useNamespacedCommands();
        importSelected(currentScreen.client(), slot -> InventoryScanner.removeImportedStack(player, slot, useNamespacedCommands));
    }

    /**
     * Imports and removes one selected stack at a time, in slot order.
     *
     * <p>Package-private, taking a slot remover rather than a
     * {@code LocalPlayer}, so {@code ImportTabTest} can drive it: a
     * {@code ScannedStack} is a record over an int and a DTO, but a player needs
     * a running game. Same seam {@link ShopTab#sellFromInventory} takes.
     *
     * <p>{@link InventoryScanner#removeImportedStack} removes a stack by sending
     * a server-authoritative {@code item replace} command, and that send is
     * fire-and-forget: it enqueues the packet and returns immediately, without
     * waiting for the server to process the removal and sync the result back to
     * the client. So a second press right after a successful run cannot safely
     * re-send anything — the just-"removed" stacks may still be sitting in the
     * client's inventory view, and sending them again would mint a duplicate
     * copy of each in the vault. Double-press safety therefore comes from
     * {@link #sendLocked}, which only {@link #build} clears: switching tabs away
     * and back (or reopening the screen) is both the fresh scan and the pause
     * that makes another run safe.
     */
    ImportRunResult importSelected(VaultApiClient client, IntConsumer removeStack) {
        List<InventoryScanner.ScannedStack> selected = selectedStacks();
        if (selected.isEmpty()) {
            statusMessage = scanned.isEmpty()
                ? "Nothing in your inventory to import."
                : "Nothing selected — tick the items you want to send.";
            return new ImportRunResult(0, 0, null);
        }

        int importedCount = 0;
        int rejectedCount = 0;
        Set<String> rejectionReasons = new LinkedHashSet<>();
        String abortReason = null;

        for (InventoryScanner.ScannedStack stack : selected) {
            try {
                VaultApiClient.ImportResult result = client.importItems(List.of(stack.item()));
                if (result != null && size(result.imported()) == 1 && size(result.rejected()) == 0) {
                    // A single-element request can only produce a single-element
                    // response, so this imported item is unambiguously the stack
                    // sitting in stack.slotIndex(). Nothing to reconcile.
                    importedCount++;
                    removeStack.accept(stack.slotIndex());
                } else {
                    // Anything else — a rejection, or a shape the server should
                    // never produce for a one-item batch — leaves the stack
                    // exactly where it is. Never remove on an ambiguous answer.
                    rejectedCount++;
                    collectReasons(result, rejectionReasons);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                abortReason = "interrupted";
                break;
            } catch (Exception e) {
                // A thrown exception is transport- or server-level (per-item
                // refusals come back inside a 200 body), so the rest of the
                // selection would almost certainly fail the same way. Stopping
                // here keeps an unreachable vault to one connect timeout
                // (VaultApiClient.CONNECT_TIMEOUT) instead of one per ticked
                // stack.
                abortReason = String.valueOf(e.getMessage());
                break;
            }
        }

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

        // At least one removal command went out this run — see above for why
        // that makes an immediate second run unsafe. A run that imported nothing
        // removed nothing, so the inventory is exactly what it was when the
        // press started and an immediate retry costs nothing.
        sendLocked = importedCount > 0;
        refreshSendButton();
        return new ImportRunResult(importedCount, rejectedCount, abortReason);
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
     */
    void useSendButtonForTests(Button button) {
        this.sendButton = button;
        refreshSendButton();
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
