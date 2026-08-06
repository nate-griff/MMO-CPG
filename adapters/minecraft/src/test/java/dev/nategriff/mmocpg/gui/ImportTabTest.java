package dev.nategriff.mmocpg.gui;

import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers what issue #33 added to the Import tab: the player picks which stacks
 * go to the vault instead of sending the whole inventory or nothing.
 *
 * <p>The two properties worth pinning are that the selection is honoured
 * exactly — a deselected stack must never reach the vault, and a stack the
 * vault did not confirm must never be destroyed — and that the selection is
 * the tab's own state rather than the checkboxes'. The latter is not a style
 * preference: MC 26.2's {@code Checkbox} has no public setter, so scrolling a
 * row out of view destroys its widget, and a selection stored in the widget
 * would go with it.
 *
 * <p>No game client is needed. The import runs against a real
 * {@link HttpServer} answering the way the vault does, and everything else is
 * driven through {@code ImportTab}'s package-private seams — {@code layout},
 * which {@code build()} itself calls once it has a scan, and
 * {@code importSelected}, which takes an already-scanned list and a slot
 * remover rather than a {@code LocalPlayer}. Same concession
 * {@code ShopTabTest} makes for {@code sellFromInventory}, and for the same
 * reason: a {@code ScannedStack} is a record over an int and a DTO, but a
 * player needs a running game.
 */
class ImportTabTest {
    private static final String IMPORT_PATH = "/api/players/me/items/import";
    private static final String COAL = "minecraft:coal";
    private static final String SWORD = "minecraft:diamond_sword";
    private static final String DIRT = "minecraft:dirt";

    private HttpServer server;
    private VaultApiClient client;
    private ImportTab tab;

    /** {@code Button.builder(...)} needs the game's registries populated, nothing more. */
    @BeforeAll
    static void bootstrapGameRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        client = new VaultApiClient("http://localhost:" + server.getAddress().getPort(), "test-token");
        tab = new ImportTab();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static InventoryScanner.ScannedStack stack(int slotIndex, String nativeItemId, long count) {
        return new InventoryScanner.ScannedStack(slotIndex,
            new VaultApiClient.ImportItem(nativeItemId, count, null, null, List.of()));
    }

    /** {@code count} distinct stacks in consecutive slots, enough to overflow any window under test. */
    private static List<InventoryScanner.ScannedStack> stacks(int count) {
        List<InventoryScanner.ScannedStack> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(stack(i, "minecraft:item" + i, 1));
        }
        return List.copyOf(out);
    }

    /**
     * Request bodies the fake vault saw, in order. Written from the
     * {@link HttpServer}'s dispatch thread and read from the test thread.
     */
    private final List<String> importRequests = new CopyOnWriteArrayList<>();

    /**
     * Stands in for {@code POST /api/players/me/items/import}, answering each
     * single-item batch with whatever {@code statusFor} picks from the body. A
     * per-request decision is the point: one run has to be able to import some
     * stacks and have others refused, which is the case the removal logic can
     * actually get wrong.
     */
    private void importServer(Function<String, Integer> statusFor) {
        server.createContext(IMPORT_PATH, exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            importRequests.add(body);
            int status = statusFor.apply(body);
            String payload = switch (status) {
                // The vault's own shapes: a one-item batch comes back with the
                // item in exactly one of the two lists.
                case 200 -> "{\"imported\":[{\"id\":\"vault-1\",\"quantity\":1}],\"rejected\":[]}";
                case 422 -> "{\"imported\":[],\"rejected\":[{\"nativeItemId\":\"x\",\"reason\":\"not in catalog\"}]}";
                default -> "vault exploded";
            };
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            // A rejection is reported inside a 200 body, not as an HTTP error —
            // see VaultApiClient.importItems and ImportTab's class javadoc.
            exchange.sendResponseHeaders(status == 422 ? 200 : status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
    }

    /** Imports anything whose native item id is listed, rejects the rest in-band. */
    private void importServerAccepting(String... acceptedItemIds) {
        List<String> accepted = List.of(acceptedItemIds);
        importServer(body -> accepted.stream().anyMatch(body::contains) ? 200 : 422);
    }

    /** Collects the slots the run asked to have emptied, in order. */
    private static final class RemovedSlots implements IntConsumer {
        private final List<Integer> slots = new ArrayList<>();

        @Override
        public void accept(int slotIndex) {
            slots.add(slotIndex);
        }
    }

    private static Button sendButton() {
        return Button.builder(Component.literal("Send Selected (0)"), b -> {}).bounds(0, 0, 140, 16).build();
    }

    private static VaultApiClient unreachableClient() throws IOException {
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        return new VaultApiClient("http://localhost:" + deadPort, "test-token");
    }

    // ------------------------------------------------------------------
    // Selection
    // ------------------------------------------------------------------

    /**
     * The zero-effort path has to stay what it was before issue #33: opening
     * the tab and pressing send imports everything. Deselecting is the new
     * capability, not a new requirement.
     */
    @Test
    void everyScannedStackStartsSelected() {
        tab.layout(List.of(stack(0, COAL, 64), stack(4, SWORD, 1), stack(9, DIRT, 32)), 10);

        assertEquals(3, tab.selectedCount());
        assertTrue(tab.isSelected(0));
        assertTrue(tab.isSelected(4));
        assertTrue(tab.isSelected(9));
    }

    @Test
    void deselectingOneRowLeavesEveryOtherRowSelected() {
        tab.layout(List.of(stack(0, COAL, 64), stack(4, SWORD, 1), stack(9, DIRT, 32)), 10);

        tab.setSelected(4, false);

        assertFalse(tab.isSelected(4));
        assertTrue(tab.isSelected(0));
        assertTrue(tab.isSelected(9));
        assertEquals(2, tab.selectedCount());
    }

    @Test
    void selectNoneAndSelectAllMoveEveryRowAtOnce() {
        tab.layout(stacks(5), 10);

        tab.setAllSelected(false);
        assertEquals(0, tab.selectedCount());

        tab.setAllSelected(true);
        assertEquals(5, tab.selectedCount());
    }

    /**
     * The send button is the only live readout of how much a press would send,
     * so its label has to follow the checkboxes — and a press that would send
     * nothing must not be pressable at all.
     */
    @Test
    void theSendButtonTracksTheSelectionCountAndDisablesAtZero() {
        Button button = sendButton();
        tab.layout(List.of(stack(0, COAL, 64), stack(4, SWORD, 1)), 10);
        tab.useSendButtonForTests(button);

        assertEquals("Send Selected (2)", button.getMessage().getString());
        assertTrue(button.active);

        tab.setSelected(0, false);
        assertEquals("Send Selected (1)", button.getMessage().getString());
        assertTrue(button.active);

        tab.setSelected(4, false);
        assertEquals("Send Selected (0)", button.getMessage().getString());
        assertFalse(button.active, "a press that would send nothing must not be pressable");
    }

    /**
     * The reason the selection lives on the tab rather than on the widgets:
     * {@code Checkbox} has no public setter, so a row that scrolls out of view
     * is destroyed and rebuilt from scratch when it comes back. If the tick
     * state lived in the widget it would silently reset.
     */
    @Test
    void aDeselectionSurvivesScrollingTheRowOutOfViewAndBack() {
        tab.layout(stacks(20), 5);

        tab.setSelected(1, false);
        for (int i = 0; i < 10; i++) {
            scrollDown(tab);
        }
        for (int i = 0; i < 10; i++) {
            scrollUp(tab);
        }

        assertEquals(0, tab.scrollOffset());
        assertFalse(tab.isSelected(1), "scrolling must not silently re-tick a row the player unticked");
        assertEquals(19, tab.selectedCount());
    }

    /**
     * A rebuild — a tab switch, or a window resize — re-scans the inventory,
     * and a fresh scan is a fresh set of stacks: slot 7 may hold something else
     * entirely by then, so carrying a deselection across it by slot index would
     * silently transfer it to a different item. Back to the documented default
     * instead.
     */
    @Test
    void aRebuildReselectsEverything() {
        tab.layout(stacks(5), 10);
        tab.setAllSelected(false);
        assertEquals(0, tab.selectedCount());

        tab.layout(stacks(5), 10);

        assertEquals(5, tab.selectedCount(), "a fresh scan starts from the everything-selected default");
    }

    @Test
    void aRowNamesTheItemAndItsCount() {
        assertEquals("minecraft:coal x64", ImportTab.rowLabel(stack(0, COAL, 64).item()));
    }

    // ------------------------------------------------------------------
    // Sending the selection
    // ------------------------------------------------------------------

    /**
     * The property issue #33 is actually about: a deselected stack must not be
     * offered to the vault, and — since it was never imported — must not be
     * removed from the inventory either.
     */
    @Test
    void onlyTheSelectedStacksAreSentAndRemoved() {
        importServer(body -> 200);
        RemovedSlots removed = new RemovedSlots();
        tab.layout(List.of(stack(0, COAL, 64), stack(4, SWORD, 1), stack(9, DIRT, 32)), 10);

        tab.setSelected(4, false);
        ImportTab.ImportRunResult result = tab.importSelected(client, removed);

        assertEquals(2, importRequests.size(), "the deselected stack must never reach the vault");
        assertTrue(importRequests.stream().noneMatch(b -> b.contains(SWORD)), importRequests.toString());
        assertEquals(List.of(0, 9), removed.slots, "only the sent-and-confirmed slots may be emptied");
        assertEquals(2, result.importedCount());
        assertEquals(0, result.rejectedCount());
        assertNull(result.abortReason());
    }

    /** One request per stack, never one batch — the invariant the whole tab is built around. */
    @Test
    void eachSelectedStackIsSentAsItsOwnSingleItemBatch() {
        importServer(body -> 200);
        tab.layout(List.of(stack(0, COAL, 64), stack(1, COAL, 64), stack(2, COAL, 64)), 10);

        tab.importSelected(client, new RemovedSlots());

        assertEquals(3, importRequests.size(), "three stacks must be three requests, not one batch");
        for (String body : importRequests) {
            assertEquals(1, body.split("nativeItemId", -1).length - 1,
                "each request must carry exactly one item: " + body);
        }
    }

    /**
     * A rejection is an ordinary outcome — a player carrying something the
     * vault's catalog does not know — so it must not end the run. It must also
     * leave the stack exactly where it is: removing on an unconfirmed answer
     * destroys an item that never reached the vault.
     */
    @Test
    void aRejectedStackIsSkippedRatherThanAbortingTheRun() {
        importServerAccepting(COAL);
        RemovedSlots removed = new RemovedSlots();
        tab.layout(List.of(stack(0, SWORD, 1), stack(1, COAL, 5), stack(2, COAL, 5)), 10);

        ImportTab.ImportRunResult result = tab.importSelected(client, removed);

        assertEquals(3, importRequests.size(), "every selected stack must still have been offered");
        assertEquals(List.of(1, 2), removed.slots, "a rejected stack must survive");
        assertEquals(2, result.importedCount());
        assertEquals(1, result.rejectedCount());
        assertNull(result.abortReason());
        assertTrue(tab.statusMessage().contains("Imported 2, rejected 1"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("not in catalog"), tab.statusMessage());
    }

    /**
     * The other side of that rule: a thrown exception is transport- or
     * server-level, so the rest of the run would almost certainly fail the same
     * way. Stopping keeps an unreachable vault to one connect timeout rather
     * than one per selected stack.
     */
    @Test
    void aServerErrorAbortsTheRestOfTheRun() {
        importServer(body -> body.contains(SWORD) ? 500 : 200);
        RemovedSlots removed = new RemovedSlots();
        tab.layout(List.of(stack(0, COAL, 5), stack(1, SWORD, 1), stack(2, COAL, 5)), 10);

        ImportTab.ImportRunResult result = tab.importSelected(client, removed);

        assertEquals(2, importRequests.size(), "the run must stop at the failure, not carry on to slot 2");
        assertEquals(List.of(0), removed.slots);
        assertEquals(1, result.importedCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(tab.statusMessage().contains("Stopped early"), tab.statusMessage());
    }

    @Test
    void anUnreachableVaultAbortsWithoutRemovingAnything() throws IOException {
        RemovedSlots removed = new RemovedSlots();
        tab.layout(List.of(stack(0, COAL, 5), stack(1, COAL, 5)), 10);

        ImportTab.ImportRunResult result = tab.importSelected(unreachableClient(), removed);

        assertTrue(removed.slots.isEmpty(), "an unimported stack must survive");
        assertEquals(0, result.importedCount());
        assertNotEquals(null, result.abortReason());
    }

    /**
     * Carried forward from the all-or-nothing version, and the reason it is
     * carried forward is unchanged: {@code InventoryScanner.removeImportedStack}
     * is fire-and-forget, so a second press before the server has applied the
     * removals would re-send stacks the client still shows and mint duplicates
     * in the vault.
     */
    @Test
    void aRunThatImportedSomethingLocksTheSendButton() {
        importServer(body -> 200);
        Button button = sendButton();
        tab.layout(List.of(stack(0, COAL, 5)), 10);
        tab.useSendButtonForTests(button);

        tab.importSelected(client, new RemovedSlots());

        assertFalse(button.active, "a run that removed stacks must not be immediately repeatable");
        assertNotEquals("Send Selected (1)", button.getMessage().getString(),
            "and the label must say why it is dead");
    }

    /**
     * ...and the converse. Nothing was removed, so the client's inventory view
     * is exactly what it was and an immediate retry is safe — which matters
     * more here than it did before, since "everything I picked was rejected" is
     * a state the player may well want to fix and retry.
     */
    @Test
    void aRunThatImportedNothingLeavesTheSendButtonUsable() {
        importServerAccepting(); // every stack rejected
        Button button = sendButton();
        tab.layout(List.of(stack(0, SWORD, 1)), 10);
        tab.useSendButtonForTests(button);

        ImportTab.ImportRunResult result = tab.importSelected(client, new RemovedSlots());

        assertEquals(0, result.importedCount());
        assertEquals(1, result.rejectedCount());
        assertTrue(button.active, "nothing was removed, so the player may retry without leaving the tab");
        assertEquals("Send Selected (1)", button.getMessage().getString());
    }

    /**
     * A locked run must stay locked even though the checkboxes are still live —
     * ticking a row afterwards refreshes the button, and that refresh must not
     * quietly re-arm it.
     */
    @Test
    void changingTheSelectionAfterALockedRunDoesNotReArmTheButton() {
        importServer(body -> 200);
        Button button = sendButton();
        tab.layout(List.of(stack(0, COAL, 5), stack(1, DIRT, 5)), 10);
        tab.useSendButtonForTests(button);

        tab.importSelected(client, new RemovedSlots());
        assertFalse(button.active);

        tab.setSelected(0, false);
        tab.setAllSelected(true);

        assertFalse(button.active, "only a rebuild may re-arm the button after a run that removed stacks");
    }

    /**
     * Not reachable by pressing — the button is disabled at zero selected — but
     * the run must still be inert rather than falling back to the whole scan,
     * and it must not engage the lock, since nothing was removed.
     */
    @Test
    void sendingWithNothingSelectedNeverReachesTheVault() {
        importServer(body -> 200);
        Button button = sendButton();
        tab.layout(stacks(3), 10);
        tab.useSendButtonForTests(button);

        tab.setAllSelected(false);
        ImportTab.ImportRunResult result = tab.importSelected(client, new RemovedSlots());

        assertEquals(0, importRequests.size(), "an empty selection must not fall back to sending everything");
        assertEquals(0, result.importedCount());
        assertTrue(tab.statusMessage().contains("Nothing selected"), tab.statusMessage());

        tab.setAllSelected(true);
        assertTrue(button.active, "nothing was removed, so re-ticking a row must re-arm the button");
        assertEquals("Send Selected (3)", button.getMessage().getString());
    }

    @Test
    void anEmptyInventorySaysSo() {
        importServer(body -> 200);
        tab.layout(List.of(), 10);

        ImportTab.ImportRunResult result = tab.importSelected(client, new RemovedSlots());

        assertEquals(0, importRequests.size());
        assertEquals(0, result.importedCount());
        assertFalse(tab.statusMessage().isEmpty());
    }

    // ------------------------------------------------------------------
    // Scrolling. The arithmetic itself lives in ScrollWindow and is already
    // pinned by ShopTabTest; what is tested here is this tab's own window —
    // that it is a moving view over the scanned stacks rather than their head,
    // and that it stops at both ends.
    // ------------------------------------------------------------------

    /** One wheel notch away from the player; MC reports that as a negative vertical delta. */
    private static boolean scrollDown(ImportTab tab) {
        return tab.mouseScrolled(0, 0, 0, -1);
    }

    private static boolean scrollUp(ImportTab tab) {
        return tab.mouseScrolled(0, 0, 0, 1);
    }

    private static String firstVisible(ImportTab tab) {
        return tab.visibleStacks().getFirst().item().nativeItemId();
    }

    @Test
    void scrollingDownAdvancesTheVisibleWindow() {
        tab.layout(stacks(20), 5);

        assertEquals("minecraft:item0", firstVisible(tab));
        assertEquals(5, tab.visibleStacks().size());

        assertTrue(scrollDown(tab), "a scroll that moves the window must report the event consumed");

        assertEquals(1, tab.scrollOffset());
        assertEquals("minecraft:item1", firstVisible(tab));
        assertEquals("minecraft:item5", tab.visibleStacks().getLast().item().nativeItemId());
    }

    @Test
    void scrollingStopsWithTheLastStackVisible() {
        tab.layout(stacks(20), 5);

        for (int i = 0; i < 100; i++) {
            scrollDown(tab);
        }

        assertEquals(15, tab.scrollOffset(), "the window must stop where the last stack is the last row");
        assertEquals("minecraft:item19", tab.visibleStacks().getLast().item().nativeItemId());
        assertFalse(scrollDown(tab), "a scroll at the bottom changes nothing and must not claim the event");
    }

    @Test
    void scrollingUpStopsAtTheFirstStack() {
        tab.layout(stacks(20), 5);

        scrollDown(tab);
        scrollDown(tab);
        assertEquals(2, tab.scrollOffset());

        for (int i = 0; i < 10; i++) {
            scrollUp(tab);
        }

        assertEquals(0, tab.scrollOffset(), "the offset must never go negative");
        assertEquals("minecraft:item0", firstVisible(tab));
    }

    @Test
    void scrollingIsANoOpWhenEveryStackFits() {
        tab.layout(stacks(3), 10);

        assertFalse(scrollDown(tab));
        assertFalse(scrollUp(tab));
        assertEquals(0, tab.scrollOffset());
        assertEquals(3, tab.visibleStacks().size());
    }

    @Test
    void scrollingAnEmptyInventoryIsHarmless() {
        tab.layout(List.of(), 10);

        assertFalse(scrollDown(tab));
        assertFalse(scrollUp(tab));
        assertEquals(0, tab.scrollOffset());
        assertTrue(tab.visibleStacks().isEmpty());
    }

    /**
     * A scrolled-away row is off the screen but still selected, so a send must
     * still include it — the window is a view, not the selection.
     */
    @Test
    void sendingIncludesStacksThatAreScrolledOutOfView() {
        importServer(body -> 200);
        tab.layout(stacks(8), 3);

        tab.importSelected(client, new RemovedSlots());

        assertEquals(8, importRequests.size(), "every selected stack goes, on screen or not");
    }

    // ------------------------------------------------------------------
    // Layout budget
    // ------------------------------------------------------------------

    /**
     * Rows have to fit between the control line and the strip reserved for
     * "Back to Game", with room left for the status line — which on this tab
     * routinely wraps to two lines, since it lists every rejection reason.
     */
    @Test
    void rowCapacityLeavesRoomForTheStatusLineAndTheCloseButton() {
        // 64 (first row) + 6*20 (rows) + 34 (reserved) = 218 -> 6 rows fit, 4 offered.
        assertEquals(4, ImportTab.rowCapacity(218));
        assertEquals(0, ImportTab.rowCapacity(100), "a window too short offers no rows");
        assertEquals(0, ImportTab.rowCapacity(0), "and a degenerate height must not go negative");
    }

    /**
     * The control line sits in the gap between the tab bar (bottom edge y=40)
     * and the first row, and must clear the scrollbar gutter on the narrowest
     * window Minecraft's GUI scaling produces. Collisions here are only visible
     * while playing, which is exactly what makes them worth pinning.
     */
    @Test
    void theControlLineFitsBetweenTheTabBarAndTheRows() {
        assertTrue(ImportTab.controlLineTop() >= 40, "the control line must clear the tab bar");
        assertTrue(ImportTab.controlLineBottom() <= ImportTab.rowStartY(),
            "and must sit entirely above the first row");
        assertTrue(ImportTab.sendButtonRight() <= ScrollWindow.left(320),
            "the send button must not reach into the scrollbar gutter at the minimum GUI-scaled width");
    }
}
