package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pushes the player's inventory into the vault: one button that scans, imports,
 * and removes the stacks the vault accepted.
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
 * into a genuine vault-side duplicate. So this sends each scanned stack as its
 * own single-element batch: a response of exactly one imported and zero
 * rejected can only refer to the one stack that was sent, and
 * {@link InventoryScanner#removeImportedStack} is called for that slot alone.
 *
 * <p>The cost is N sequential requests on the render thread. That matches what
 * {@link WalletTab} and {@link LinkTab} already do for Phase 1 (localhost vault,
 * a brief freeze on a button press is accepted), and the loop aborts on the
 * first transport-level failure so an unreachable vault costs one connect
 * timeout rather than N of them.
 */
public class ImportTab implements VaultTab {
    private static final int BUTTON_WIDTH = 200;
    private static final int BUTTON_HEIGHT = 20;
    private static final int BUTTON_Y_OFFSET = -10;
    private static final int STATUS_Y_OFFSET = 16;
    private static final int STATUS_MAX_WIDTH = 280;
    private static final int STATUS_SIDE_MARGIN = 20;
    private static final int OPAQUE_WHITE = 0xFFFFFFFF;

    /**
     * Deliberately <em>not</em> {@code volatile}, unlike {@link LinkTab}'s
     * field of the same name. Every write happens either in {@link #build} or
     * inside the button's {@code onPress}, and the only read is in
     * {@link #renderExtra} — all three run on the render thread, since the
     * import loop below is fully synchronous and never hands work to another
     * thread. {@code LinkTab} needs {@code volatile} because {@code LinkManager}
     * fires its callbacks from a background poll thread; there is no such
     * second thread here, so there is no cross-thread visibility edge to
     * establish and {@code volatile} would be cargo cult.
     */
    private String statusMessage = "";

    /** Stashed in {@link #build} because {@link #renderExtra} needs the font and dimensions. */
    private VaultScreen screen;

    @Override
    public String label() {
        return "Import";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            // Can't happen via the in-game keybind, but VaultScreen has no hard
            // guarantee it was opened from a world, and a silently empty tab
            // reads as a bug during the manual checkpoint.
            statusMessage = "No player in world — open this from in-game.";
            return;
        }

        // Only the label's count comes from this scan. The import itself
        // re-scans at click time (see below), so it can't act on a snapshot
        // that a previous successful import has already emptied.
        int candidateCount = InventoryScanner.scanForImport(player).size();
        screen.addRenderableWidget(Button.builder(
            buttonLabel(candidateCount),
            // Button.OnPress hands back the button that was pressed, which is
            // how the label gets refreshed after a run without needing
            // Screen.rebuildWidgets() (protected, and not widened on VaultScreen).
            this::runImport
        ).bounds(
            screen.width / 2 - BUTTON_WIDTH / 2,
            screen.height / 2 + BUTTON_Y_OFFSET,
            BUTTON_WIDTH,
            BUTTON_HEIGHT
        ).build());
    }

    /**
     * Scans, then imports and removes one stack at a time. Re-scanning here
     * rather than reusing {@link #build}'s snapshot avoids acting on a count
     * that may already be stale by the time the player clicks.
     *
     * <p>{@link InventoryScanner#removeImportedStack} removes a stack by
     * sending a server-authoritative {@code item replace} command, and that
     * send is fire-and-forget: it enqueues the packet and returns
     * immediately, without waiting for the server to process the removal
     * and sync the result back to the client. So a second click right after
     * a successful run can't safely rely on a fresh scan the way a
     * synchronous removal would let it — the just-"removed" stacks may
     * still be sitting in the client's inventory view, and re-scanning
     * would find and re-send them, minting a duplicate copy of each in the
     * vault. Double-click safety therefore comes from disabling the button
     * below whenever this run removed anything, not from re-scanning.
     */
    private void runImport(Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            statusMessage = "No player in world — nothing to import.";
            return;
        }

        List<InventoryScanner.ScannedStack> scanned = InventoryScanner.scanForImport(player);
        if (scanned.isEmpty()) {
            statusMessage = "Nothing in your inventory to import.";
            button.setMessage(buttonLabel(0));
            return;
        }

        VaultApiClient client = currentScreen.client();
        int importedCount = 0;
        int rejectedCount = 0;
        Set<String> rejectionReasons = new LinkedHashSet<>();
        String abortReason = null;

        for (InventoryScanner.ScannedStack stack : scanned) {
            try {
                VaultApiClient.ImportResult result = client.importItems(List.of(stack.item()));
                if (result != null && size(result.imported()) == 1 && size(result.rejected()) == 0) {
                    // A single-element request can only produce a single-element
                    // response, so this imported item is unambiguously the stack
                    // sitting in stack.slotIndex(). Nothing to reconcile.
                    importedCount++;
                    InventoryScanner.removeImportedStack(player, stack.slotIndex());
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
                // batch would almost certainly fail the same way. Stopping here
                // keeps an unreachable vault to one connect timeout
                // (VaultApiClient.CONNECT_TIMEOUT) instead of one per inventory
                // slot.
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

        if (importedCount > 0) {
            // At least one removal command went out this run, and — per the
            // class javadoc above — that command is fire-and-forget: there is
            // no reliable way to know from here whether the server has
            // processed it yet, so a re-scan right now could still see the
            // pre-removal stacks and report a stale, misleadingly-too-high
            // count. Disable the button instead of guessing; this also
            // closes the double-click race, since a second click before the
            // server catches up would otherwise re-send the not-yet-removed
            // stacks and mint a duplicate in the vault. Switching tabs away
            // and back calls build() again, which hands back a fresh,
            // re-enabled button.
            button.active = false;
            button.setMessage(Component.literal("Import complete — reopen this tab to import more"));
        } else {
            // Nothing was removed, so the inventory is exactly what it was
            // when this click started and a fresh scan is trustworthy —
            // let the player retry immediately without leaving the tab.
            button.setMessage(buttonLabel(InventoryScanner.scanForImport(player).size()));
        }
    }

    private static Component buttonLabel(int candidateCount) {
        return Component.literal("Send " + candidateCount + " item(s) to vault");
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

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null || statusMessage.isEmpty()) {
            return;
        }
        // Word-wrapped for the same reason LinkTab's status is: a rejection
        // reason list or a whole VaultApiException message ("vault API error
        // 500: <body>") would otherwise run off both edges.
        int wrapWidth = Math.min(STATUS_MAX_WIDTH, Math.max(80, currentScreen.width - 2 * STATUS_SIDE_MARGIN));
        graphics.textWithWordWrap(
            currentScreen.font(),
            Component.literal(statusMessage),
            currentScreen.width / 2 - wrapWidth / 2,
            currentScreen.height / 2 + STATUS_Y_OFFSET,
            wrapWidth,
            OPAQUE_WHITE
        );
    }
}
