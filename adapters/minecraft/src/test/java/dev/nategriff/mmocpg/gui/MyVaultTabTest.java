package dev.nategriff.mmocpg.gui;

import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.SharedConstants;
import net.minecraft.client.StringSplitter;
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
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What issue #24 gave the My Vault tab: rows that name the item rather than its
 * shape, and the tab's first widget — {@link TierHelp}'s button — to say what
 * the {@code T<n>} beside each of them means. Plus, since issue #46's second
 * pass, that {@link MyVaultTab#build} no longer blocks the render thread on
 * the item fetch — see {@link MyVaultTab#fetchItems}'s javadoc.
 *
 * <p>The row/layout assertions below still need no {@code HttpServer} or
 * {@code VaultScreen} (the latter needs a running game, which this suite
 * cannot start). The fetch-dispatch tests do need a fake vault, the same
 * {@link HttpServer}-backed setup {@code ShopTabTest} uses for its trades,
 * driven through {@link MyVaultTab#fetchItems} — the package-private seam
 * that lets a test bypass {@link MyVaultTab#build}'s {@code VaultScreen}
 * requirement, mirroring {@code ShopTab.sell}/{@code ShopTab.buy}. What
 * <em>is</em> substituted is the two executors, via {@link MyVaultTab}'s
 * package-private constructor: the real ones are a background thread and
 * {@code Minecraft.getInstance().execute}, neither of which a unit test can
 * step through. {@link ManualExecutor} makes both explicit.
 */
class MyVaultTabTest {
    /** {@code Button.builder(...)} needs the game's registries populated, nothing more. */
    @BeforeAll
    static void bootstrapGameRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // ------------------------------------------------------------------
    // Async item fetch (issue #46, second pass). See ShopTabTest's class
    // javadoc for the reasoning behind faking the executors rather than the
    // vault call itself.
    // ------------------------------------------------------------------

    private HttpServer server;
    private VaultApiClient client;
    private ManualExecutor background;
    private ManualExecutor renderThread;
    private MyVaultTab tab;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        client = new VaultApiClient("http://localhost:" + server.getAddress().getPort(), "test-token");
        background = new ManualExecutor();
        renderThread = new ManualExecutor();
        tab = new MyVaultTab(background, renderThread);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    /** Same shape {@code ShopTabTest.ManualExecutor} uses, duplicated per this codebase's existing per-test-class convention. */
    private static final class ManualExecutor implements Executor {
        private final Queue<Runnable> pending = new ArrayDeque<>();

        @Override
        public void execute(Runnable task) {
            pending.add(task);
        }

        int pendingCount() {
            return pending.size();
        }

        void runNext() {
            Runnable task = pending.poll();
            if (task == null) {
                throw new IllegalStateException("nothing queued");
            }
            task.run();
        }
    }

    private void itemsServer(String... itemsJson) {
        server.createContext("/api/players/me/items", exchange -> {
            byte[] payload = ("[" + String.join(",", itemsJson) + "]").getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
    }

    private AtomicInteger failItemsWith(int status, String body) {
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/api/players/me/items", exchange -> {
            hits.incrementAndGet();
            byte[] payload = body.getBytes();
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        return hits;
    }

    private static String itemJson(String id, String subcategory) {
        return "{\"id\":\"" + id + "\",\"category\":\"Resource\",\"subcategory\":\"" + subcategory
            + "\",\"tier\":1,\"quantity\":1,\"tags\":[],\"vaultState\":\"Stored\"}";
    }

    /**
     * The regression this whole change is for: {@link MyVaultTab#build} used to
     * call {@code getMyItems()} inline, so a slow vault froze the whole game on
     * every tab open. The click/open path must hand back control with the
     * request not yet sent, and show a loading state immediately rather than
     * leaving the previous (or a blank) screen up.
     */
    @Test
    void fetchItemsReturnsBeforeTheVaultIsCalledAndShowsLoadingImmediately() {
        AtomicInteger hits = failItemsWith(500, "should not be reached synchronously");

        tab.fetchItems(client);

        assertEquals(0, hits.get(), "the vault must not have been called on the calling thread");
        assertTrue(tab.loading(), "a loading state must be visible the instant the fetch is dispatched");
        assertEquals(1, background.pendingCount(), "the call must be queued for the fetch executor");
        assertEquals(0, renderThread.pendingCount());
    }

    /** Once both fake executors are drained, the real data replaces the loading state. */
    @Test
    void realDataAppearsOnceTheFetchIsDrained() {
        itemsServer(itemJson("a", "Coal"), itemJson("b", "Iron"));

        tab.fetchItems(client);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.loading());
        assertNull(tab.errorMessage());
        assertEquals(2, tab.items().size());
        assertEquals("a", tab.items().get(0).id());
    }

    /** A rejection reaches the error branch and clears loading, same as the old synchronous catch block did. */
    @Test
    void aFailedFetchReportsTheErrorAndClearsLoading() {
        failItemsWith(500, "vault is unwell");

        tab.fetchItems(client);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.loading());
        assertTrue(tab.items().isEmpty());
        assertTrue(tab.errorMessage().startsWith("Failed to load vault: "), tab.errorMessage());
        assertTrue(tab.errorMessage().contains("500"), tab.errorMessage());
    }

    /** A transport failure — the case that produced the freeze in the first place — reaches the same error branch. */
    @Test
    void anUnreachableVaultReportsAnErrorAndClearsLoading() throws IOException {
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");

        tab.fetchItems(unreachable);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.loading());
        assertTrue(tab.errorMessage().startsWith("Failed to load vault: "), tab.errorMessage());
    }

    /**
     * The rebuild-mid-fetch case the brief calls out: a player who switches
     * away and back to My Vault before the first fetch lands dispatches a
     * second one on the same instance. Whichever answers <em>last</em> must
     * not automatically win — only the most recent {@code fetchItems} call's
     * answer may be applied. Two separate fake vaults stand in for two
     * distinguishably different answers, so a wrong-one-won bug would show up
     * as the first vault's item surviving instead of the second's.
     */
    @Test
    void aStaleFetchThatLandsAfterANewerOneIsDiscarded() throws IOException {
        itemsServer(itemJson("first-build-item", "Coal"));

        HttpServer secondServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        secondServer.setExecutor(null);
        secondServer.createContext("/api/players/me/items", exchange -> {
            byte[] payload = ("[" + itemJson("second-build-item", "Iron") + "]").getBytes();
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
            // against the SAME MyVaultTab instance, exactly as VaultScreen
            // would reuse it across tab switches.
            tab.fetchItems(client);
            tab.fetchItems(secondClient);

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
            assertTrue(tab.loading(), "the second (live) fetch is still outstanding");
            // ...then fetch #2's lands and is the one actually applied.
            renderThread.runNext();

            assertFalse(tab.loading());
            assertEquals(1, tab.items().size(), "the stale first fetch must not have appended to the live one's result");
            assertEquals("second-build-item", tab.items().get(0).id(),
                "only the most recently dispatched build's answer may be applied");
        } finally {
            secondServer.stop(0);
        }
    }

    /**
     * The gap {@code VaultTab.discard()} closes: switching away to a
     * <em>different</em> tab, not back to this one, used to leave a still-
     * outstanding fetch with nothing to invalidate it — {@code
     * buildGeneration} unchanged because {@link MyVaultTab#build} was never
     * called again — so it would apply and re-set {@link MyVaultTab#loading}
     * false with real data, even though the player was no longer looking at
     * this tab. {@code discard()} is {@code VaultScreen.switchTo}'s call, not
     * a rebuild, so this drives it directly rather than through {@link
     * MyVaultTab#fetchItems} a second time.
     */
    @Test
    void aFetchStillOutstandingWhenTheTabIsSwitchedAwayFromIsDiscarded() {
        itemsServer(itemJson("first-build-item", "Coal"));

        tab.fetchItems(client);
        tab.discard();

        background.runNext();
        renderThread.runNext();

        assertTrue(tab.loading(), "a discarded fetch must not clear the loading state it can no longer speak for");
        assertEquals(0, tab.items().size(), "a discarded fetch's data must never be applied");
    }

    private static VaultApiClient.CanonicalItem item(
        String subcategory, String material, List<String> tags, long quantity, String vaultState
    ) {
        return new VaultApiClient.CanonicalItem(
            "item-1", "Weapon", subcategory, 10, material, tags, quantity, vaultState);
    }

    /**
     * The row still carries everything it did before — tier, count, vault state
     * — and now says which sword it is. Dropping any of the three would make
     * this a redesign rather than the display fix issue #24 asked for: the state
     * is the only place a {@code Locked} item announces itself, and this is the
     * one tab that shows non-{@code Stored} rows at all.
     */
    @Test
    void aRowNamesTheItemAndKeepsItsTierCountAndVaultState() {
        assertEquals("Enchanted Netherite Sword (Sharpness V) (T10) x2 [Stored]",
            MyVaultTab.rowLabel(item("Sword", "Netherite", List.of("enchant:sharpness:5"), 2, "Stored")));
        assertEquals("Coal (T10) x64 [Locked]",
            MyVaultTab.rowLabel(item("Coal", null, List.of(), 64, "Locked")));
    }

    /** Gson leaves an omitted field null, and a render pass is the worst place to find that out. */
    @Test
    void aRowWithNoMaterialOrTagsStillRenders() {
        assertEquals("Sword (T10) x1 [Stored]",
            MyVaultTab.rowLabel(item("Sword", null, null, 1, "Stored")));
    }

    // ------------------------------------------------------------------
    // Width-bounded rows: a long ItemDisplay name must not push the tier,
    // quantity or vault state off the row. See RowTextTest for the truncation
    // algorithm itself; these pin the integration — that MyVaultTab reserves
    // the suffix's width before truncating the name, at the narrowest
    // GUI-scaled width this codebase already treats as its floor.
    // ------------------------------------------------------------------

    /**
     * A real {@link StringSplitter}, not a fake of it, driven by a
     * hand-written {@code WidthProvider} rather than a live font — see
     * {@code RowTextTest}'s class javadoc for why that is a faithful stand-in
     * and not a shortcut: {@code Font.plainSubstrByWidth}/{@code Font.width}
     * are themselves nothing but thin wrappers over exactly this splitter,
     * confirmed against 26.2's decompiled bytecode.
     */
    private static final int CHAR_WIDTH = 6;
    private static final StringSplitter FIXED_WIDTH_SPLITTER =
        new StringSplitter((codePoint, style) -> CHAR_WIDTH);

    /**
     * The finding this fix answers: a fully-enchanted item's {@link
     * dev.nategriff.mmocpg.ItemDisplay#name} is long enough to overflow a row
     * even at the narrowest GUI-scaled width ({@code ScrollWindow.left(320)}),
     * and the tier/quantity/vault-state suffix — the one thing a name alone
     * cannot say — sits after the name and so is exactly what gets clipped
     * first with no bound in place. Pins that the suffix survives whole and
     * the whole row actually fits in the budget it was truncated against.
     */
    @Test
    void aLongNameIsTruncatedButTierCountAndVaultStateSurviveAtTheNarrowestGuiScaledWidth() {
        VaultApiClient.CanonicalItem fullyEnchanted = item("Sword", "Netherite",
            List.of("enchant:sharpness:5", "enchant:unbreaking:3"), 1, "Stored");
        int maxWidth = MyVaultTab.rowMaxWidth(320);

        String label = MyVaultTab.rowLabel(fullyEnchanted, FIXED_WIDTH_SPLITTER, maxWidth);

        assertTrue(label.endsWith(" (T10) x1 [Stored]"), "the suffix must survive whole: " + label);
        assertTrue(label.contains("..."), "the long name must actually have been truncated: " + label);
        assertTrue(label.length() * CHAR_WIDTH <= maxWidth,
            () -> label + " (" + label.length() * CHAR_WIDTH + "px) must fit in " + maxWidth + "px");
    }

    /** A name short enough to already fit must render exactly as it always has — truncation is a fallback, not a rewrite. */
    @Test
    void aShortNameIsUntouchedEvenAtTheNarrowestGuiScaledWidth() {
        VaultApiClient.CanonicalItem plain = item("Coal", null, List.of(), 64, "Locked");
        int maxWidth = MyVaultTab.rowMaxWidth(320);

        assertEquals(MyVaultTab.rowLabel(plain), MyVaultTab.rowLabel(plain, FIXED_WIDTH_SPLITTER, maxWidth));
    }

    /**
     * Rows have to fit between the first row and the strip reserved for "Back to
     * Game" — a fixed count runs straight through that button at the default GUI
     * scale, where the scaled screen is only ~240px tall.
     */
    @Test
    void rowCapacityLeavesTheCloseButtonsStripClear() {
        // 64 (first row) + 11*12 (rows) + 34 (reserved) = 230 <= 240, and a
        // twelfth row would reach 242.
        assertEquals(11, MyVaultTab.rowCapacity(240));
        assertEquals(1, MyVaultTab.rowCapacity(0),
            "a degenerate height still draws one row rather than an empty tab that looks broken");
    }

    /**
     * The control line the tier explanation sits on has to clear the tab bar
     * above it (bottom edge y=40), sit entirely above the first row, and stay
     * out of the scrollbar gutter on the narrowest window Minecraft's GUI
     * scaling produces — collisions that are only visible while playing.
     */
    @Test
    void theTierExplanationFitsBetweenTheTabBarAndTheRows() {
        assertTrue(MyVaultTab.controlLineTop() >= 40, "the control line must clear the tab bar");
        assertTrue(MyVaultTab.controlLineBottom() <= MyVaultTab.rowStartY(),
            "and must sit entirely above the first row");
        assertTrue(MyVaultTab.tierHelpRight() <= ScrollWindow.left(320),
            "and must not reach into the scrollbar gutter at the minimum GUI-scaled width");
    }

    /**
     * The tooltip itself is unreadable from here — {@code AbstractWidget} keeps
     * its {@code WidgetTooltipHolder} private and offers no getter — so what
     * this can check is that building the widget with 26.2's {@code
     * Button.Builder.tooltip(Tooltip.create(...))} works at all outside a running
     * game, and that the button is the size and shape the two tabs lay out
     * against. The wording is asserted directly, since that is the part a player
     * reads.
     */
    @Test
    void theTierButtonBuildsWithTheExplanationItAdvertises() {
        Button button = TierHelp.button(20, 42);

        assertEquals(TierHelp.LABEL, button.getMessage().getString());
        assertEquals(20, button.getX());
        assertEquals(42, button.getY());
        assertEquals(TierHelp.WIDTH, button.getWidth());
        assertEquals(TierHelp.HEIGHT, button.getHeight());
        assertTrue(button.active, "an inactive widget takes no keyboard focus, and so never shows its tooltip");
        assertTrue(TierHelp.EXPLANATION.contains("T1-T10"),
            "the explanation has to name the thing it is explaining");
        assertFalse(TierHelp.EXPLANATION.isBlank());
    }
}
