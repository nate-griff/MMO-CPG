package dev.nategriff.mmocpg.gui;

import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.ServerMode;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 * {@code importSelected}, which takes an already-scanned list and a {@link
 * ImportTab.ConfirmingRemover} rather than a {@code LocalPlayer}. Same
 * concession {@code ShopTabTest} makes for {@code sellFromInventory}, and for
 * the same reason: a {@code ScannedStack} is a record over an int and a DTO,
 * but a player needs a running game.
 *
 * <p>Issues #76/#78 made {@code importSelected} asynchronous in production —
 * it now waits on a background-scheduled removal confirmation before calling
 * the vault for each stack — and {@link FakeConfirmingRemover} below answers
 * its confirmation callback synchronously, the same instant it is asked, so a
 * test never has to fake that half of the chain. Issue #66 then moved the
 * vault-mint call itself off whatever thread that confirmation callback lands
 * on (the render thread, in production) and onto a third executor — so unlike
 * before, a synchronous {@link FakeConfirmingRemover} is no longer enough on
 * its own to make {@code tab.importSelected(...)} finish by the time it
 * returns. {@code tab} is built with {@link ManualExecutor} fakes standing in
 * for {@code renderThreadExecutor} and the new mint executor — the real ones
 * are {@code Minecraft.getInstance().execute(...)} and a real background
 * thread, neither of which a unit test can step through, the same reason
 * {@code ShopTabTest} takes its own multi-arg constructor — and
 * {@link #drainImport()} pumps both until a run genuinely finishes. {@link
 * #importSelected} below is the small helper that drains and captures the
 * result {@code onComplete} now reports instead of a synchronous return
 * value; {@link #importSelectedAndDrain} is its void-returning counterpart
 * for the handful of tests that call {@code tab.importSelected(...)} directly
 * and inspect the tab's own state afterward rather than the result.
 */
class ImportTabTest {
    private static final String IMPORT_PATH = "/api/players/me/items/import";
    private static final String PREVIEW_PATH = IMPORT_PATH + "/preview";
    private static final String COAL = "minecraft:coal";
    private static final String SWORD = "minecraft:diamond_sword";
    private static final String DIRT = "minecraft:dirt";

    private HttpServer server;
    private VaultApiClient client;
    private ImportTab tab;
    private ManualExecutor mint;
    private ManualExecutor renderThread;

    /** {@code Button.builder(...)} needs the game's registries populated, nothing more. */
    @BeforeAll
    static void bootstrapGameRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() throws IOException {
        // B3: importRunInFlight and currentSendButton are now static (see
        // their own javadoc) so a fresh ImportTab's guard can see a run
        // dispatched by a DIFFERENT, superseded instance -- matching
        // ShopTab.inFlight/tradeButtons' own cross-instance survival. Reset
        // here for the same reason ShopTabTest resets ShopTab's analogous
        // static state in its own @BeforeEach: this class only ever runs one
        // ImportTab lineage in production, but a test suite constructing a
        // fresh instance per method would otherwise see one test's in-flight
        // run or button leak into the next.
        CheckoutTab.resetSharedStateForTests();
        ImportTab.resetSharedStateForTests();
        ShopTab.resetSharedStateForTests();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        client = new VaultApiClient("http://localhost:" + server.getAddress().getPort(), "test-token");
        mint = new ManualExecutor();
        renderThread = new ManualExecutor();
        tab = new ImportTab(InventoryScanner.PRODUCTION_DELAY_SCHEDULER, renderThread, mint);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    /**
     * An {@link Executor} that runs nothing until told to — {@code
     * ShopTabTest}'s {@code ManualExecutor}, reproduced here rather than
     * shared, matching this codebase's existing preference for local test
     * doubles over a shared test-utility module (see {@link
     * FakeConfirmingRemover}'s own javadoc for the same convention already in
     * use in this file). Standing in for both {@link ImportTab}'s
     * render-thread executor and its issue-#66 mint executor lets a test
     * observe the window between "removal confirmed" and "vault answered",
     * which is precisely the window the pre-#66 code did not have.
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

    /**
     * Drains {@link #mint} and {@link #renderThread} alternately until both
     * are empty. {@code dispatchImportStack} dispatches its next stack only
     * from inside the render-thread continuation that just reconciled the
     * previous one's mint call (see its own javadoc), so at every point in
     * this loop at most one of the two queues has anything pending — this is
     * itself a check of that property, not just a way to finish the run.
     * Mirrors {@code ShopTabTest}'s {@code drainInventorySell} for the
     * structurally identical shape.
     */
    private void drainImport() {
        while (mint.pendingCount() > 0 || renderThread.pendingCount() > 0) {
            if (mint.pendingCount() > 0) {
                mint.runNext();
            } else {
                renderThread.runNext();
            }
        }
    }

    /**
     * {@code tab.importSelected(...)}, drained to completion — the
     * void-returning counterpart to {@link #importSelected} for tests that
     * inspect the tab's own state ({@link #importRequests}, {@code
     * tab.statusMessage()}, a button's {@code active} flag) afterward rather
     * than the result {@code onComplete} reports.
     */
    private void importSelectedAndDrain(VaultApiClient targetClient, ImportTab.ConfirmingRemover remover) {
        tab.importSelected(targetClient, remover);
        drainImport();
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
    private final List<String> previewRequests = new CopyOnWriteArrayList<>();

    /**
     * Stands in for {@code POST /api/players/me/items/import}, answering each
     * single-item batch with whatever {@code statusFor} picks from the body. A
     * per-request decision is the point: one run has to be able to import some
     * stacks and have others refused, which is the case the removal logic can
     * actually get wrong.
     */
    private void importServer(Function<String, Integer> statusFor) {
        previewServer(itemId -> true);
        importOnlyServer(statusFor);
    }

    /**
     * Stands in for {@code POST /api/players/me/items/import/preview} (issue
     * #118), answering one verdict per item in request order.
     */
    private void previewServer(Predicate<String> accepts) {
        server.createContext(PREVIEW_PATH, exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            previewRequests.add(body);
            Matcher ids = Pattern.compile("\"nativeItemId\":\"([^\"]+)\"").matcher(body);
            List<String> results = new ArrayList<>();
            while (ids.find()) {
                String itemId = ids.group(1);
                boolean accepted = accepts.test(itemId);
                results.add("{\"index\":" + results.size() + ",\"nativeItemId\":\"" + itemId
                    + "\",\"accepted\":" + accepted
                    + (accepted ? "" : ",\"reason\":\"unsupported item\"") + "}");
            }
            byte[] bytes = ("{\"results\":[" + String.join(",", results) + "]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
    }

    private void importOnlyServer(Function<String, Integer> statusFor) {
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
        previewServer(accepted::contains);
        importOnlyServer(body -> accepted.stream().anyMatch(body::contains) ? 200 : 422);
    }

    /**
     * Stands in for {@link InventoryScanner#removeImportedStackAndConfirm}
     * without a live player: records every slot a removal was attempted for,
     * synchronously answers the confirmation callback, and separately
     * records the slots that actually confirmed — {@code confirmedSlots} is
     * the direct replacement for the pre-#76/#78 {@code RemovedSlots.slots}
     * this fixture used to be, since a stack import's HTTP call only ever
     * follows a confirmed removal.
     */
    private static final class FakeConfirmingRemover implements ImportTab.ConfirmingRemover {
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
     * The race-fix Finding 1 counterpart to {@link FakeConfirmingRemover}:
     * this one never answers its own confirmation callback until the test
     * explicitly releases it. A real {@link InventoryScanner#removeImportedStackAndConfirm}
     * is genuinely still pending for up to ~1.75s (250+500+1000ms across 3
     * retry attempts) while its background read-back runs — exactly the
     * window {@code sdd/issues-76-78-race-fix-brief.md}'s Finding 1 describes
     * a rebuild being able to land inside. {@link FakeConfirmingRemover}
     * always answers inline, which is exactly why that race was not covered
     * before: there was never a window in which a second run could even be
     * attempted while the first was still "in flight".
     *
     * <p>{@code pendingCallbacks} is a list, not a map keyed by slot: two
     * independent chains racing over the <em>same</em> slot — the actual
     * failure shape this is for — must each get their own held callback
     * rather than the second silently clobbering the first's.
     */
    private static final class HoldingConfirmingRemover implements ImportTab.ConfirmingRemover {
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

    /**
     * Runs {@code tab.importSelected} to completion — draining {@link #mint}
     * and {@link #renderThread} via {@link #drainImport()} — and returns the
     * result the completion callback received: the replacement for the
     * synchronous return value {@code importSelected} used to hand back
     * directly, before issues #76/#78 gave it a removal-confirmation step to
     * wait on and issue #66 gave it a mint-dispatch step on top of that.
     */
    private ImportTab.ImportRunResult importSelected(VaultApiClient targetClient, ImportTab.ConfirmingRemover remover) {
        AtomicReference<ImportTab.ImportRunResult> result = new AtomicReference<>();
        tab.importSelected(targetClient, remover, result::set);
        drainImport();
        return result.get();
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
    void aStackCarryingDataIsNeverSelected() {
        InventoryScanner.ScannedStack named = new InventoryScanner.ScannedStack(
            4, stack(4, SWORD, 1).item(), "custom name");

        tab.layout(List.of(stack(0, COAL, 64), named), 10);
        assertFalse(tab.isSelected(4));

        tab.setAllSelected(true);
        assertFalse(tab.isSelected(4));
        assertEquals(1, tab.selectedCount());
        assertTrue(ImportTab.rowLabel(named).endsWith("(kept: custom name would be lost)"), ImportTab.rowLabel(named));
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
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 64), stack(4, SWORD, 1), stack(9, DIRT, 32)), 10);

        tab.setSelected(4, false);
        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(2, importRequests.size(), "the deselected stack must never reach the vault");
        assertTrue(importRequests.stream().noneMatch(b -> b.contains(SWORD)), importRequests.toString());
        assertEquals(List.of(0, 9), removed.confirmedSlots, "only the sent-and-confirmed slots may be emptied");
        assertEquals(2, result.importedCount());
        assertEquals(0, result.rejectedCount());
        assertNull(result.abortReason());
    }

    /** One request per stack, never one batch — the invariant the whole tab is built around. */
    @Test
    void eachSelectedStackIsSentAsItsOwnSingleItemBatch() {
        importServer(body -> 200);
        tab.layout(List.of(stack(0, COAL, 64), stack(1, COAL, 64), stack(2, COAL, 64)), 10);

        importSelectedAndDrain(client, new FakeConfirmingRemover());

        assertEquals(3, importRequests.size(), "three stacks must be three requests, not one batch");
        for (String body : importRequests) {
            assertEquals(1, body.split("nativeItemId", -1).length - 1,
                "each request must carry exactly one item: " + body);
        }
    }

    /**
     * Before issues #76/#78, a vault-side rejection was an ordinary outcome
     * that never ended the run — safe, because the stack had not been
     * touched yet (the old order minted first, removed second). A
     * <em>vault-side</em> rejection no longer gets that treatment — see
     * {@link #aVaultRejectionAfterAConfirmedRemovalIsReportedAsALossAndStopsTheRun}
     * for that property pinned directly, since removal now happens, and is
     * confirmed, before the vault is ever asked. What still <em>is</em> safe
     * to skip past is a stack whose removal could not even be confirmed:
     * nothing was sent to the vault for it, so there is nothing to have
     * lost, and the run carries on to the rest of the selection exactly as a
     * vault rejection used to let it — just via a different mechanism than
     * before the fix.
     */
    @Test
    void anUnconfirmedStackIsSkippedAndTheRunStillImportsTheRest() {
        importServer(body -> 200);
        FakeConfirmingRemover removed = new FakeConfirmingRemover(Set.of(0));
        tab.layout(List.of(stack(0, SWORD, 1), stack(1, COAL, 5), stack(2, COAL, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(2, importRequests.size(), "slot 0's removal was never confirmed, so the vault must never see it");
        assertTrue(importRequests.stream().noneMatch(b -> b.contains(SWORD)), importRequests.toString());
        assertEquals(List.of(1, 2), removed.confirmedSlots, "slots 1 and 2 were removed and imported normally");
        assertEquals(2, result.importedCount());
        assertEquals(1, result.rejectedCount(), "the unconfirmed slot 0 counts alongside an ordinary rejection");
        assertNull(result.abortReason(), "an unconfirmed removal is a skip, not an abort");
    }

    /**
     * Issues #76/#78's actual fix, pinned directly: a removal that cannot be
     * confirmed must never be minted into the vault, and must be reported
     * distinctly from an ordinary vault-side rejection so a player (or a
     * report) can tell "the vault said no" apart from "we couldn't even tell
     * whether the item left your inventory".
     */
    @Test
    void aFailedRemovalConfirmationNeverCallsTheVaultAndSaysSo() {
        importServer(body -> 200);
        FakeConfirmingRemover removed = new FakeConfirmingRemover(Set.of(0));
        tab.layout(List.of(stack(0, COAL, 5), stack(1, DIRT, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(1, importRequests.size(), "the unconfirmed stack must never reach the vault");
        assertTrue(importRequests.stream().noneMatch(b -> b.contains(COAL)), importRequests.toString());
        assertEquals(List.of(0, 1), removed.attemptedSlots, "the removal must still have been attempted");
        assertEquals(List.of(1), removed.confirmedSlots, "only the confirmed slot may be treated as removed");
        assertEquals(1, result.importedCount());
        assertEquals(1, result.rejectedCount());
        assertNull(result.abortReason(), "an unconfirmed removal is skipped, not an abort");
        assertTrue(
            tab.statusMessage().contains("could not confirm the item left your inventory"),
            tab.statusMessage());
        assertTrue(tab.statusMessage().contains("nothing was sent to the vault"), tab.statusMessage());
    }

    /** A stack that may be gone after all is not described as still in the inventory. */
    @Test
    void anUnclearRemovalIsReportedByItsNoteAndNeverImported() {
        importServer(body -> 200);
        tab.layout(List.of(stack(0, COAL, 5), stack(1, DIRT, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, new ImportTab.ConfirmingRemover() {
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
        });

        assertTrue(importRequests.stream().noneMatch(b -> b.contains(COAL)), importRequests.toString());
        assertEquals(1, result.importedCount());
        assertTrue(tab.statusMessage().contains("the vault is holding it"), tab.statusMessage());
        assertFalse(tab.statusMessage().contains("nothing was sent"), tab.statusMessage());
    }

    /**
     * Issue #118: a stack the preview refuses is never removed, and the rest of
     * the selection still imports.
     */
    @Test
    void aStackThePreviewRefusesStaysInTheInventory() {
        importServerAccepting(DIRT);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5), stack(1, DIRT, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(1, previewRequests.size(), "one preview for the whole selection");
        assertEquals(List.of(1), removed.attemptedSlots, "a refused stack must never be removed");
        assertEquals(1, importRequests.size());
        assertEquals(1, result.importedCount());
        assertEquals(1, result.rejectedCount());
        assertNull(result.abortReason());
        assertTrue(tab.statusMessage().contains("kept in your inventory"), tab.statusMessage());
    }

    /** A vault without the preview route (or that fails it) must cost the player nothing. */
    @Test
    void aVaultWithoutThePreviewRouteRemovesNothing() {
        server.createContext(IMPORT_PATH, exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(List.of(), removed.attemptedSlots);
        assertNotEquals(null, result.abortReason());
        assertTrue(result.abortReason().contains("nothing was removed"), result.abortReason());
    }

    /**
     * The preview is not a reservation. If the real import refuses a stack the
     * preview accepted, that stack is already gone, so the run stops rather
     * than trust the rest of the preview.
     */
    @Test
    void aVaultRejectionAfterAConfirmedRemovalIsReportedAsALossAndStopsTheRun() {
        importServer(body -> body.contains(COAL) ? 422 : 200);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5), stack(1, DIRT, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(List.of(0), removed.attemptedSlots, "nothing after the loss may be removed");
        assertEquals(1, importRequests.size());
        assertEquals(0, result.importedCount());
        assertEquals(1, result.rejectedCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(tab.statusMessage().contains("may be lost"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains(COAL + " x5"), "the player must be told which item: " + tab.statusMessage());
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
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5), stack(1, SWORD, 1), stack(2, COAL, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(2, importRequests.size(), "the run must stop at the failure, not carry on to slot 2");
        assertEquals(List.of(0, 1), removed.confirmedSlots,
            "slot 1's removal was confirmed before the vault call failed — it is a loss, not a survivor");
        assertEquals(1, result.importedCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(tab.statusMessage().contains("Stopped early"), tab.statusMessage());
    }

    /** A crash after the vault call must not bring the stack back, so the save comes first. */
    @Test
    void theWorldIsSavedBeforeEachVaultCall() {
        importServer(body -> 200);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        removed.vaultRequests = importRequests;
        tab.layout(List.of(stack(0, COAL, 5), stack(1, DIRT, 5)), 10);

        importSelected(client, removed);

        assertEquals(List.of(0, 1), removed.requestsAtSave);
        assertEquals(2, importRequests.size());
    }

    /** The removed stack is credited anyway, since it is gone, but no further stack is put at risk. */
    @Test
    void aFailedWorldSaveStopsTheRunAfterTheCurrentStack() {
        importServer(body -> 200);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        removed.saveSucceeds = false;
        tab.layout(List.of(stack(0, COAL, 5), stack(1, DIRT, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(List.of(0), removed.attemptedSlots);
        assertEquals(1, result.importedCount());
        assertTrue(tab.statusMessage().contains("could not be saved"), tab.statusMessage());
    }

    /** The stack already removed is still imported, and nothing after it is touched. */
    @Test
    void leavingTheWorldStopsTheRun() {
        importServer(body -> 200);
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        removed.leavesAfter = 1;
        tab.layout(List.of(stack(0, COAL, 5), stack(1, DIRT, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(client, removed);

        assertEquals(List.of(0), removed.attemptedSlots);
        assertEquals(1, result.importedCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(result.abortReason().contains("left the world"), result.abortReason());
    }

    /** An unreachable vault is found by the preview, before anything is removed. */
    @Test
    void anUnreachableVaultRemovesNothing() throws IOException {
        FakeConfirmingRemover removed = new FakeConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5), stack(1, COAL, 5)), 10);

        ImportTab.ImportRunResult result = importSelected(unreachableClient(), removed);

        assertEquals(List.of(), removed.attemptedSlots);
        assertEquals(0, result.importedCount());
        assertNotEquals(null, result.abortReason());
        assertTrue(result.abortReason().contains("nothing was removed"), result.abortReason());
    }

    /**
     * Carried forward from the all-or-nothing version, and the reason it is
     * carried forward is unchanged: even a <em>confirmed</em> removal only
     * tells this mod the slot was empty a moment ago, not that a second
     * concurrent run against the same (already re-scanned) slots would be
     * safe — the lock exists so a second press cannot start a second run
     * over the same selection at all.
     */
    @Test
    void aRunThatImportedSomethingLocksTheSendButton() {
        importServer(body -> 200);
        Button button = sendButton();
        tab.layout(List.of(stack(0, COAL, 5)), 10);
        tab.useSendButtonForTests(button);

        importSelectedAndDrain(client, new FakeConfirmingRemover());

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

        ImportTab.ImportRunResult result = importSelected(client, new FakeConfirmingRemover());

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

        importSelectedAndDrain(client, new FakeConfirmingRemover());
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
        ImportTab.ImportRunResult result = importSelected(client, new FakeConfirmingRemover());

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

        ImportTab.ImportRunResult result = importSelected(client, new FakeConfirmingRemover());

        assertEquals(0, importRequests.size());
        assertEquals(0, result.importedCount());
        assertFalse(tab.statusMessage().isEmpty());
    }

    // ------------------------------------------------------------------
    // Race-fix Finding 1 (sdd/issues-76-78-race-fix-brief.md): a rebuild
    // mid-run must not let a second run start while the first is still
    // genuinely pending. ImportTab.layout() used to reset importRunInFlight
    // unconditionally on every rebuild -- including VaultScreen.switchTo
    // re-selecting this already-active tab, which discards and rebuilds on
    // this SAME live instance -- so a run still waiting on a background
    // read-back could be re-armed and started a second time over the same
    // physical slots. Both chains' removals would then target the same slot,
    // and once the (idempotent) removal landed, both confirmations could
    // succeed and both mint into the vault.
    // ------------------------------------------------------------------

    /**
     * Reproduces the race directly, per the brief's own prescription: start a
     * run with a remover that does not answer synchronously (genuinely still
     * pending), simulate the mid-run rebuild via a second {@code layout()}
     * call, attempt a second run, and confirm it is refused outright — then
     * release the first run's held confirmation and confirm only one vault
     * call ever happens for the slot.
     */
    @Test
    void aRebuildMidRunDoesNotLetASecondRunStartWhileTheFirstIsStillPending() {
        importServer(body -> 200);
        HoldingConfirmingRemover remover = new HoldingConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5)), 10);

        // Start the first run. HoldingConfirmingRemover never answers on its
        // own, so this leaves the chain genuinely pending -- the real
        // ~250ms-1.75s window a background read-back retry occupies, not a
        // FakeConfirmingRemover's inline round trip.
        tab.importSelected(client, remover);
        drainImport(); // the preview, which precedes any removal
        assertEquals(List.of(0), remover.attemptedSlots, "the first run's removal must have been attempted");

        // Simulate the rebuild VaultScreen.switchTo triggers when the player
        // switches away from Import and back to it on the SAME instance,
        // mid-run -- layout() is exactly what build() calls, and it re-ticks
        // everything by default (see the class javadoc), so the same slot is
        // selected again without the test having to fake that separately.
        tab.layout(List.of(stack(0, COAL, 5)), 10);

        // Attempt a second run over the freshly-reselected stack.
        tab.importSelected(client, remover);

        assertEquals(List.of(0), remover.attemptedSlots,
            "a second run must be refused outright while the first is still pending -- its removal must "
                + "never even be attempted a second time");

        // Now let the one (and only) genuinely-dispatched run's held
        // confirmation land. The confirmed callback itself runs inline (it is
        // just invoking the captured Consumer directly), but issue #66 means
        // the mint call it triggers is now queued on mint rather than made
        // right here, so the run has to be drained to actually reach the
        // vault and finish.
        remover.releaseAll(true);
        drainImport();

        assertEquals(1, importRequests.size(),
            "only one vault call may ever happen for this slot once the pending run's confirmation lands");
    }

    /**
     * The recovery half of the same fix: {@code importRunInFlight} must not
     * get stuck true forever just because the run that clears it happened to
     * be superseded by a rebuild before it finished — {@code
     * finishImportRun} clears it unconditionally precisely so this cannot
     * happen (see its own javadoc). The button stays disabled while the
     * pending (stale-generation) run is genuinely still running, and once it
     * finishes, a further rebuild's own, fresh run is free to dispatch and
     * complete normally — proving the flag was actually released rather than
     * left stuck.
     */
    @Test
    void importRunInFlightRecoversOnceTheStaleRunActuallyFinishes() {
        importServer(body -> 200);
        HoldingConfirmingRemover remover = new HoldingConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5)), 10);

        tab.importSelected(client, remover);
        drainImport(); // the preview, which precedes any removal
        // Rebuild mid-run -- this run's generation is now stale.
        tab.layout(List.of(stack(0, COAL, 5)), 10);
        // Refused while the pending (stale) run is still outstanding.
        tab.importSelected(client, remover);
        assertEquals(1, remover.attemptedSlots.size(), "the second attempt must not have dispatched anything");

        // Let the pending run finish. Drained for the same reason as the
        // sibling test above: the confirmed callback runs inline, but the
        // mint call it now triggers (issue #66) is queued rather than made
        // inline, so finishImportRun (and importRunInFlight's clear) will
        // not actually run until the run is drained.
        remover.releaseAll(true);
        drainImport();

        // A further rebuild -- a fresh, non-stale scan and selection, as a
        // real rebuild taken after the run actually finished would produce --
        // proves importRunInFlight was actually cleared rather than left
        // stuck true: a fresh run over a different stack dispatches and
        // completes normally.
        tab.layout(List.of(stack(1, DIRT, 5)), 10);
        ImportTab.ImportRunResult result = importSelected(client, new FakeConfirmingRemover());
        assertEquals(1, result.importedCount(), "importRunInFlight must not be stuck true forever once the "
            + "pending run genuinely finishes");
    }

    // ------------------------------------------------------------------
    // B3: importRunInFlight/currentSendButton are now static, closing the
    // gap the two tests above never covered -- both call layout() twice on
    // the SAME tab instance, standing in for a same-instance rebuild
    // (VaultScreen.switchTo re-selecting an already-active tab), never for a
    // full screen close/reopen, which VaultScreen's constructor answers with
    // a genuinely NEW ImportTab instance. Mirrors ShopTabTest's own
    // secondInstanceSeesAnInFlightTradeStartedByAnEarlierInstance and
    // secondInstanceCannotStartASellFromInventoryRunWhileAnEarlierOneIsInFlight
    // for the identical shape.
    // ------------------------------------------------------------------

    /**
     * The bug this fix closes: before {@code importRunInFlight} was made
     * static, a brand-new {@code ImportTab} — standing in for a screen
     * close/reopen mid-run — had its own fresh, {@code false}
     * {@code importRunInFlight} and knew nothing about a different
     * instance's still-outstanding run, so its own fresh scan (which can
     * still show a stack whose removal has not visibly landed yet — see the
     * class javadoc's "Where the selection lives" section) let a second
     * "Send Selected" press dispatch a second, independent
     * {@code removeAndConfirm}/mint chain for the same physical item. Since
     * the removal command is idempotent, both chains' read-backs could
     * report confirmed and both mint into the vault. Uses
     * {@link HoldingConfirmingRemover} — which never answers its own
     * confirmation callback — so this proves the refusal by construction
     * (the first instance's removal is provably still unconfirmed when the
     * second instance attempts its own) rather than by a timing coincidence
     * that would have passed even with no guard at all.
     */
    @Test
    void aFreshInstanceCannotStartASendWhileAnEarlierInstancesRunIsStillPending() {
        importServer(body -> 200);
        HoldingConfirmingRemover remover = new HoldingConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5)), 10);
        Button firstButton = sendButton();
        tab.useSendButtonForTests(firstButton);

        // The first (original) instance's run: genuinely pending, not a
        // synchronous round trip.
        tab.importSelected(client, remover);
        drainImport(); // the preview, which precedes any removal
        assertEquals(List.of(0), remover.attemptedSlots, "the first instance's removal must have been attempted");
        assertFalse(firstButton.active, "the button must be disabled the instant dispatch starts");

        // A genuinely different ImportTab instance -- its own fresh fields,
        // its own executors -- primed against the exact same scan, exactly
        // what a full screen close/reopen hands the player while the
        // original instance's run is still outstanding. Its own fresh scan
        // still shows the same stack, per the failure scenario above.
        ImportTab reopened = new ImportTab(
            InventoryScanner.PRODUCTION_DELAY_SCHEDULER, new ManualExecutor(), new ManualExecutor());
        reopened.layout(List.of(stack(0, COAL, 5)), 10);
        Button secondButton = sendButton();
        reopened.useSendButtonForTests(secondButton);

        assertFalse(secondButton.active,
            "a fresh ImportTab's own button must come back disabled while a different instance's run is "
                + "still outstanding");

        reopened.importSelected(client, remover);

        assertEquals(List.of(0), remover.attemptedSlots,
            "a fresh ImportTab must be refused before it ever attempts a second removeAndConfirm for a slot "
                + "an earlier, different instance's still-pending run already attempted");

        // Only now does the ORIGINAL instance's run settle -- it must
        // complete normally, and the vault must see exactly one call for
        // this slot, never two.
        remover.releaseAll(true);
        drainImport();

        assertEquals(1, importRequests.size(),
            "only one vault call may ever happen for this slot once the pending run's confirmation lands");
    }

    /**
     * The button-recovery half of the same fix: once a stale, cross-instance
     * run finishes having confirmed nothing (e.g. the player picked the item
     * back up before the read-back landed), the <em>live</em> instance's own
     * button — not the now-superseded original instance's, which is off
     * screen and touching it would be inert — must be re-enabled, routed
     * through the static {@code currentSendButton} reference the way
     * {@code ShopTab.currentInventorySellButton} routes its own analogous
     * cross-instance re-enable. Without this, a fresh instance's button
     * would stay stuck disabled forever once its own build happened to land
     * while a different, now-abandoned instance's run was still pending,
     * since nothing else would ever flip it back on.
     */
    @Test
    void theLiveInstancesButtonIsReEnabledOnceAnEarlierStaleRunFinishesConfirmingNothing() {
        importServer(body -> 200);
        HoldingConfirmingRemover remover = new HoldingConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5)), 10);
        tab.useSendButtonForTests(sendButton());

        tab.importSelected(client, remover);
        drainImport(); // the preview, which precedes any removal

        ImportTab reopened = new ImportTab(
            InventoryScanner.PRODUCTION_DELAY_SCHEDULER, new ManualExecutor(), new ManualExecutor());
        reopened.layout(List.of(stack(0, COAL, 5)), 10);
        Button reopenedButton = sendButton();
        reopened.useSendButtonForTests(reopenedButton);
        assertFalse(reopenedButton.active, "must start disabled -- the first instance's run is still pending");

        // The stale (first instance's) run's removal never actually
        // confirms. dispatchImportStack's "not confirmed" branch recurses
        // synchronously past the end of the (one-item) selection, so
        // finishImportRun runs inline here -- nothing to drain.
        remover.releaseAll(false);

        assertTrue(reopenedButton.active,
            "the live (reopened) instance's own button must be re-enabled once the stale run finishes, even "
                + "though the run that finished belongs to a different, no-longer-displayed instance");
        assertEquals(0, importRequests.size(), "nothing was confirmed removed, so the vault must never have been called");
    }

    /**
     * The conservative counterpart: when the stale, cross-instance run
     * <em>did</em> confirm and mint something, the live instance's button
     * must come back locked, not simply re-enabled — the live instance's own
     * scan was necessarily taken before this confirmation happened (a fresh
     * {@code ImportTab} always re-scans on construction, but construction
     * here precedes the release below), so it cannot know the physical
     * inventory just changed under it. This mirrors {@code sendLocked}'s own
     * "a run that removed stacks leaves the button dead until the next
     * build" reasoning, applied across the instance boundary instead of
     * within one instance's own rebuild.
     */
    @Test
    void theLiveInstancesButtonIsLockedOnceAnEarlierStaleRunFinishesHavingImportedSomething() {
        importServer(body -> 200);
        HoldingConfirmingRemover remover = new HoldingConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5)), 10);
        tab.useSendButtonForTests(sendButton());

        tab.importSelected(client, remover);
        drainImport(); // the preview, which precedes any removal

        ImportTab reopened = new ImportTab(
            InventoryScanner.PRODUCTION_DELAY_SCHEDULER, new ManualExecutor(), new ManualExecutor());
        reopened.layout(List.of(stack(0, COAL, 5)), 10);
        Button reopenedButton = sendButton();
        reopened.useSendButtonForTests(reopenedButton);

        remover.releaseAll(true);
        drainImport();

        assertEquals(1, importRequests.size(), "the stale run's own item must still have reached the vault exactly once");
        assertFalse(reopenedButton.active,
            "the live instance's button must come back locked, not re-enabled, once a stale run actually "
                + "confirmed and minted something it could not have known about");
        assertNotEquals("Send Selected (1)", reopenedButton.getMessage().getString(),
            "and the label must say why it is dead, matching aRunThatImportedSomethingLocksTheSendButton's "
                + "same-instance convention");
    }

    /**
     * Important #1 (review of the original B3 fix): a stale, cross-instance
     * lock must survive the live instance's own next ordinary interaction,
     * not just persist until the next line of test code. Before this fix,
     * {@code finishImportRun}'s cross-instance branch set only the {@link
     * Button}'s own {@code active} flag — nothing the live instance's {@code
     * refreshSendButton()} itself consults. Since a checkbox click ({@link
     * ImportTab#setSelected}) calls exactly that method, and the live
     * instance's own {@code sendLocked} was never touched by the stale
     * run's completion, a single tick anywhere re-armed the "locked" button
     * as "Send Selected (1)" — and a press then sent {@code
     * removeAndConfirm} against a slot the stale run had already emptied,
     * which (an already-empty slot confirms on the very first read-back)
     * minted the same physical item a second time. Not a rebuild-shaped gap
     * like the ones {@code sendLocked} itself already covers — reachable by
     * the single most ordinary next action on the tab.
     */
    @Test
    void aStaleRunsLockSurvivesTheLiveInstancesNextCheckboxClick() {
        importServer(body -> 200);
        HoldingConfirmingRemover remover = new HoldingConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5)), 10);
        tab.useSendButtonForTests(sendButton());

        tab.importSelected(client, remover);
        drainImport(); // the preview, which precedes any removal

        ImportTab reopened = new ImportTab(
            InventoryScanner.PRODUCTION_DELAY_SCHEDULER, new ManualExecutor(), new ManualExecutor());
        reopened.layout(List.of(stack(0, COAL, 5)), 10);
        Button reopenedButton = sendButton();
        reopened.useSendButtonForTests(reopenedButton);

        remover.releaseAll(true);
        drainImport();
        assertFalse(reopenedButton.active, "sanity check: the live button must be locked before this test's own click");

        // The single most ordinary next action on a live tab: tick (or
        // untick and re-tick) a checkbox. Must not resurrect a lock a
        // different instance's stale run just placed.
        reopened.setSelected(0, false);
        reopened.setSelected(0, true);

        assertFalse(reopenedButton.active,
            "an ordinary checkbox click must not re-arm a button a stale, cross-instance run just locked -- "
                + "doing so lets the very next Send Selected press re-mint an already-imported item");
        assertNotEquals("Send Selected (1)", reopenedButton.getMessage().getString(),
            "the label must still say why it is dead, not silently revert to the ordinary count label");
    }

    /** Same property as {@link #aStaleRunsLockSurvivesTheLiveInstancesNextCheckboxClick} for the other {@code refreshSendButton()} call site. */
    @Test
    void aStaleRunsLockSurvivesTheLiveInstancesNextSelectAll() {
        importServer(body -> 200);
        HoldingConfirmingRemover remover = new HoldingConfirmingRemover();
        tab.layout(List.of(stack(0, COAL, 5)), 10);
        tab.useSendButtonForTests(sendButton());

        tab.importSelected(client, remover);
        drainImport(); // the preview, which precedes any removal

        ImportTab reopened = new ImportTab(
            InventoryScanner.PRODUCTION_DELAY_SCHEDULER, new ManualExecutor(), new ManualExecutor());
        reopened.layout(List.of(stack(0, COAL, 5)), 10);
        Button reopenedButton = sendButton();
        reopened.useSendButtonForTests(reopenedButton);

        remover.releaseAll(true);
        drainImport();
        assertFalse(reopenedButton.active, "sanity check: the live button must be locked before this test's own click");

        reopened.setAllSelected(true);

        assertFalse(reopenedButton.active,
            "Select All must not re-arm a button a stale, cross-instance run just locked");
    }

    // ------------------------------------------------------------------
    // Issue #66: the mint call itself must not block the render thread.
    // Every test above this point uses ManualExecutor for both mint and
    // renderThread -- a fake queue driven by hand from the test thread via
    // runNext()/drainImport(). That is exactly right for pinning down
    // *ordering* (what queues behind what, confirmation before mint before
    // reconciliation), the same way ShopTabTest's ManualExecutor-based tests
    // do -- but by construction it cannot show a caller returning while a
    // *genuinely outstanding* HTTP call is still in flight, because nothing
    // on a ManualExecutor runs except when the test thread asks it to.
    // Proving that needs a real, single-threaded mint executor -- production's
    // exact shape -- and a real HTTP call deliberately held open, the same
    // method ShopTabTest's issue-#81 tests use for TRADE_EXECUTOR's width.
    // ------------------------------------------------------------------

    /**
     * A {@link Queue}-backed {@link Executor} safe for concurrent {@code
     * execute()} calls from a real background thread, unlike {@link
     * ManualExecutor}'s plain {@code ArrayDeque} — needed only here, because
     * this is the one test where a real {@code mintExecutor} thread (not the
     * test thread) calls {@code renderThreadExecutor.execute(...)}. Mirrors
     * {@code ShopTabTest.ConcurrentManualExecutor} for the identical reason.
     */
    private static final class ConcurrentManualExecutor implements Executor {
        private final Queue<Runnable> pending = new ConcurrentLinkedQueue<>();

        @Override
        public void execute(Runnable task) {
            pending.add(task);
        }

        int pendingCount() {
            return pending.size();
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
     * The actual proof issue #66 asks for: with the fix, dispatching the mint
     * call returns control to the caller immediately, using a real {@code
     * Executors.newSingleThreadExecutor(...)} — the exact shape production's
     * {@code MINT_EXECUTOR} is — rather than a {@link ManualExecutor}, against
     * a real {@link HttpServer} handler that deliberately blocks on a {@link
     * CountDownLatch} before answering.
     *
     * <p>Unlike {@code ShopTabTest}'s issue-#81 tests, this does not need to
     * show two independent calls running <em>at once</em> — {@code
     * ImportTab}'s mint calls are inherently sequential by construction (see
     * {@code mintExecutor}'s own javadoc: {@code dispatchImportStack}'s chain
     * only ever reaches {@code index + 1} once the current stack's whole
     * cycle has completed, and {@code importRunInFlight} allows only one run
     * across the whole tab), so there is no second, independent request for a
     * wider pool to help with. What matters here is only that the <em>one</em>
     * outstanding mint call does not hold up the thread that dispatched it.
     *
     * <p>This would fail against the pre-#66 code, and not with a clean
     * assertion failure: {@code client.importItems(...)} used to run inline,
     * synchronously, inside the confirmation callback — which {@link
     * FakeConfirmingRemover} invokes on whatever thread calls {@code
     * removeAndConfirm}, i.e. this test's own thread. {@code releaseMint} is
     * deliberately not counted down until <em>after</em> this test has
     * already asserted the call below returned and inspected {@code
     * realRenderThread}'s state, so against the old code the call to {@code
     * realTab.importSelected(...)} itself would still be blocked inside the
     * held-open HTTP request at that point — the test would hang rather than
     * fail, which is exactly the "whole game freezes" bug this issue reports,
     * reproduced at the unit-test level.
     */
    @Test
    void theMintCallDoesNotBlockTheCallerWhileTheHttpRequestIsOutstanding() throws Exception {
        CountDownLatch mintStarted = new CountDownLatch(1);
        CountDownLatch releaseMint = new CountDownLatch(1);
        previewServer(itemId -> true);
        server.createContext(IMPORT_PATH, exchange -> {
            mintStarted.countDown();
            try {
                releaseMint.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] payload = "{\"imported\":[{\"id\":\"vault-1\",\"quantity\":1}],\"rejected\":[]}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });

        ExecutorService realMintExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-mmocpg-import-mint");
            t.setDaemon(true);
            return t;
        });
        ConcurrentManualExecutor realRenderThread = new ConcurrentManualExecutor();
        ImportTab realTab = new ImportTab(InventoryScanner.PRODUCTION_DELAY_SCHEDULER, realRenderThread, realMintExecutor);
        realTab.layout(List.of(stack(0, COAL, 5)), 10);

        try {
            // With the fix, this returns as soon as the mint call is handed
            // to realMintExecutor -- it does not wait for the (deliberately
            // held open) HTTP response. See this method's javadoc for what
            // happens here against the old, unfixed code instead.
            realTab.importSelected(client, new FakeConfirmingRemover());
            realRenderThread.awaitAndRunNext(5); // the preview, which removes and then queues the mint

            assertTrue(mintStarted.await(5, TimeUnit.SECONDS),
                "sanity: the mint call must actually have reached the vault for this test to prove anything");
            assertEquals(0, realRenderThread.pendingCount(),
                "the render-thread stand-in must have nothing queued yet -- the mint call is still genuinely "
                    + "outstanding and its completion has not been marshalled back");

            releaseMint.countDown();
            realRenderThread.awaitAndRunNext(5);

            assertEquals("Imported 1, rejected 0.", realTab.statusMessage(),
                "the run must still complete correctly once the held-open call is released");
        } finally {
            realMintExecutor.shutdownNow();
        }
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

        importSelectedAndDrain(client, new FakeConfirmingRemover());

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

    @Test
    void onAServerThatDoesTheVaultWorkNothingIsRemovedOrSent() {
        importServer(id -> 200);
        tab.layout(stacks(2), 5);
        FakeConfirmingRemover remover = new FakeConfirmingRemover();
        try (ServerMode server = ServerMode.enter()) {
            importSelectedAndDrain(client, remover);
        }
        assertEquals(List.of(), remover.confirmedSlots);
        assertEquals(List.of(), previewRequests);
        assertEquals(List.of(), importRequests);
    }
}
