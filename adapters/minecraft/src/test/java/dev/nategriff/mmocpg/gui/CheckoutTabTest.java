package dev.nategriff.mmocpg.gui;

import com.mojang.serialization.Lifecycle;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.PendingReconcileTracker;
import dev.nategriff.mmocpg.ServerMode;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.SharedConstants;
import net.minecraft.client.StringSplitter;
import net.minecraft.client.gui.components.Button;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EquipmentSlotGroup;
import net.minecraft.world.item.enchantment.Enchantment;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers both halves of the Checkout tab.
 *
 * <p>The first is the exact string {@link CheckoutTab#buildGiveCommand} hands to
 * the server. Nothing else on the mod side is both this load-bearing and this
 * unobservable: {@code sendCommand} is fire-and-forget, so a malformed component
 * is rejected server-side and reported only as a red chat line the mod never
 * sees. These assertions are the only automated check that the grammar the
 * class's javadoc derived from 26.2's parser is actually what gets emitted.
 *
 * <p>The second is issue #21's selection-and-create flow — the branch that runs
 * when there is no active session. What is worth pinning there is that the
 * client never offers the vault something the vault already told it it cannot
 * have (an ineligible or non-{@code Stored} item), that a checkout is never
 * started by accident (nothing is ticked by default, and the button is dead at
 * zero), that a successful create lands the player on Claim without leaving the
 * tab, and that a failed one leaves their selection alone to retry.
 *
 * <p>No game client is needed for either half. {@code Bootstrap.bootStrap()} is
 * what populates {@code BuiltInRegistries.ITEM} (item ids and their durability
 * components), and it runs standalone off the Minecraft jar Loom already puts on
 * the test classpath. The enchantment registry cannot come from there —
 * enchantments are datapack-driven and normally arrive over the network — so it
 * is built by hand below, which is also what lets the "enchantment this game does
 * not have" case be tested at all. The selection flow runs against a real
 * {@link HttpServer} answering the way the vault does, driven through
 * {@code CheckoutTab}'s package-private seams, the same concession
 * {@code ImportTabTest} and {@code ShopTabTest} take: a {@code VaultScreen}
 * needs a running game, but the join, the selection and the create loop do not.
 */
class CheckoutTabTest {
    private static final String SHARPNESS = "sharpness";
    private static final String UNBREAKING = "unbreaking";

    /** Vanilla {@code minecraft:iron_sword} durability, i.e. its {@code getMaxDamage()}. */
    private static final int IRON_SWORD_MAX_DAMAGE = 250;

    private static Registry<Enchantment> enchantments;

    @BeforeAll
    static void bootstrapGameRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        bakeItemComponents();
        enchantments = enchantmentRegistryWith(SHARPNESS, UNBREAKING);
    }

    /**
     * {@code Bootstrap.bootStrap()} alone is not enough for
     * {@link net.minecraft.world.item.ItemStack#getMaxDamage()}.
     *
     * <p>In 26.2 an item's default components are no longer stored on the
     * {@code Item}; they are <em>baked</em> from
     * {@code BuiltInRegistries.DATA_COMPONENT_INITIALIZERS} against a
     * {@link HolderLookup.Provider} and bound onto each item's registry holder
     * (the server does this in {@code ReloadableServerResources}). Skip the bake
     * and {@code new ItemStack(holder, 1)} throws
     * {@code NullPointerException: Components not bound yet}.
     *
     * <p>The provider has to be {@link VanillaRegistries#createLookup()} rather
     * than {@code RegistryAccess.fromRegistryOfRegistries(...)}, because several
     * initializers reach into <em>dynamic</em> registries the built-in set does
     * not contain — goat horns resolve an {@code instrument}, music discs a
     * {@code jukebox_song}. What that provider still lacks is tags, which are
     * datapack-loaded, so {@code fireResistant()} items would fail on
     * {@code Missing tag minecraft:is_fire}. {@link TagTolerantLookup} answers any
     * unknown tag with an empty set: wrong for fire resistance, irrelevant here,
     * and it keeps every real component value (durability included) genuine
     * vanilla data rather than something this test made up.
     */
    private static void bakeItemComponents() {
        HolderLookup.Provider vanilla = VanillaRegistries.createLookup();
        HolderLookup.Provider tagTolerant = HolderLookup.Provider.create(
            vanilla.listRegistries().map(TagTolerantLookup::new));
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(tagTolerant)
            .forEach(DataComponentInitializers.PendingComponents::apply);
    }

    private record TagTolerantLookup<T>(HolderLookup.RegistryLookup<T> parent)
        implements HolderLookup.RegistryLookup.Delegate<T> {
        /** {@code HolderSet.emptyNamed} is deprecated as a production call; standing in for an unloaded datapack is what it is for. */
        @Override
        @SuppressWarnings("deprecation")
        public Optional<HolderSet.Named<T>> get(TagKey<T> tagKey) {
            Optional<HolderSet.Named<T>> real = Delegate.super.get(tagKey);
            return real.isPresent() ? real : Optional.of(HolderSet.emptyNamed(parent, tagKey));
        }
    }

    private static Registry<Enchantment> enchantmentRegistryWith(String... paths) {
        MappedRegistry<Enchantment> registry = new MappedRegistry<>(Registries.ENCHANTMENT, Lifecycle.stable());
        for (String path : paths) {
            Registry.register(registry, Identifier.fromNamespaceAndPath("minecraft", path), stubEnchantment(path));
        }
        return registry;
    }

    /**
     * The values are irrelevant — {@code enchantmentsOverride} only ever asks the
     * registry whether an id resolves — but a real {@link Enchantment} is used
     * rather than a mock so the test exercises the same lookup the game does.
     */
    private static Enchantment stubEnchantment(String name) {
        return new Enchantment(
            Component.literal(name),
            Enchantment.definition(
                HolderSet.empty(), 1, 5,
                Enchantment.constantCost(1), Enchantment.constantCost(1), 1,
                EquipmentSlotGroup.ANY
            ),
            HolderSet.empty(),
            DataComponentMap.EMPTY
        );
    }

    private static VaultApiClient.SessionItem sessionItem(
        String nativeItemId, Double durabilityFraction, long quantity, List<String> tags
    ) {
        return sessionItem("item-1", nativeItemId, durabilityFraction, quantity, tags);
    }

    /**
     * The issue #83 claim-flow tests need distinct canonical ids per row —
     * unlike the four-argument overload above, which every {@code
     * buildGiveCommand} test happily shares one hardcoded {@code "item-1"}
     * for since none of them ever inspect the id — so a claimed row's
     * confirmation (or lack of it) can be traced back to a specific
     * reconcile-request id.
     */
    private static VaultApiClient.SessionItem sessionItem(
        String id, String nativeItemId, Double durabilityFraction, long quantity, List<String> tags
    ) {
        VaultApiClient.CanonicalItem item = new VaultApiClient.CanonicalItem(
            id, "Weapon", "Sword", 10, "Iron", tags, quantity, "CheckedOut"
        );
        return new VaultApiClient.SessionItem(item, nativeItemId, durabilityFraction);
    }

    @Test
    void plainStackableItemGetsNoComponentBrackets() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:coal", null, 32, List.of()), enchantments, false);

        assertEquals("give @s minecraft:coal 32", command);
    }

    /**
     * The vault stores a fraction where the component wants absolute damage
     * <em>taken</em>, so this is a real conversion and not a pass-through:
     * 0.5 of a 250-durability iron sword is 250 - round(0.5 * 250) = 125.
     */
    @Test
    void damagedItemGetsAbsoluteDamageTaken() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:iron_sword", 0.5, 1, List.of()), enchantments, false);

        assertEquals("give @s minecraft:iron_sword[minecraft:damage=" + IRON_SWORD_MAX_DAMAGE / 2 + "] 1", command);
    }

    @Test
    void pristineItemGetsZeroDamage() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:iron_sword", 1.0, 1, List.of()), enchantments, false);

        assertEquals("give @s minecraft:iron_sword[minecraft:damage=0] 1", command);
    }

    /** A non-damageable item has no damage component, so the fraction is dropped, not emitted as 0. */
    @Test
    void durabilityOnNonDamageableItemIsIgnored() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:coal", 0.5, 1, List.of()), enchantments, false);

        assertEquals("give @s minecraft:coal 1", command);
    }

    /**
     * The syntax this whole class turns on: {@code ItemEnchantments.CODEC} is a
     * bare {@code Codec.unboundedMap}, so there is no {@code levels} wrapper. A
     * wrapper would make the map codec try to resolve {@code "levels"} as an
     * enchantment id and take the entire {@code give} down with it.
     */
    @Test
    void enchantedItemUsesBareIdToLevelMap() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:diamond_sword", null, 1, List.of("enchant:sharpness:5")), enchantments, false);

        assertEquals("give @s minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5}] 1", command);
    }

    @Test
    void damagedAndEnchantedItemCarriesBothComponents() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:iron_sword", 0.5, 1, List.of("enchant:sharpness:5", "enchant:unbreaking:3")),
            enchantments, false);

        assertEquals(
            "give @s minecraft:iron_sword[minecraft:damage=125,"
                + "minecraft:enchantments={\"minecraft:sharpness\":5,\"minecraft:unbreaking\":3}] 1",
            command);
    }

    @Test
    void unknownNativeItemIdIsSkipped() {
        assertNull(CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:not_a_real_item", null, 1, List.of()), enchantments, false));
    }

    @Test
    void malformedNativeItemIdIsSkipped() {
        assertNull(CheckoutTab.buildGiveCommand(
            sessionItem("NOT AN ID", null, 1, List.of()), enchantments, false));
        assertNull(CheckoutTab.buildGiveCommand(
            sessionItem(null, null, 1, List.of()), enchantments, false));
        assertNull(CheckoutTab.buildGiveCommand(null, enchantments, false));
    }

    /** Giving the item without the enchantment would lose the enchantment for good. */
    @Test
    void itemWithAnUnknownEnchantmentIsSkipped() {
        VaultApiClient.SessionItem item = sessionItem("minecraft:diamond_sword", null, 1,
            List.of("enchant:sharpness:5", "enchant:not_a_real_enchantment:2"));

        assertNull(CheckoutTab.buildGiveCommand(item, enchantments, false));
        assertEquals("not_a_real_enchantment", CheckoutTab.unknownEnchantment(item.item(), enchantments));
    }

    /** {@code LEVEL_CODEC} is {@code Codec.intRange(1, 255)}; 999 would fail the component parse. */
    @Test
    void outOfRangeEnchantmentLevelIsDropped() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:diamond_sword", null, 1,
                List.of("enchant:sharpness:999", "enchant:unbreaking:3")),
            enchantments, false);

        assertEquals("give @s minecraft:diamond_sword[minecraft:enchantments={\"minecraft:unbreaking\":3}] 1", command);
    }

    /**
     * Every tag being unusable must produce no component at all, not an empty
     * {@code minecraft:enchantments={}} — and certainly not a stray {@code []}.
     */
    @Test
    void allTagsUnusableLeavesNoBracketSection() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:diamond_sword", null, 1,
                List.of("enchant::5", "enchant:sharpness:not_a_number", "enchant:sharpness", "not_an_enchant_tag")),
            enchantments, false);

        assertEquals("give @s minecraft:diamond_sword 1", command);
    }

    @Test
    void nullTagListIsTolerated() {
        VaultApiClient.CanonicalItem item = new VaultApiClient.CanonicalItem(
            "item-1", "Resource", "Coal", 1, null, null, 8, "CheckedOut");
        String command = CheckoutTab.buildGiveCommand(
            new VaultApiClient.SessionItem(item, "minecraft:coal", null), enchantments, false);

        assertEquals("give @s minecraft:coal 8", command);
    }

    /** {@code GiveCommand} registers count as {@code integer(1)}, so 0 is not a legal count. */
    @Test
    void giveCountIsClampedToAtLeastOne() {
        assertEquals(1, CheckoutTab.giveCount(
            new VaultApiClient.CanonicalItem("id", "c", "s", 1, null, List.of(), 0, "CheckedOut")));
        assertEquals(1, CheckoutTab.giveCount(null));
        assertEquals(Integer.MAX_VALUE, CheckoutTab.giveCount(
            new VaultApiClient.CanonicalItem("id", "c", "s", 1, null, List.of(), Long.MAX_VALUE, "CheckedOut")));
    }

    /**
     * {@code minecraft:damage} is {@code NON_NEGATIVE_INT}, so a fraction above
     * 1.0 from a misbehaving vault must clamp rather than emit a negative that
     * fails the component parse and takes the item with it.
     */
    @Test
    void damageIsClampedAtBothEnds() {
        assertEquals("give @s minecraft:iron_sword[minecraft:damage=0] 1", CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:iron_sword", 2.0, 1, List.of()), enchantments, false));
        assertEquals(
            "give @s minecraft:iron_sword[minecraft:damage=" + IRON_SWORD_MAX_DAMAGE + "] 1",
            CheckoutTab.buildGiveCommand(sessionItem("minecraft:iron_sword", -1.0, 1, List.of()), enchantments, false));
    }

    /**
     * The opt-in path for a Bukkit-family server with a plugin shadowing
     * {@code /give} (e.g. EssentialsX) — see issue #40 and {@code VaultConfig#load}.
     * Vanilla-safe {@code false} is covered by every test above; this and the
     * next test are the only two that exercise {@code true}.
     */
    @Test
    void namespacedCommandsFlagPrefixesGiveWithMinecraft() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:coal", null, 32, List.of()), enchantments, true);

        assertEquals("minecraft:give @s minecraft:coal 32", command);
    }

    @Test
    void namespacedCommandsFlagDoesNotAffectItemArgumentComponents() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:diamond_sword", null, 1, List.of("enchant:sharpness:5")), enchantments, true);

        assertEquals("minecraft:give @s minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5}] 1", command);
    }

    // ==================================================================
    // Issue #43: the post-claim world save can no longer go through
    // `/save-all flush` — confirmed via decompiled `Commands.java` that
    // SaveAllCommand is only registered for CommandSelection.DEDICATED,
    // never CommandSelection.INTEGRATED, so it was unreachable from any
    // singleplayer or LAN-hosted-singleplayer world regardless of
    // permission level. requestWorldSave now calls straight into
    // IntegratedServer.saveEverything instead (see its javadoc). That
    // method needs a live game client to exercise meaningfully (a real
    // Minecraft.getInstance() and a real IntegratedServer, neither of
    // which exist in this headless suite — same boundary this class's
    // own javadoc already draws for VaultScreen-dependent code), so the
    // only slice testable here is the null-server guard.
    // ==================================================================

    /**
     * {@code IntegratedServer.getSingleplayerServer()} is {@code @Nullable}
     * even when {@code isLocalServer()} is true (confirmed via decompiled
     * {@code Minecraft.java}); this pins that {@code
     * saveIntegratedServer} treats that as a harmless no-op rather than a
     * crash, since a claim must never fail because the crash-safety save
     * mitigation couldn't run.
     */
    @Test
    void saveIntegratedServerIsANoOpWhenThereIsNoServer() {
        assertDoesNotThrow(() -> CheckoutTab.saveIntegratedServer(null));
    }

    // ==================================================================
    // Issue #21: starting a checkout from in-game.
    // ==================================================================

    private static final String ELIGIBILITY_PATH = "/api/games/minecraft/eligibility";
    private static final String ITEMS_PATH = "/api/players/me/items";
    private static final String SESSIONS_PATH = "/api/sessions";
    private static final String SESSION_ID = "sess-1";

    private HttpServer server;
    private VaultApiClient client;
    private ManualExecutor background;
    private ManualExecutor renderThread;
    private CheckoutTab tab;

    /** Request bodies the fake vault saw, keyed by path — written from the server thread. */
    private final List<String> createRequests = new CopyOnWriteArrayList<>();
    private final List<String> eligibilityRequests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startFakeVault() throws IOException {
        CheckoutTab.resetSharedStateForTests();
        ImportTab.resetSharedStateForTests();
        ShopTab.resetSharedStateForTests();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        client = new VaultApiClient("http://localhost:" + server.getAddress().getPort(), "test-token");
        // background/renderThread stand in for CheckoutTab's fetch/render-thread
        // executors — see refreshSession's javadoc. Every pre-existing test
        // below drives CheckoutTab through its synchronous seams
        // (layoutSelection, setSelected, startCheckout, ...) and never touches
        // either executor, so wiring them in here is safe for all of them; the
        // new "Async build (issue #46, second pass)" section further down is
        // what actually exercises them.
        background = new ManualExecutor();
        renderThread = new ManualExecutor();
        tab = new CheckoutTab(background, renderThread);
    }

    @AfterEach
    void stopFakeVault() {
        server.stop(0);
        // PendingReconcileTracker.INSTANCE is a genuine process-wide singleton
        // (CheckoutTab has no injection seam for it, unlike the vault client
        // and the two executors) — the issue #83 claim-flow tests below
        // record real entries against SESSION_ID, and this stops that state
        // leaking into whichever test runs next in the same JVM, matching
        // PendingReconcileTrackerTest's own class javadoc on why INSTANCE
        // needs care. clearClaimInFlight is the issue #83 close/reopen
        // follow-up's own new state on the same static singleton — the
        // HoldingClaimDispatcher-based tests above can leave it set if a
        // held claim's callback is never released, so this is cleared too,
        // for the same "never let one test's state leak into the next"
        // reason as the line below it. A no-op whenever nothing was left
        // marked, exactly like the call below it.
        PendingReconcileTracker.INSTANCE.clear(SESSION_ID);
        PendingReconcileTracker.INSTANCE.clearClaimInFlight(SESSION_ID);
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

    private static void respond(HttpExchange exchange, int status, String payload) throws IOException {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** The vault's own {@code GET /api/players/me/items} shape, trimmed to the fields the mod reads. */
    private void itemsServer(String... itemsJson) {
        server.createContext(ITEMS_PATH, exchange ->
            respond(exchange, 200, "[" + String.join(",", itemsJson) + "]"));
    }

    private static String storedItemJson(String id, String subcategory, int tier, int quantity) {
        return itemJson(id, subcategory, tier, quantity, "Stored");
    }

    private static String itemJson(String id, String subcategory, int tier, int quantity, String vaultState) {
        return "{\"id\":\"" + id + "\",\"category\":\"Weapon\",\"subcategory\":\"" + subcategory
            + "\",\"tier\":" + tier + ",\"quantity\":" + quantity
            + ",\"tags\":[],\"vaultState\":\"" + vaultState + "\"}";
    }

    /** The vault's own {@code POST /api/games/{gameId}/eligibility} shape. */
    private void eligibilityServer(String... verdictsJson) {
        server.createContext(ELIGIBILITY_PATH, exchange -> {
            eligibilityRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                + " body=" + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "[" + String.join(",", verdictsJson) + "]");
        });
    }

    private static String verdictJson(String itemId, boolean eligible, String reason) {
        return "{\"itemId\":\"" + itemId + "\",\"eligible\":" + eligible
            + (reason == null ? "" : ",\"reason\":\"" + reason + "\"") + "}";
    }

    /**
     * Stands in for {@code POST /api/sessions} and the {@code GET
     * /api/sessions/{id}} that has to follow it — one context, because
     * {@link HttpServer} matches by longest path prefix and a context at
     * {@code /api/sessions} would otherwise swallow the detail path too.
     */
    private void sessionsServer(int createStatus, String... sessionItemsJson) {
        server.createContext(SESSIONS_PATH, exchange -> {
            if (exchange.getRequestURI().getPath().equals(SESSIONS_PATH)) {
                createRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respond(exchange, createStatus, createStatus == 200
                    ? "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}"
                    : "one or more items are not eligible\n");
                return;
            }
            // The detail call, which is the only one that carries items.
            respond(exchange, 200, "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\","
                + "\"items\":[" + String.join(",", sessionItemsJson) + "]}");
        });
    }

    private static String sessionItemJson(String id, String nativeItemId) {
        return "{\"item\":{\"id\":\"" + id + "\",\"subcategory\":\"Sword\",\"tier\":10,\"quantity\":1,"
            + "\"tags\":[],\"vaultState\":\"CheckedOut\"},\"nativeItemId\":\"" + nativeItemId + "\"}";
    }

    private static VaultApiClient.CanonicalItem vaultItem(String id, String vaultState) {
        return new VaultApiClient.CanonicalItem(id, "Weapon", "Sword", 10, "Iron", List.of(), 1, vaultState);
    }

    private static VaultApiClient.EligibilityResult verdict(String itemId, boolean eligible, String reason) {
        return new VaultApiClient.EligibilityResult(itemId, eligible, reason);
    }

    private static List<String> rowIds(List<CheckoutTab.CheckoutRow> rows) {
        List<String> ids = new ArrayList<>(rows.size());
        for (CheckoutTab.CheckoutRow row : rows) {
            ids.add(row.item().id());
        }
        return ids;
    }

    private static Button startButton() {
        return Button.builder(Component.literal("Start Checkout (0)"), b -> {}).bounds(0, 0, 160, 16).build();
    }

    // ------------------------------------------------------------------
    // Joining the two fetches
    // ------------------------------------------------------------------

    /**
     * {@code GET /api/players/me/items} returns everything the vault holds
     * except {@code Consumed} — Locked and CheckedOut rows included, on purpose,
     * so a stuck item stays visible on the My Vault tab. None of those can be
     * checked out, so offering them here would only produce a guaranteed 400.
     */
    @Test
    void onlyStoredItemsAreOfferedForCheckout() {
        List<CheckoutTab.CheckoutRow> rows = CheckoutTab.joinRows(
            List.of(vaultItem("a", "Stored"), vaultItem("b", "Locked"), vaultItem("c", "CheckedOut")),
            List.of(verdict("a", true, null), verdict("b", true, null), verdict("c", true, null)));

        assertEquals(List.of("a"), rowIds(rows));
    }

    /** The dashboard shows the reason beside the row; so does this. */
    @Test
    void anIneligibleItemIsListedWithItsReason() {
        List<CheckoutTab.CheckoutRow> rows = CheckoutTab.joinRows(
            List.of(vaultItem("a", "Stored"), vaultItem("b", "Stored")),
            List.of(verdict("a", true, null), verdict("b", false, "tier too high")));

        assertEquals(List.of("a", "b"), rowIds(rows), "an ineligible item is shown, not hidden");
        assertTrue(rows.get(0).eligible());
        assertFalse(rows.get(1).eligible());
        assertTrue(CheckoutTab.rowLabel(rows.get(1)).contains("tier too high"),
            CheckoutTab.rowLabel(rows.get(1)));
    }

    /**
     * Issue #24: the row has to name the item, not its shape. Before this, three
     * different swords all read {@code Sword (T10) x1} and the only way to tell
     * them apart was to check out the wrong one. The tier keeps its own
     * {@code (T<n>)} outside the name — that is what stays meaningful in another
     * game, and {@link TierHelp} is what explains it.
     */
    @Test
    void aRowNamesTheItemItsMaterialAndItsEnchantments() {
        VaultApiClient.CanonicalItem enchanted = new VaultApiClient.CanonicalItem(
            "a", "Weapon", "Sword", 10, "Netherite",
            List.of("enchant:sharpness:5", "enchant:unbreaking:3"), 1, "Stored");
        List<CheckoutTab.CheckoutRow> rows = CheckoutTab.joinRows(
            List.of(enchanted), List.of(verdict("a", true, null)));

        assertEquals("Enchanted Netherite Sword (Sharpness V, Unbreaking III) (T10) x1",
            CheckoutTab.rowLabel(rows.getFirst()));
    }

    /** And the reason still lands after the name, on the rows that carry one. */
    @Test
    void anIneligibleRowKeepsItsReasonAfterTheRicherName() {
        List<CheckoutTab.CheckoutRow> rows = CheckoutTab.joinRows(
            List.of(vaultItem("a", "Stored")), List.of(verdict("a", false, "tier too high")));

        assertEquals("Iron Sword (T10) x1 — tier too high", CheckoutTab.rowLabel(rows.getFirst()));
    }

    // ------------------------------------------------------------------
    // Width-bounded rows: a long ItemDisplay name must not push the tier,
    // quantity or eligibility reason off the row — the checkbox label this
    // becomes wraps rather than clips an over-length string (see the class
    // javadoc), so a name left untruncated could push the suffix onto a
    // second, invisible line instead of merely running off the edge. See
    // RowTextTest for the truncation algorithm itself; these pin the
    // integration, at the narrowest GUI-scaled width this codebase already
    // treats as its floor.
    // ------------------------------------------------------------------

    /**
     * A real {@link StringSplitter}, not a fake of it, driven by a
     * hand-written {@code WidthProvider} rather than a live font — see
     * {@code RowTextTest}'s class javadoc for why that is a faithful stand-in:
     * {@code Font.plainSubstrByWidth}/{@code Font.width} are themselves
     * nothing but thin wrappers over exactly this splitter, confirmed against
     * 26.2's decompiled bytecode.
     */
    private static final int CHAR_WIDTH = 6;
    private static final StringSplitter FIXED_WIDTH_SPLITTER =
        new StringSplitter((codePoint, style) -> CHAR_WIDTH);

    /**
     * The reviewer's own fixture: this exact string measured to roughly
     * 350-390px including the checkbox/padding overhead — past both the
     * 310px scrollbar-gutter boundary this tab's own layout tests police for
     * widgets, and past a 320px screen entirely. Pins that the name gets
     * truncated and the {@code (T<n>) x<qty>} that follows it survives whole.
     */
    @Test
    void aLongNameIsTruncatedButTierAndQuantitySurviveAtTheNarrowestGuiScaledWidth() {
        VaultApiClient.CanonicalItem fullyEnchanted = new VaultApiClient.CanonicalItem(
            "a", "Weapon", "Sword", 10, "Netherite",
            List.of("enchant:sharpness:5", "enchant:unbreaking:3"), 1, "Stored");
        CheckoutTab.CheckoutRow row = CheckoutTab.joinRows(
            List.of(fullyEnchanted), List.of(verdict("a", true, null))).getFirst();
        int maxWidth = CheckoutTab.rowMaxWidth(320);

        String label = CheckoutTab.rowLabel(row, FIXED_WIDTH_SPLITTER, maxWidth);

        assertTrue(label.endsWith(" (T10) x1"), "the tier/quantity suffix must survive whole: " + label);
        assertTrue(label.contains("..."), "the long name must actually have been truncated: " + label);
        assertTrue(label.length() * CHAR_WIDTH <= maxWidth,
            () -> label + " (" + label.length() * CHAR_WIDTH + "px) must fit in " + maxWidth + "px");
    }

    /** The eligibility reason is the other field that must never be the one that gets clipped. */
    @Test
    void anIneligibleRowsReasonSurvivesTruncationAtTheNarrowestGuiScaledWidth() {
        VaultApiClient.CanonicalItem fullyEnchanted = new VaultApiClient.CanonicalItem(
            "a", "Weapon", "Sword", 10, "Netherite",
            List.of("enchant:sharpness:5", "enchant:unbreaking:3"), 1, "Stored");
        CheckoutTab.CheckoutRow row = CheckoutTab.joinRows(
            List.of(fullyEnchanted), List.of(verdict("a", false, "tier too high"))).getFirst();
        int maxWidth = CheckoutTab.rowMaxWidth(320);

        String label = CheckoutTab.rowLabel(row, FIXED_WIDTH_SPLITTER, maxWidth);

        assertTrue(label.endsWith(" (T10) x1 — tier too high"), "the reason must survive whole: " + label);
        assertTrue(label.contains("..."), "the long name must actually have been truncated: " + label);
        assertTrue(label.length() * CHAR_WIDTH <= maxWidth,
            () -> label + " (" + label.length() * CHAR_WIDTH + "px) must fit in " + maxWidth + "px");
    }

    /** A name short enough to already fit must render exactly as it always has — truncation is a fallback, not a rewrite. */
    @Test
    void aShortNameIsUntouchedEvenAtTheNarrowestGuiScaledWidth() {
        CheckoutTab.CheckoutRow row = CheckoutTab.joinRows(
            List.of(vaultItem("a", "Stored")), List.of(verdict("a", true, null))).getFirst();
        int maxWidth = CheckoutTab.rowMaxWidth(320);

        assertEquals(CheckoutTab.rowLabel(row), CheckoutTab.rowLabel(row, FIXED_WIDTH_SPLITTER, maxWidth));
    }

    /**
     * {@code Checkbox} never applies {@code AbstractWidget.WithInactiveMessage}'s
     * disabled re-styling to its label — it overrides {@code extractContents} and
     * renders its {@code textWidget} straight from the raw constructor message,
     * never calling {@code getMessage()} — so an ineligible row has to be styled
     * grey by hand, on the {@link Component} itself, or it renders identically to
     * an eligible one. Pins {@link CheckoutTab#rowLabelComponent} doing exactly
     * that, and doing it only for ineligible rows.
     */
    @Test
    void anIneligibleRowsLabelIsStyledGrey() {
        List<CheckoutTab.CheckoutRow> rows = CheckoutTab.joinRows(
            List.of(vaultItem("a", "Stored"), vaultItem("b", "Stored")),
            List.of(verdict("a", true, null), verdict("b", false, "tier too high")));

        Component eligibleLabel = CheckoutTab.rowLabelComponent(rows.get(0));
        Component ineligibleLabel = CheckoutTab.rowLabelComponent(rows.get(1));

        assertNull(eligibleLabel.getStyle().getColor(), "an eligible row keeps the default (unstyled) colour");
        assertNotNull(ineligibleLabel.getStyle().getColor(), "an ineligible row's label must carry an explicit colour");
        assertEquals(0xA0A0A0, ineligibleLabel.getStyle().getColor().getValue(),
            "must match vanilla's own AbstractWidget.WithInactiveMessage.defaultInactiveMessage grey");
    }

    /**
     * The two fetches are separate requests, so a state change landing between
     * them can genuinely leave one list naming an id the other does not. Neither
     * direction may throw, and the unmatched item must fall to ineligible rather
     * than being offered on no evidence.
     */
    @Test
    void anItemWithNoVerdictIsIneligibleRatherThanACrash() {
        List<CheckoutTab.CheckoutRow> rows = CheckoutTab.joinRows(
            List.of(vaultItem("a", "Stored"), vaultItem("b", "Stored")),
            List.of(verdict("a", true, null)));

        assertEquals(List.of("a", "b"), rowIds(rows));
        assertFalse(rows.get(1).eligible(), "no verdict must never mean eligible");
        assertNotNull(rows.get(1).reason(), "and the row has to say why it cannot be ticked");
    }

    @Test
    void aVerdictForAnItemTheVaultDidNotListIsDropped() {
        List<CheckoutTab.CheckoutRow> rows = CheckoutTab.joinRows(
            List.of(vaultItem("a", "Stored")),
            List.of(verdict("a", true, null), verdict("ghost", true, null)));

        assertEquals(List.of("a"), rowIds(rows));
    }

    /** Gson leaves an omitted array null, so neither list is trusted to be there. */
    @Test
    void nullListsAreTolerated() {
        assertTrue(CheckoutTab.joinRows(null, null).isEmpty());
        assertEquals(1, CheckoutTab.joinRows(List.of(vaultItem("a", "Stored")), null).size());
        assertTrue(CheckoutTab.joinRows(null, List.of(verdict("a", true, null))).isEmpty());
    }

    /**
     * The wire shape, against a server that records what it actually received.
     * {@code POST /api/games/{gameId}/eligibility} evaluates the caller's own
     * Stored items server-side and so takes no request body — matching
     * {@code dashboard/src/api.ts}'s {@code getEligibility}, which posts with no
     * {@code body} either.
     */
    @Test
    void eligibilityIsPostedToTheGameScopedPathWithNoBody() throws Exception {
        itemsServer(storedItemJson("a", "Sword", 10, 1));
        eligibilityServer(verdictJson("a", true, null));

        List<CheckoutTab.CheckoutRow> rows = CheckoutTab.fetchRows(client);

        assertEquals(List.of("POST " + ELIGIBILITY_PATH + " body="), eligibilityRequests);
        assertEquals(List.of("a"), rowIds(rows));
        assertTrue(rows.get(0).eligible());
    }

    // ------------------------------------------------------------------
    // Selection
    // ------------------------------------------------------------------

    private void layoutTwoEligibleAndOneNot() {
        tab.layoutSelection(CheckoutTab.joinRows(
            List.of(vaultItem("a", "Stored"), vaultItem("b", "Stored"), vaultItem("c", "Stored")),
            List.of(verdict("a", true, null), verdict("b", true, null), verdict("c", false, "tier too high"))), 10);
    }

    /**
     * The opposite default to {@code ImportTab}, and deliberately so: an import
     * puts items into safe storage, while a checkout takes them out of it and
     * into a physical, loseable game object. Nothing leaves the vault because
     * the player opened a tab.
     */
    @Test
    void nothingIsSelectedByDefault() {
        layoutTwoEligibleAndOneNot();

        assertEquals(0, tab.selectedCount());
        assertEquals(3, tab.visibleRows().size(), "every row is still offered, just unticked");
    }

    /**
     * The row's checkbox is built inactive, so this is not reachable by
     * clicking — but the selection, not the widget, is what the create call
     * reads, so it enforces the rule itself rather than trusting the UI.
     */
    @Test
    void anIneligibleRowCanNeverEnterTheSelection() {
        layoutTwoEligibleAndOneNot();

        tab.setSelected("c", true);

        assertFalse(tab.isSelected("c"));
        assertEquals(0, tab.selectedCount());
    }

    @Test
    void theStartButtonTracksTheSelectionCountAndDisablesAtZero() {
        Button button = startButton();
        layoutTwoEligibleAndOneNot();
        tab.useStartButtonForTests(button);

        assertEquals("Start Checkout (0)", button.getMessage().getString());
        assertFalse(button.active, "a press that would check out nothing must not be pressable");

        tab.setSelected("a", true);
        assertEquals("Start Checkout (1)", button.getMessage().getString());
        assertTrue(button.active);

        tab.setSelected("b", true);
        assertEquals("Start Checkout (2)", button.getMessage().getString());

        tab.setSelected("a", false);
        assertEquals("Start Checkout (1)", button.getMessage().getString());
        assertTrue(button.active);
    }

    /** Scrolling is a view over the rows, not a filter on them — same window {@code ImportTab} uses. */
    @Test
    void scrollingMovesTheWindowOverTheRows() {
        List<VaultApiClient.CanonicalItem> items = new ArrayList<>();
        List<VaultApiClient.EligibilityResult> verdicts = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            items.add(vaultItem("item" + i, "Stored"));
            verdicts.add(verdict("item" + i, true, null));
        }
        tab.layoutSelection(CheckoutTab.joinRows(items, verdicts), 3);

        assertEquals("item0", tab.visibleRows().getFirst().item().id());
        assertTrue(tab.mouseScrolled(0, 0, 0, -1));
        assertEquals(1, tab.scrollOffset());
        assertEquals("item1", tab.visibleRows().getFirst().item().id());

        for (int i = 0; i < 20; i++) {
            tab.mouseScrolled(0, 0, 0, -1);
        }
        assertEquals(7, tab.scrollOffset(), "the window must stop with the last row visible");
        assertFalse(tab.mouseScrolled(0, 0, 0, -1), "a scroll that changes nothing must not claim the event");
    }

    /** A row scrolled out of view is still ticked, and a ticked row still goes. */
    @Test
    void aRowTickedThenScrolledOutOfViewIsStillCheckedOut() throws Exception {
        sessionsServer(200, sessionItemJson("item0", "minecraft:diamond_sword"));
        List<VaultApiClient.CanonicalItem> items = new ArrayList<>();
        List<VaultApiClient.EligibilityResult> verdicts = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            items.add(vaultItem("item" + i, "Stored"));
            verdicts.add(verdict("item" + i, true, null));
        }
        tab.layoutSelection(CheckoutTab.joinRows(items, verdicts), 3);

        tab.setSelected("item0", true);
        for (int i = 0; i < 5; i++) {
            tab.mouseScrolled(0, 0, 0, -1);
        }
        startAndDrain();

        assertEquals(1, createRequests.size());
        assertTrue(createRequests.getFirst().contains("item0"), createRequests.toString());
    }

    // ------------------------------------------------------------------
    // No button may call the vault on the render thread.
    // ------------------------------------------------------------------

    private void startAndDrain() {
        tab.startCheckout(client);
        background.runNext();
        renderThread.runNext();
    }

    /** Drains the closing reconcile and then its render-thread continuation. */
    private void drainClose() {
        background.runNext();
        renderThread.runNext();
    }

    @Test
    void startingACheckoutReturnsBeforeTheVaultIsCalled() {
        sessionsServer(200, sessionItemJson("a", "minecraft:diamond_sword"));
        Button button = startButton();
        layoutTwoEligibleAndOneNot();
        tab.useStartButtonForTests(button);
        tab.setSelected("a", true);

        tab.startCheckout(client);

        assertTrue(createRequests.isEmpty(), "the render thread must not have called the vault");
        assertFalse(button.active, "a second press must be blocked while the first is under way");

        tab.startCheckout(client);
        tab.setSelected("b", true);
        assertEquals(1, background.pendingCount(), "only one create may be queued");
        assertFalse(button.active, "ticking a row must not re-arm the button");

        background.runNext();
        renderThread.runNext();

        assertEquals(1, createRequests.size());
        assertTrue(tab.claimAvailable());
    }

    @Test
    void aStartThatLandsAfterTheTabWasRebuiltLeavesTheNewViewAlone() {
        activeSessionServer(404, "no active session");
        sessionsServer(200, sessionItemJson("a", "minecraft:diamond_sword"));
        layoutTwoEligibleAndOneNot();
        tab.setSelected("a", true);

        tab.startCheckout(client);
        tab.discard();
        background.runNext();
        renderThread.runNext();

        assertEquals(1, createRequests.size());
        assertFalse(tab.claimAvailable(), "a stale result must not draw over a rebuilt tab");
    }

    @Test
    void finishingAClaimClosesTheSessionOffTheRenderThread() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            (dispatches, onConfirmedDeltas) -> onConfirmedDeltas.accept(confirmAll(dispatches)), button);

        assertTrue(reconcileRequests.isEmpty(), "the render thread must not have called the vault");
        assertFalse(button.active);
        assertEquals("a claim", InventoryBusy.running(), "the claim is not over until the session is closed");
        assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "what was given must be on record before the call, in case the game exits during it");

        drainClose();

        assertEquals(1, reconcileRequests.size());
        assertNull(InventoryBusy.running());
        assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
        assertEquals("Claimed — vault session closed", button.getMessage().getString());
    }

    @Test
    void retryingACloseReturnsBeforeTheVaultIsCalled() {
        primeActiveSessionDetail();
        PendingReconcileTracker.INSTANCE.recordFailure(SESSION_ID,
            List.of(new VaultApiClient.LiveItemState("row-1", null, 0L)));
        Button button = claimButtonForTests();

        tab.retryReconcile(client, button);

        assertTrue(reconcileRequests.isEmpty(), "the render thread must not have called the vault");
        assertFalse(button.active, "a second press must be blocked while the first is under way");

        drainClose();

        assertEquals(1, reconcileRequests.size());
    }

    // ------------------------------------------------------------------
    // Creating the session
    // ------------------------------------------------------------------

    @Test
    void aSuccessfulCreateSendsOnlyTheTickedItemsAndLandsOnTheClaimView() {
        sessionsServer(200, sessionItemJson("a", "minecraft:diamond_sword"));
        Button button = startButton();
        layoutTwoEligibleAndOneNot();
        tab.useStartButtonForTests(button);
        tab.setSelected("a", true);

        startAndDrain();

        assertEquals(1, createRequests.size());
        String body = createRequests.getFirst();
        assertTrue(body.contains("\"gameId\":\"minecraft\""), body);
        assertTrue(body.contains("\"a\""), body);
        assertFalse(body.contains("\"b\""), "an unticked item must never be checked out: " + body);
        assertFalse(body.contains("\"c\""), "and an ineligible one certainly not: " + body);

        assertTrue(tab.claimAvailable(), "the player must land on Claim without switching tabs");
        assertFalse(tab.showingSelection(), "and the selection UI is done");
        assertTrue(tab.statusMessage().contains("1 item(s)"), tab.statusMessage());
        assertFalse(button.active, "the create already happened; a second press must not repeat it");
    }

    /**
     * The case this branch exists for: eligibility was fetched before the click,
     * so something else can legitimately have taken the item in between. The
     * player must be told, and must not lose the ticks they made.
     */
    @Test
    void aRejectedCreateShowsTheReasonAndKeepsTheSelection() {
        sessionsServer(400);
        layoutTwoEligibleAndOneNot();
        tab.setSelected("a", true);
        tab.setSelected("b", true);

        startAndDrain();

        assertTrue(tab.showingSelection(), "the rows stay up so the player can retry");
        assertEquals(2, tab.selectedCount(), "and their ticks survive");
        assertTrue(tab.isSelected("a"));
        assertFalse(tab.claimAvailable());
        assertTrue(tab.statusMessage().contains("not eligible"), tab.statusMessage());
    }

    @Test
    void anUnreachableVaultLeavesTheSelectionIntact() throws IOException {
        server.stop(0);
        layoutTwoEligibleAndOneNot();
        tab.setSelected("a", true);

        startAndDrain();

        assertTrue(tab.showingSelection());
        assertEquals(1, tab.selectedCount());
        assertFalse(tab.statusMessage().isEmpty());
    }

    /** Not reachable by pressing — the button is dead at zero — but it must still never call the vault. */
    @Test
    void startingWithNothingTickedNeverReachesTheVault() {
        sessionsServer(200, sessionItemJson("a", "minecraft:diamond_sword"));
        layoutTwoEligibleAndOneNot();

        tab.startCheckout(client);

        assertEquals(0, background.pendingCount(), "nothing may be queued for the vault");
        assertTrue(createRequests.isEmpty(), "an empty selection must not fall back to checking out everything");
        assertTrue(tab.showingSelection());
    }

    /**
     * The create succeeded, so the items are checked out whatever the detail
     * call did. Re-pressing would try to check the same ids out a second time,
     * so the button locks even though there is no Claim to show — the player is
     * told to reopen the tab, which re-runs {@code build()} and finds the
     * session through the ordinary active-session path.
     */
    @Test
    void aCreateWhoseDetailFetchFailsLocksTheButtonInsteadOfOfferingARetry() {
        server.createContext(SESSIONS_PATH, exchange -> {
            if (exchange.getRequestURI().getPath().equals(SESSIONS_PATH)) {
                createRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respond(exchange, 200,
                    "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
                return;
            }
            respond(exchange, 500, "boom");
        });
        Button button = startButton();
        layoutTwoEligibleAndOneNot();
        tab.useStartButtonForTests(button);
        tab.setSelected("a", true);

        startAndDrain();

        assertEquals(1, createRequests.size());
        assertFalse(button.active, "the items are already checked out; a second create must be impossible");
        assertFalse(tab.claimAvailable());
        assertFalse(tab.statusMessage().isEmpty());
    }

    // ------------------------------------------------------------------
    // Async build (issue #46, second pass). build() used to make its vault
    // calls synchronously on the render thread; refreshSession is the
    // package-private seam that lets these tests drive the same fetch-then-
    // apply logic without a live VaultScreen — same concession sell/buy give
    // ShopTabTest. See the class javadoc's "Why build() no longer blocks the
    // render thread" and "Why a rebuild mid-fetch cannot corrupt what is
    // shown" sections for the reasoning these tests pin down.
    // ------------------------------------------------------------------

    private static final String ACTIVE_SESSION_PATH = "/api/players/me/sessions/active";

    /** Stands in for {@code GET /api/players/me/sessions/active}. */
    private void activeSessionServer(int status, String payload) {
        server.createContext(ACTIVE_SESSION_PATH, exchange -> respond(exchange, status, payload));
    }

    /** The "nothing checked out yet" answer — a 404 with no body, matching the vault's real {@code Active} handler. */
    private AtomicInteger noActiveSessionServer() {
        AtomicInteger hits = new AtomicInteger();
        server.createContext(ACTIVE_SESSION_PATH, exchange -> {
            hits.incrementAndGet();
            respond(exchange, 404, "not found");
        });
        return hits;
    }

    /**
     * The regression this whole change is for. {@link CheckoutTab#build} used
     * to call {@code getActiveSession} inline, so a slow vault froze the whole
     * game on every tab open or switch to Checkout. The dispatch must hand
     * back control with the request not yet sent, and a loading state must be
     * visible immediately rather than leaving the previous (or a blank)
     * screen up.
     */
    @Test
    void refreshSessionReturnsBeforeTheVaultIsCalledAndShowsLoadingImmediately() {
        AtomicInteger hits = noActiveSessionServer();

        tab.refreshSession(client);

        assertEquals(0, hits.get(), "the vault must not have been called on the calling thread");
        assertTrue(tab.loading(), "a loading state must be visible the instant the fetch is dispatched");
        assertFalse(tab.statusMessage().isEmpty(), "the loading state must say something, not leave a blank tab");
        assertEquals(1, background.pendingCount(), "the call must be queued for the fetch executor");
        assertEquals(0, renderThread.pendingCount());
    }

    /** No session (404): once drained, the selection view appears with the joined rows. */
    @Test
    void aNoSessionAnswerLandsOnTheSelectionViewOnceDrained() {
        noActiveSessionServer();
        itemsServer(storedItemJson("a", "Sword", 10, 1));
        eligibilityServer(verdictJson("a", true, null));

        tab.refreshSession(client);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.loading());
        assertTrue(tab.showingSelection());
        assertEquals(1, tab.visibleRows().size());
        assertEquals("a", tab.visibleRows().getFirst().item().id());
        assertFalse(tab.claimAvailable());
    }

    /** An active session with items: once drained, the claim view is available. */
    @Test
    void anActiveSessionWithItemsLandsOnTheClaimViewOnceDrained() {
        activeSessionServer(200, "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
        sessionsServer(200, sessionItemJson("a", "minecraft:diamond_sword"));

        tab.refreshSession(client);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.loading());
        assertFalse(tab.showingSelection());
        assertTrue(tab.claimAvailable());
        assertTrue(tab.statusMessage().contains("1 item(s)"), tab.statusMessage());
    }

    /** An active session that holds nothing: the claim-ish status-only view, no Claim button. */
    @Test
    void anActiveSessionWithNoItemsLandsOnTheStatusOnlyViewOnceDrained() {
        activeSessionServer(200, "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
        sessionsServer(200);

        tab.refreshSession(client);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.loading());
        assertFalse(tab.showingSelection());
        assertFalse(tab.claimAvailable());
        assertTrue(tab.statusMessage().contains("holds no items"), tab.statusMessage());
    }

    /** A transport failure — the case that produced the freeze in the first place — reaches the status-only view too. */
    @Test
    void anUnreachableVaultLandsOnTheStatusOnlyViewOnceDrained() throws IOException {
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");

        tab.refreshSession(unreachable);
        background.runNext();
        renderThread.runNext();

        assertFalse(tab.loading());
        assertFalse(tab.showingSelection());
        assertFalse(tab.claimAvailable());
        assertTrue(tab.statusMessage().startsWith("Failed to check for a session: "), tab.statusMessage());
    }

    /**
     * The rebuild-mid-fetch case the brief calls out: a player who switches
     * away and back to Checkout before the first fetch lands dispatches a
     * second one on the same instance. Whichever answers <em>last</em> must
     * not automatically win, and — since a landed answer adds widgets/rows —
     * a stale one being applied anyway wouldn't just show wrong data, it
     * could double up a session's worth of state on top of the current build.
     * Two servers stand in for two distinguishably different answers, so a
     * wrong-one-won bug shows up as the first server's session surviving
     * instead of the second's.
     */
    @Test
    void aStaleFetchThatLandsAfterANewerOneIsDiscarded() throws IOException {
        // First "build": lands on the claim view for session #1.
        activeSessionServer(200, "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
        sessionsServer(200, sessionItemJson("first-build-item", "minecraft:diamond_sword"));

        HttpServer secondServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        secondServer.setExecutor(null);
        secondServer.createContext(ACTIVE_SESSION_PATH, exchange -> respond(exchange, 404, "not found"));
        secondServer.createContext(ITEMS_PATH, exchange ->
            respond(exchange, 200, "[" + storedItemJson("second-build-item", "Sword", 10, 1) + "]"));
        secondServer.createContext(ELIGIBILITY_PATH, exchange ->
            respond(exchange, 200, "[" + verdictJson("second-build-item", true, null) + "]"));
        secondServer.start();
        try {
            VaultApiClient secondClient =
                new VaultApiClient("http://localhost:" + secondServer.getAddress().getPort(), "test-token");

            // Simulates: build() (dispatches fetch #1, claim view for
            // session #1), tab switch away, tab switch back before fetch #1
            // lands (dispatches fetch #2, selection view) — both against the
            // SAME CheckoutTab instance, exactly as VaultScreen would reuse
            // it across tab switches.
            tab.refreshSession(client);
            tab.refreshSession(secondClient);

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
            assertFalse(tab.claimAvailable(), "the stale claim-view answer must not have been applied");
            // ...then fetch #2's lands and is the one actually applied.
            renderThread.runNext();

            assertFalse(tab.loading());
            assertTrue(tab.showingSelection(), "only the most recently dispatched build's answer may be applied");
            assertEquals(1, tab.visibleRows().size(), "the stale fetch must not have left extra rows behind");
            assertEquals("second-build-item", tab.visibleRows().getFirst().item().id());
            assertFalse(tab.claimAvailable());
        } finally {
            secondServer.stop(0);
        }
    }

    /**
     * The gap {@code VaultTab.discard()} closes: switching away to a
     * <em>different</em> tab, not back to this one, used to leave a still-
     * outstanding fetch with nothing to invalidate it — {@code
     * buildGeneration} unchanged because {@link CheckoutTab#build} was never
     * called again — so it would land, add a Claim button (or checkboxes) to
     * {@code VaultScreen}, and set {@link CheckoutTab#loading} false with real
     * data, even though the player was no longer looking at this tab; a live
     * report caught exactly this stacking on top of Shop's own rows. {@code
     * discard()} is {@code VaultScreen.switchTo}'s call, not a rebuild, so
     * this drives it directly rather than through {@link
     * CheckoutTab#refreshSession} a second time.
     */
    @Test
    void aFetchStillOutstandingWhenTheTabIsSwitchedAwayFromIsDiscarded() {
        activeSessionServer(200, "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
        sessionsServer(200, sessionItemJson("first-build-item", "minecraft:diamond_sword"));

        tab.refreshSession(client);
        tab.discard();

        background.runNext();
        renderThread.runNext();

        assertTrue(tab.loading(), "a discarded fetch must not clear the loading state it can no longer speak for");
        assertFalse(tab.claimAvailable(), "a discarded fetch's claim view (and its Claim button) must never be applied");
    }

    // ------------------------------------------------------------------
    // Issue #83: confirming a claim's /give(s) actually landed before
    // reporting them Consumed, and the in-flight guard the new asynchronous
    // gap requires. CheckoutTab#dispatchClaim/finishClaim/retryReconcile are
    // the testable seams, taking a fake VaultApiClient-independent
    // CheckoutTab.ClaimDispatcher instead of a live LocalPlayer — same
    // concession ImportTab.ConfirmingRemover/ShopTab's fakes take.
    // ------------------------------------------------------------------

    /**
     * {@link #sessionItemJson(String, String)}'s more capable sibling: the
     * claim-flow tests below need control over {@code durabilityFraction}
     * and {@code tags} that the two-argument version hardcodes away (always
     * absent / always empty), since {@link CheckoutTab#dispatchClaim}'s own
     * {@code items} argument is built independently in these tests via
     * {@link #sessionItem(String, String, Double, long, List)} — this is
     * purely what populates {@link CheckoutTab#sessionDetail} (for its
     * session id) via the ordinary {@link CheckoutTab#refreshSession} route,
     * so its own item contents do not need to match what is actually
     * claimed.
     */
    private static String sessionItemJson(String id, String nativeItemId, Double durabilityFraction, List<String> tags) {
        List<String> quoted = new ArrayList<>();
        for (String tag : tags) {
            quoted.add("\"" + tag + "\"");
        }
        return "{\"item\":{\"id\":\"" + id + "\",\"subcategory\":\"Sword\",\"tier\":10,\"quantity\":1,"
            + "\"tags\":[" + String.join(",", quoted) + "],\"vaultState\":\"CheckedOut\"},\"nativeItemId\":\"" + nativeItemId + "\""
            + (durabilityFraction == null ? "" : ",\"durabilityFraction\":" + durabilityFraction) + "}";
    }

    /**
     * Stands in for {@code POST /api/sessions}, {@code GET
     * /api/sessions/{id}} and — new for issue #83 — {@code POST
     * /api/sessions/{id}/reconcile}, all through the one context {@link
     * HttpServer} routes any {@code /api/sessions...} path to (see {@link
     * #sessionsServer}, which this does not reuse: extending its two-way
     * branch to a three-way one for every existing caller risked disturbing
     * tests this pass has no reason to touch). {@code reconcileRequests}
     * records every reconcile body seen, in order; {@code
     * reconcileResponseStatus} (default 200) lets a test simulate a failed
     * reconcile for the {@link PendingReconcileTracker} retry tests.
     *
     * <p>{@code reconcileResponseBody} (Task 14) lets a test control the
     * exact response body a failing reconcile answers with instead of the
     * generic {@code "boom"} placeholder — {@code null} (the default) keeps
     * that placeholder, which is fine for every test that only cares about
     * the status code. The two 409-distinguishing tests set it explicitly,
     * since {@link CheckoutTab}'s retry logic now inspects a 409's body
     * content, not just its status code, to tell the vault's two distinct
     * 409 causes apart.
     */
    private final List<String> reconcileRequests = new CopyOnWriteArrayList<>();
    private volatile int reconcileResponseStatus = 200;
    private volatile String reconcileResponseBody = null;

    private void claimSessionServer(String... sessionItemsJson) {
        server.createContext(SESSIONS_PATH, exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/reconcile")) {
                reconcileRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String body = reconcileResponseBody != null
                    ? reconcileResponseBody
                    : (reconcileResponseStatus >= 400 ? "boom" : "");
                respond(exchange, reconcileResponseStatus, body);
                return;
            }
            if (path.equals(SESSIONS_PATH)) {
                respond(exchange, 200, "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
                return;
            }
            // The detail GET — the only branch these tests actually rely on,
            // since it is what populates CheckoutTab#sessionDetail.
            respond(exchange, 200, "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\","
                + "\"items\":[" + String.join(",", sessionItemsJson) + "]}");
        });
    }

    /** Populates {@code tab.sessionDetail} the ordinary way, so {@link CheckoutTab#dispatchClaim} has a real session id to reconcile against. */
    private void primeActiveSessionDetail() {
        activeSessionServer(200, "{\"id\":\"" + SESSION_ID + "\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");
        claimSessionServer(sessionItemJson("placeholder", "minecraft:coal", null, List.of()));

        primeActiveSessionDetail(tab, background, renderThread);
    }

    /**
     * The close/reopen tests' twin of {@link #primeActiveSessionDetail()}:
     * populates a caller-supplied {@code CheckoutTab} instance's own {@code
     * sessionDetail} against the endpoints a prior call to the no-arg
     * overload already registered on the shared fake {@link #server} —
     * {@code HttpServer.createContext} throws if a context is registered
     * twice for the same path, so this deliberately does not re-register
     * them. This is what lets a test build a <em>second</em>, independent
     * {@code CheckoutTab} instance that nonetheless resolves the exact same
     * session id as {@link #tab} — the same session, seen through two
     * separate instances, exactly the shape a full screen close/reopen
     * produces in the real game (a fresh {@code VaultScreen} constructing a
     * fresh {@code CheckoutTab}, both looking at the one session the vault
     * knows about).
     */
    private void primeActiveSessionDetail(CheckoutTab targetTab, ManualExecutor targetBackground, ManualExecutor targetRenderThread) {
        targetTab.refreshSession(client);
        targetBackground.runNext();
        targetRenderThread.runNext();

        assertTrue(targetTab.claimAvailable(), "session detail must have loaded before a claim-flow test can dispatch anything");
    }

    private static Button claimButtonForTests() {
        return Button.builder(Component.literal("Claim"), b -> { }).bounds(0, 0, 200, 20).build();
    }

    /** A {@link CheckoutTab.ClaimDispatcher} fake reporting every dispatch's full expected count as confirmed — the ordinary, everything-lands case. */
    private static Map<CheckoutTab.ItemSpec, Long> confirmAll(List<CheckoutTab.GiveDispatch> dispatches) {
        Map<CheckoutTab.ItemSpec, Long> totals = new HashMap<>();
        for (CheckoutTab.GiveDispatch dispatch : dispatches) {
            totals.merge(dispatch.spec(), dispatch.count(), Long::sum);
        }
        return totals;
    }

    /**
     * Confirms only the dispatches whose {@link VaultApiClient.SessionItem}'s
     * canonical id is in {@code confirmedIds} — the shape every "one item
     * never confirms" style test below uses, standing in for whatever the
     * real cause would be (a full inventory, per {@code
     * sdd/command-confirmation-research.md} section 2, or a permission gap)
     * without needing to model actual Minecraft ground-item mechanics, the
     * same level of fidelity {@code ImportTab}/{@code ShopTab}'s own fakes
     * use for an unconfirmed removal.
     */
    private static CheckoutTab.ClaimDispatcher confirmOnly(String... confirmedIds) {
        List<String> ids = List.of(confirmedIds);
        return (dispatches, onConfirmedDeltas) -> {
            Map<CheckoutTab.ItemSpec, Long> deltas = new HashMap<>();
            for (CheckoutTab.GiveDispatch dispatch : dispatches) {
                if (ids.contains(dispatch.sessionItem().item().id())) {
                    deltas.merge(dispatch.spec(), dispatch.count(), Long::sum);
                }
            }
            onConfirmedDeltas.accept(deltas);
        };
    }

    /**
     * Holds {@link CheckoutTab.ClaimDispatcher#dispatchAndConfirm}'s callback
     * open until {@link #release} is called — proves the in-flight guard by
     * construction rather than by coincidence, the same shape {@code
     * ImportTabTest}/{@code ShopTabTest}'s own {@code HoldingConfirmingRemover}
     * take for their race-fix tests (per {@code
     * sdd/issues-76-78-race-fix-report.md}).
     */
    private static final class HoldingClaimDispatcher implements CheckoutTab.ClaimDispatcher {
        int callCount;
        List<CheckoutTab.GiveDispatch> lastDispatches;
        private Consumer<Map<CheckoutTab.ItemSpec, Long>> held;

        @Override
        public void dispatchAndConfirm(List<CheckoutTab.GiveDispatch> dispatches, Consumer<Map<CheckoutTab.ItemSpec, Long>> onConfirmedDeltas) {
            callCount++;
            lastDispatches = dispatches;
            held = onConfirmedDeltas;
        }

        void release(Map<CheckoutTab.ItemSpec, Long> deltas) {
            Consumer<Map<CheckoutTab.ItemSpec, Long>> callback = held;
            held = null;
            callback.accept(deltas);
        }
    }

    // ------------------------------------------------------------------
    // Issue #119: the vault must hear that a claim is starting before the
    // first give, or an interrupted claim in a session's first minute is
    // returned to Stored while the player holds the items.
    // ------------------------------------------------------------------

    private static final String CLAIM_PATH = SESSIONS_PATH + "/" + SESSION_ID + "/claim";

    /** Drains the claim call and then its render-thread continuation. */
    private void drainClaim() {
        background.runNext();
        renderThread.runNext();
    }

    private void claimServer(int status, List<String> requests) {
        server.createContext(CLAIM_PATH, exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, status, status == 200 ? "{\"claimed\":true}" : "boom");
        });
    }

    @Test
    void noGiveIsSentUntilTheVaultHasAcceptedTheClaim() {
        primeActiveSessionDetail();
        List<String> claims = new CopyOnWriteArrayList<>();
        claimServer(200, claims);
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            tab.claimFirst(client, SESSION_ID, button, () -> true, holding), button);

        assertEquals(0, holding.callCount, "nothing may be given before the session is claimed");
        assertTrue(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID));
        drainClaim();

        String claimId = PendingReconcileTracker.INSTANCE.claimIdFor(SESSION_ID);
        assertEquals(List.of("{\"claimId\":\"" + claimId + "\"}"), claims);
        assertEquals(1, holding.callCount, "the gives follow an accepted claim");
        holding.release(confirmAll(holding.lastDispatches));
        drainClose();
        assertEquals(1, reconcileRequests.size());
        assertTrue(reconcileRequests.getFirst().contains(claimId), reconcileRequests.getFirst());
    }

    @Test
    void aFailedClaimGivesNothingAndReleasesTheClaim() {
        primeActiveSessionDetail();
        claimServer(500, new CopyOnWriteArrayList<>());
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            tab.claimFirst(client, SESSION_ID, button, () -> true, holding), button);
        drainClaim();

        assertEquals(0, holding.callCount);
        assertEquals(0, reconcileRequests.size(), "the session stays open so the player can try again");
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID));
        assertTrue(button.active);
        assertTrue(tab.statusMessage().contains("nothing was given"), tab.statusMessage());
    }

    /**
     * A refused connection throws with a null message, unlike an HTTP error. It
     * must still count as a failed claim.
     */
    @Test
    void anUnreachableVaultAtClaimGivesNothing() throws IOException {
        primeActiveSessionDetail();
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, unreachable,
            tab.claimFirst(unreachable, SESSION_ID, button, () -> true, holding), button);
        drainClaim();

        assertEquals(0, holding.callCount);
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID));
        assertTrue(button.active);
    }

    @Test
    void aClaimOfAClosedSessionLocksTheClaimButton() {
        primeActiveSessionDetail();
        claimServer(404, new CopyOnWriteArrayList<>());
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            tab.claimFirst(client, SESSION_ID, button, () -> true, holding), button);
        drainClaim();

        assertEquals(0, holding.callCount);
        assertFalse(button.active);
        assertTrue(tab.statusMessage().contains("already closed"), tab.statusMessage());
    }

    @Test
    void leavingTheWorldDuringTheClaimGivesNothingAndReturnsTheItems() {
        primeActiveSessionDetail();
        claimServer(200, new CopyOnWriteArrayList<>());
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            tab.claimFirst(client, SESSION_ID, button, () -> false, holding), button);
        drainClaim();
        background.runNext(); // the release of the unclaimed session

        assertEquals(0, holding.callCount);
        assertEquals(1, reconcileRequests.size());
        assertFalse(reconcileRequests.getFirst().contains("row-1"), "nothing was given, so nothing is Consumed");
        assertTrue(reconcileRequests.getFirst().contains("\"claimId\":"), "the session was claimed, so its release needs the id");
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID));
    }

    /** Import and Sell ask {@link InventoryBusy} before they move anything. */
    @Test
    void aRunningClaimKeepsImportAndSellWaiting() {
        primeActiveSessionDetail();
        claimServer(200, new CopyOnWriteArrayList<>());
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();
        assertNull(InventoryBusy.running());

        tab.dispatchClaim(items, enchantments, false, client,
            tab.claimFirst(client, SESSION_ID, button, () -> true, holding), button);

        assertEquals("a claim", InventoryBusy.running());
    }

    // ------------------------------------------------------------------
    // A row bigger than an empty inventory is the one row that is split.
    // ------------------------------------------------------------------

    @Test
    void aRowTooBigToEverCarryIsGivenInPart() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 5000, List.of()));
        List<CheckoutTab.GiveDispatch> sent = new ArrayList<>();
        CheckoutTab.ClaimDispatcher emptyInventory = new CheckoutTab.ClaimDispatcher() {
            @Override
            public int emptySlots() {
                return 36;
            }

            @Override
            public void dispatchAndConfirm(
                List<CheckoutTab.GiveDispatch> dispatches, Consumer<Map<CheckoutTab.ItemSpec, Long>> onConfirmedDeltas
            ) {
                sent.addAll(dispatches);
                onConfirmedDeltas.accept(confirmAll(dispatches));
            }
        };

        tab.dispatchClaim(items, enchantments, false, client, emptyInventory, claimButtonForTests());
        drainClose();

        assertEquals(1, sent.size());
        assertEquals("give @s minecraft:coal 2304", sent.getFirst().command());
        assertTrue(reconcileRequests.getFirst().contains("{\"itemId\":\"row-1\",\"quantity\":2696}"),
            reconcileRequests.getFirst());
        assertTrue(tab.statusMessage().contains("split"), tab.statusMessage());
    }

    @Test
    void aRowThatWouldFitAnEmptyInventoryIsNeverSplit() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 2304, List.of()));
        RoomLimitedDispatcher tenSlots = new RoomLimitedDispatcher(10, 0);

        tab.dispatchClaim(items, enchantments, false, client, tenSlots, claimButtonForTests());

        assertEquals(List.of(), tenSlots.givenIds);
    }

    private static String consumed(String itemId) {
        return "{\"itemId\":\"" + itemId + "\",\"quantity\":0}";
    }

    private static String unconfirmed(String itemId) {
        return "{\"itemId\":\"" + itemId + "\",\"unconfirmed\":true}";
    }

    /** Two game windows on one session: only the first claim is accepted. */
    @Test
    void aSessionClaimedByAnotherWindowGivesNothing() {
        primeActiveSessionDetail();
        claimServer(409, new CopyOnWriteArrayList<>());
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            tab.claimFirst(client, SESSION_ID, button, () -> false, holding), button);
        drainClaim();

        assertEquals(0, holding.callCount);
        assertEquals(0, background.pendingCount(), "the other window's session must not be released");
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID));
        assertTrue(tab.statusMessage().contains("Another game window"), tab.statusMessage());
    }

    /** This 409 is not the Abandoned one: the items were not returned to the vault. */
    @Test
    void retryReconcileKeepsTheRecordWhenAnotherWindowHasClaimedTheSession() {
        primeActiveSessionDetail();
        PendingReconcileTracker.INSTANCE.recordFailure(SESSION_ID,
            List.of(new VaultApiClient.LiveItemState("row-1", null, 0L)));
        reconcileResponseStatus = 409;
        reconcileResponseBody = "session was claimed by another game client\n";
        Button retryButton = claimButtonForTests();

        tab.retryReconcile(client, retryButton);
        drainClose();

        assertTrue(tab.statusMessage().contains("Another game window"), tab.statusMessage());
        assertFalse(tab.statusMessage().contains("abandoned"), tab.statusMessage());
        assertTrue(retryButton.active);
        assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
    }

    // ------------------------------------------------------------------
    // Room in the inventory: /give drops what does not fit on the ground, so
    // a row that does not fit completely must never be sent.
    // ------------------------------------------------------------------

    /** Confirms everything it is given, with a limited number of free slots and room in held stacks. */
    private static final class RoomLimitedDispatcher implements CheckoutTab.ClaimDispatcher {
        int emptySlots;
        long mergeRoom;
        final List<String> givenIds = new ArrayList<>();

        RoomLimitedDispatcher(int emptySlots, long mergeRoom) {
            this.emptySlots = emptySlots;
            this.mergeRoom = mergeRoom;
        }

        @Override
        public int emptySlots() {
            return emptySlots;
        }

        @Override
        public long mergeRoom(CheckoutTab.GiveDispatch dispatch) {
            return mergeRoom;
        }

        @Override
        public void dispatchAndConfirm(List<CheckoutTab.GiveDispatch> dispatches, Consumer<Map<CheckoutTab.ItemSpec, Long>> onConfirmedDeltas) {
            for (CheckoutTab.GiveDispatch dispatch : dispatches) {
                givenIds.add(dispatch.sessionItem().item().id());
            }
            onConfirmedDeltas.accept(confirmAll(dispatches));
        }
    }

    @Test
    void rowsThatDoNotFitAreNotGivenAndNotReportedConsumed() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-a", "minecraft:diamond_sword", null, 1, List.of()),
            sessionItem("row-b", "minecraft:iron_sword", null, 1, List.of()));
        RoomLimitedDispatcher oneSlot = new RoomLimitedDispatcher(1, 0);

        tab.dispatchClaim(items, enchantments, false, client, oneSlot, claimButtonForTests());
        drainClose();

        assertEquals(List.of("row-a"), oneSlot.givenIds);
        assertEquals(1, reconcileRequests.size());
        assertFalse(reconcileRequests.getFirst().contains("row-b"), reconcileRequests.getFirst());
        assertTrue(tab.statusMessage().contains("1 did not fit"), tab.statusMessage());
    }

    /** The vault returns every session item it is not told about to Stored. */
    @Test
    void anItemWithAnUnknownEnchantmentStaysInTheVaultAndIsNamed() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-a", "minecraft:diamond_sword", null, 1, List.of("enchant:not_a_real_enchantment:2")),
            sessionItem("row-b", "minecraft:coal", null, 1, List.of()));
        RoomLimitedDispatcher roomy = new RoomLimitedDispatcher(9, 0);

        tab.dispatchClaim(items, enchantments, false, client, roomy, claimButtonForTests());
        drainClose();

        assertEquals(List.of("row-b"), roomy.givenIds);
        assertEquals(1, reconcileRequests.size());
        assertTrue(reconcileRequests.getFirst().contains("row-b"), reconcileRequests.getFirst());
        assertFalse(reconcileRequests.getFirst().contains("row-a"), reconcileRequests.getFirst());
        assertTrue(tab.statusMessage().contains("Iron Sword"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("stayed in the vault"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("\"not_a_real_enchantment\""), tab.statusMessage());
        assertFalse(tab.statusMessage().contains("unknown item id"), tab.statusMessage());
    }

    /** With nothing to give, the session still closes so that the item returns to the vault. */
    @Test
    void aSessionOfOnlyUnknownEnchantmentsIsClosedWithNothingReported() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-a", "minecraft:diamond_sword", null, 1, List.of("enchant:not_a_real_enchantment:2")));
        RoomLimitedDispatcher roomy = new RoomLimitedDispatcher(9, 0);

        tab.dispatchClaim(items, enchantments, false, client, roomy, claimButtonForTests());
        drainClose();

        assertEquals(List.of(), roomy.givenIds);
        assertEquals(1, reconcileRequests.size());
        assertFalse(reconcileRequests.getFirst().contains("row-a"), reconcileRequests.getFirst());
        assertTrue(tab.statusMessage().contains("stayed in the vault"), tab.statusMessage());
    }

    @Test
    void aFullInventoryClaimsNothing() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        RoomLimitedDispatcher full = new RoomLimitedDispatcher(0, 0);
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client, full, button);

        assertEquals(List.of(), full.givenIds);
        assertEquals(0, reconcileRequests.size(), "the session stays open for another try");
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID));
        assertTrue(button.active);
        assertTrue(tab.statusMessage().contains("nothing was claimed"), tab.statusMessage());
    }

    /** 40 + 40 coal needs two slots, and the 48 left over in the second one still takes a third row. */
    @Test
    void roomIsAllocatedCumulativelyAcrossRows() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-1", "minecraft:coal", null, 40, List.of()),
            sessionItem("row-2", "minecraft:coal", null, 40, List.of()),
            sessionItem("row-3", "minecraft:diamond_sword", null, 1, List.of()),
            sessionItem("row-4", "minecraft:coal", null, 48, List.of()));
        RoomLimitedDispatcher twoSlots = new RoomLimitedDispatcher(2, 0);

        tab.dispatchClaim(items, enchantments, false, client, twoSlots, claimButtonForTests());
        drainClose();

        assertEquals(List.of("row-1", "row-2", "row-4"), twoSlots.givenIds);
    }

    @Test
    void roomInAHeldStackCountsOnlyOnce() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-1", "minecraft:coal", null, 10, List.of()),
            sessionItem("row-2", "minecraft:coal", null, 10, List.of()));
        RoomLimitedDispatcher partStack = new RoomLimitedDispatcher(0, 15);

        tab.dispatchClaim(items, enchantments, false, client, partStack, claimButtonForTests());
        drainClose();

        assertEquals(List.of("row-1"), partStack.givenIds);
    }

    @Test
    void anInventoryThatFillsUpDuringTheVaultCallGivesNothingAndReturnsTheItems() {
        primeActiveSessionDetail();
        claimServer(200, new CopyOnWriteArrayList<>());
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        RoomLimitedDispatcher room = new RoomLimitedDispatcher(1, 0);
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            tab.claimFirst(client, SESSION_ID, button, () -> true, room), button);
        room.emptySlots = 0;
        drainClaim();
        background.runNext(); // the release of the session

        assertEquals(List.of(), room.givenIds);
        assertEquals(1, reconcileRequests.size());
        assertFalse(reconcileRequests.getFirst().contains("row-1"), reconcileRequests.getFirst());
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID));
        assertFalse(button.active);
    }

    /** The normal case: every claimed item confirms, and reconcile reports every one of them Consumed. */
    @Test
    void aNormalClaimConfirmsEveryItemAndReconcilesReportingAllConsumed() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-a", "minecraft:diamond_sword", null, 1, List.of()),
            sessionItem("row-b", "minecraft:iron_sword", 0.5, 1, List.of()));
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            (dispatches, onConfirmedDeltas) -> onConfirmedDeltas.accept(confirmAll(dispatches)), button);
        drainClose();

        assertEquals(1, reconcileRequests.size());
        String body = reconcileRequests.getFirst();
        assertTrue(body.contains("row-a"), body);
        assertTrue(body.contains("row-b"), body);
        assertFalse(button.active, "the button must be locked out after a successful claim");
        assertEquals("Claimed — vault session closed", button.getMessage().getString());
        assertTrue(tab.statusMessage().contains("2 confirmed"), tab.statusMessage());
        assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "a successful reconcile must not leave a pending retry entry behind");
    }

    /** The full-inventory / permission-gap case: the item that never confirms is not reported Consumed, but the other item still is. */
    @Test
    void anItemThatNeverConfirmsIsNotMarkedConsumedButTheOtherItemStillIs() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-a", "minecraft:diamond_sword", null, 1, List.of()),
            sessionItem("row-b", "minecraft:iron_sword", null, 1, List.of()));
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client, confirmOnly("row-a"), button);
        drainClose();

        assertEquals(1, reconcileRequests.size());
        String body = reconcileRequests.getFirst();
        assertTrue(body.contains(consumed("row-a")), body);
        assertTrue(body.contains(unconfirmed("row-b")),
            "an item whose give never confirmed must be reported unconfirmed, not Consumed or left to go back: " + body);
        assertTrue(tab.statusMessage().contains("1 confirmed"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("could not be confirmed"), tab.statusMessage());
    }

    /**
     * Two rows share a native id (both {@code minecraft:diamond_sword}) but
     * are physically distinct — one enchanted, one not. Confirming only the
     * plain one's spec must never spill over and also confirm the enchanted
     * one, which a native-id-only match would risk.
     */
    @Test
    void itemsSharingANativeIdButDifferentSpecificsAreConfirmedIndependently() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-enchanted", "minecraft:diamond_sword", null, 1, List.of("enchant:sharpness:5")),
            sessionItem("row-plain", "minecraft:diamond_sword", null, 1, List.of()));
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client, confirmOnly("row-plain"), button);
        drainClose();

        String body = reconcileRequests.getFirst();
        assertTrue(body.contains(consumed("row-plain")), body);
        assertTrue(body.contains(unconfirmed("row-enchanted")),
            "a different item spec sharing the native id must never be conflated with the confirmed one: " + body);
    }

    /** Two rows that are genuinely identical (same native id, same durability, same enchantments) and both confirm — the cumulative-count case. */
    @Test
    void genuinelyIdenticalItemsBothConfirmWhenTheCumulativeCountCoversBoth() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-1", "minecraft:coal", null, 1, List.of()),
            sessionItem("row-2", "minecraft:coal", null, 1, List.of()));
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client,
            (dispatches, onConfirmedDeltas) -> onConfirmedDeltas.accept(confirmAll(dispatches)), button);
        drainClose();

        String body = reconcileRequests.getFirst();
        assertTrue(body.contains("row-1"), body);
        assertTrue(body.contains("row-2"), body);
        assertTrue(tab.statusMessage().contains("2 confirmed"), tab.statusMessage());
    }

    /**
     * Two genuinely identical rows, but only one physical copy's worth of
     * count actually landed (e.g. the inventory went full partway through).
     * Since the items are truly fungible, exactly one of the two rows must
     * be marked Consumed — it does not matter which — never both, and never
     * neither.
     */
    @Test
    void genuinelyIdenticalItemsConfirmOnlyAsManyRowsAsTheCumulativeCountCovers() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-1", "minecraft:coal", null, 1, List.of()),
            sessionItem("row-2", "minecraft:coal", null, 1, List.of()));
        Button button = claimButtonForTests();
        CheckoutTab.ClaimDispatcher onlyOneUnitConfirms = (dispatches, onConfirmedDeltas) -> {
            Map<CheckoutTab.ItemSpec, Long> deltas = new HashMap<>();
            deltas.put(dispatches.getFirst().spec(), 1L);
            onConfirmedDeltas.accept(deltas);
        };

        tab.dispatchClaim(items, enchantments, false, client, onlyOneUnitConfirms, button);
        drainClose();

        String body = reconcileRequests.getFirst();
        boolean row1 = body.contains(consumed("row-1"));
        boolean row2 = body.contains(consumed("row-2"));
        assertNotEquals(row1, row2, "exactly one of the two interchangeable rows must be Consumed, never both or neither: " + body);
        assertTrue(tab.statusMessage().contains("1 confirmed"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("could not be confirmed"), tab.statusMessage());
    }

    /**
     * The race this whole guard exists for: a second claim attempt (a
     * rebuild handing the player a fresh button, per {@link
     * CheckoutTab#addClaimButton}) while the first is still genuinely
     * waiting on its confirmation. Uses {@link HoldingClaimDispatcher} —
     * which does not answer synchronously — so this proves the refusal by
     * construction (the first dispatcher call is provably still open when
     * the second attempt is made) rather than by a coincidence that would
     * have passed even with no guard at all.
     */
    @Test
    void aSecondClaimAttemptIsRefusedWhileTheFirstIsStillInItsConfirmationWindow() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button firstButton = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client, holding, firstButton);

        assertEquals(1, holding.callCount, "the first claim must have dispatched");
        assertFalse(firstButton.active, "the button must be disabled the instant dispatch starts, before the first give lands");
        assertEquals(0, reconcileRequests.size(), "reconcile must not run until the confirmation pass settles");

        // Simulates a rebuild mid-run: a fresh button and a fresh dispatcher,
        // exactly what VaultScreen.switchTo produces when the player tab
        // switches away and back while the first claim is still pending.
        Button secondButton = claimButtonForTests();
        AtomicInteger secondDispatchCount = new AtomicInteger();
        CheckoutTab.ClaimDispatcher secondDispatcher = (dispatches, onConfirmedDeltas) -> secondDispatchCount.incrementAndGet();

        tab.dispatchClaim(items, enchantments, false, client, secondDispatcher, secondButton);

        assertEquals(0, secondDispatchCount.get(),
            "a second claim must be refused before it ever dispatches a single give a second time");
        assertTrue(tab.statusMessage().contains("already in progress"), tab.statusMessage());
        assertTrue(secondButton.active, "the button that lost the race is left untouched, matching ShopTab's own convention");
        assertEquals(0, reconcileRequests.size(), "the refused attempt must not have reached reconcile either");

        // Only now does the ORIGINAL run's confirmation settle -- it must
        // complete normally, and the dispatcher must never have been invoked
        // a second time for it.
        holding.release(confirmAll(holding.lastDispatches));
        drainClose();

        assertEquals(1, reconcileRequests.size(), "only the original claim may ever reach reconcile");
        assertTrue(reconcileRequests.getFirst().contains("row-1"));
        assertEquals(1, holding.callCount, "the dispatcher backing the original run must never be invoked twice");
    }

    /**
     * {@link PendingReconcileTracker}'s retry-without-resend contract,
     * pinned against the new confirmed-only {@code claimedStates}: a claim
     * where one item never confirms and the reconcile call itself then
     * fails must record only the confirmed item, and a later successful
     * retry must reconcile that same confirmed-only list without ever
     * touching a {@link CheckoutTab.ClaimDispatcher} again (retryReconcile
     * has no reference to one at all — by construction, not merely by
     * omission in this test).
     */
    @Test
    void pendingReconcileTrackerRetriesTheConfirmedOnlyListWithoutResendingGives() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(
            sessionItem("row-a", "minecraft:diamond_sword", null, 1, List.of()),
            sessionItem("row-b", "minecraft:iron_sword", null, 1, List.of()));
        Button button = claimButtonForTests();
        reconcileResponseStatus = 500;

        tab.dispatchClaim(items, enchantments, false, client, confirmOnly("row-a"), button);
        drainClose();

        assertEquals(1, reconcileRequests.size(), "the failed attempt still reached reconcile exactly once");
        String firstBody = reconcileRequests.getFirst();
        assertTrue(firstBody.contains(consumed("row-a")), firstBody);
        assertTrue(firstBody.contains(unconfirmed("row-b")), firstBody);
        assertEquals("Claim sent", button.getMessage().getString(),
            "a failed reconcile must not falsely claim the session closed");

        List<VaultApiClient.LiveItemState> pending = PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID);
        assertNotNull(pending, "a failed reconcile after a successful send must record a pending retry");
        assertEquals(2, pending.size(), "every item a give was sent for is recorded");
        assertEquals("row-a", pending.getFirst().itemId());
        assertEquals(Boolean.TRUE, pending.get(1).unconfirmed());

        reconcileResponseStatus = 200;
        Button retryButton = claimButtonForTests();

        tab.retryReconcile(client, retryButton);
        drainClose();

        assertEquals(2, reconcileRequests.size(), "the retry must reach reconcile again, and only reconcile");
        String retryBody = reconcileRequests.get(1);
        assertTrue(retryBody.contains(consumed("row-a")), retryBody);
        assertTrue(retryBody.contains(unconfirmed("row-b")), "a retry must still say the item never confirmed: " + retryBody);
        assertFalse(retryButton.active);
        assertEquals("Claimed — vault session closed", retryButton.getMessage().getString());
        assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "a successful retry must clear the pending entry");
        // Issue #83's close/reopen follow-up: a genuine reconcile failure
        // must still land in exactly the pre-existing "needs a retry" state
        // -- present in the failure map, absent from the in-flight set --
        // never the new "claim in progress" state, since nothing is still
        // running by the time finishClaim (and this whole retry) has
        // returned. See PendingReconcileTracker.clearClaimInFlight's javadoc
        // for the composition argument this pins.
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID),
            "a finished run -- successful or failed -- must never be left reading as still in flight");
    }

    // ------------------------------------------------------------------
    // Should-fix batch C, #106: retryReconcile must treat the vault's now-
    // distinct 409 (Abandoned) and 404 (genuinely gone) Reconcile answers
    // (Task 3 Should-fix #4) as permanently terminal, not as just another
    // transient failure worth leaving the retry button active for. Both
    // tests below prime a genuine pending entry the same way the 200-case
    // test above does (an initial reconcile failure via reconcileResponseStatus),
    // then answer the retry with the status code under test.
    // ------------------------------------------------------------------

    /**
     * This 409 means the vault's abandon sweeper already swept this session to
     * {@code Abandoned} and none of its items is still {@code Locked} for this
     * report to settle — nothing is left for any retry to reconcile, ever. Before #106 this fell
     * into the same generic failure branch as a genuinely transient error:
     * the button stayed active and the raw {@code vault API error 409} sat
     * on the status line, inviting the player to press "Retry" forever
     * against a session that could never succeed.
     *
     * <p>Task 14: the vault's 409 turned out to be overloaded across two
     * unrelated handlers ({@code writeSessionAbandonedConflict} vs. {@code
     * writeSessionStateError}, both 409), so this test now sets {@code
     * reconcileResponseBody} to the exact JSON {@code
     * writeSessionAbandonedConflict} sends — the real signal {@link
     * CheckoutTab} now checks — rather than relying on the fixture's generic
     * {@code "boom"} placeholder body. See {@code
     * retryReconcileTreatsANonAbandoned409ItemStateConflictAsATransientRetryableState}
     * below for the sibling case this distinction exists to catch.
     */
    @Test
    void retryReconcileTreatsAnAbandoned409AsATerminalNothingToRetryState() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        Button button = claimButtonForTests();
        reconcileResponseStatus = 500;

        tab.dispatchClaim(items, enchantments, false, client,
            (dispatches, onConfirmedDeltas) -> onConfirmedDeltas.accept(confirmAll(dispatches)), button);
        drainClose();

        assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "the initial failed reconcile must have recorded a pending retry");

        reconcileResponseStatus = 409;
        reconcileResponseBody = "{\"error\":\"session was abandoned and can no longer be reconciled\",\"id\":\"" + SESSION_ID + "\"}";
        Button retryButton = claimButtonForTests();

        tab.retryReconcile(client, retryButton);
        drainClose();

        assertEquals(2, reconcileRequests.size(), "the retry must still have reached reconcile exactly once more");
        assertFalse(retryButton.active, "a 409 (Abandoned) can never be retried into success -- the button must lock");
        assertEquals("Nothing to retry — already closed", retryButton.getMessage().getString());
        assertTrue(tab.statusMessage().toLowerCase().contains("abandoned"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("nothing left to retry"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("Keep what you received"), tab.statusMessage());
        assertFalse(tab.statusMessage().contains("vault API error"),
            "a terminal 409 must show a clear message, not the raw vault error text: " + tab.statusMessage());
        assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "a terminal 409 has nothing left to retry, so the pending entry must be cleared just like a success");
    }

    /**
     * Task 14: the vault's Reconcile 409 is overloaded. {@code
     * writeSessionAbandonedConflict} (the case the test above covers) is
     * genuinely terminal, but {@code writeSessionStateError} answers with
     * the very same HTTP status code for a completely different, non-
     * terminal reason — {@code sql.ErrNoRows} on an item-state update,
     * meaning one or more items are no longer checked out while the session
     * itself is left {@code Active} (see {@code
     * TestReconcileRollsBackWhenAnItemIsNoLongerCheckedOut} on the vault
     * side, which asserts both {@code 409} and {@code Status == "Active"}
     * for exactly this response). Before this fix, {@link CheckoutTab}
     * could not tell this apart from the genuine Abandoned 409 and would
     * incorrectly clear the pending entry and lock the button with "Nothing
     * to retry", even though the session is still alive and a later retry
     * might succeed once the item-state mismatch resolves.
     *
     * <p>{@code writeSessionStateError}'s conflict branch answers via plain
     * {@code http.Error(w, "one or more items are no longer checked out",
     * http.StatusConflict)} — plain text, not JSON, so it carries no quoted
     * {@code "error"} key and can never match {@link
     * CheckoutTab}'s Abandoned-body check. This test sets {@code
     * reconcileResponseBody} to exactly that plain-text form and asserts the
     * 409 is treated as an ordinary transient failure: the button stays
     * active, the pending entry is not cleared, and the raw warning text
     * (not "Nothing to retry") is shown — the same bucket a plain 500 falls
     * into.
     */
    @Test
    void retryReconcileTreatsANonAbandoned409ItemStateConflictAsATransientRetryableState() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        Button button = claimButtonForTests();
        reconcileResponseStatus = 500;

        tab.dispatchClaim(items, enchantments, false, client,
            (dispatches, onConfirmedDeltas) -> onConfirmedDeltas.accept(confirmAll(dispatches)), button);
        drainClose();

        assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "the initial failed reconcile must have recorded a pending retry");

        reconcileResponseStatus = 409;
        reconcileResponseBody = "one or more items are no longer checked out\n";
        Button retryButton = claimButtonForTests();

        tab.retryReconcile(client, retryButton);
        drainClose();

        assertEquals(2, reconcileRequests.size(), "the retry must still have reached reconcile exactly once more");
        assertTrue(retryButton.active,
            "a non-Abandoned 409 (item-state conflict) is not terminal -- the session is still Active, so the button must stay active");
        assertNotEquals("Nothing to retry — already closed", retryButton.getMessage().getString(),
            "this 409 must not be mistaken for the genuine Abandoned case");
        assertFalse(tab.statusMessage().contains("Nothing to retry"),
            "a non-terminal 409 must not show the terminal Abandoned message: " + tab.statusMessage());
        assertTrue(tab.statusMessage().contains("vault API error 409"),
            "a non-terminal 409 falls into the generic transient bucket, which shows closeSession's raw warning text: "
                + tab.statusMessage());
        assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "a non-terminal 409 must leave the pending entry in place so a later retry can still be attempted");
    }

    /**
     * A 404 now means the session record itself no longer exists at all —
     * Task 3's remapping moved "already Reconciled" and "Abandoned" to their
     * own 200/409 responses, so a plain 404 can no longer mean either of
     * those. Retrying against a session the vault has no record of can never
     * succeed either, so this is the other terminal case #106 asks for: one
     * clear "this session no longer exists" state instead of an infinite
     * retry loop.
     */
    @Test
    void retryReconcileTreatsAGenuinely404GoneSessionAsATerminalState() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        Button button = claimButtonForTests();
        reconcileResponseStatus = 500;

        tab.dispatchClaim(items, enchantments, false, client,
            (dispatches, onConfirmedDeltas) -> onConfirmedDeltas.accept(confirmAll(dispatches)), button);
        drainClose();

        assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "the initial failed reconcile must have recorded a pending retry");

        reconcileResponseStatus = 404;
        reconcileResponseBody = "session not found\n";
        Button retryButton = claimButtonForTests();

        tab.retryReconcile(client, retryButton);
        drainClose();

        assertEquals(2, reconcileRequests.size(), "the retry must still have reached reconcile exactly once more");
        assertFalse(retryButton.active, "a genuinely gone (404) session can never be retried into success -- the button must lock");
        assertEquals("Session no longer exists", retryButton.getMessage().getString());
        assertTrue(tab.statusMessage().contains("no longer exists"), tab.statusMessage());
        assertTrue(tab.statusMessage().contains("cannot be retried"), tab.statusMessage());
        assertFalse(tab.statusMessage().contains("vault API error"),
            "a terminal 404 must show a clear message, not the raw vault error text: " + tab.statusMessage());
        assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "a terminal 404 has nothing left to retry, so the pending entry must be cleared just like a success");
    }

    /** A proxy can answer 404 for a vault that is only restarting. */
    @Test
    void a404ThatIsNotTheVaultsOwnKeepsTheRetry() {
        primeActiveSessionDetail();
        PendingReconcileTracker.INSTANCE.recordFailure(SESSION_ID,
            List.of(new VaultApiClient.LiveItemState("row-1", null, 0L)));
        reconcileResponseStatus = 404;
        reconcileResponseBody = "404 page not found\n";
        Button retryButton = claimButtonForTests();

        tab.retryReconcile(client, retryButton);
        drainQueued();

        assertEquals(1, reconcileRequests.size());
        assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
        assertTrue(retryButton.active, "the player must be able to try again");
        assertFalse(tab.statusMessage().contains("no longer exists"), tab.statusMessage());
    }

    @Test
    void aSessionWhoseItemsWereAlreadyGivenIsNotClaimedAgain() {
        primeActiveSessionDetail();
        PendingReconcileTracker.INSTANCE.recordFailure(SESSION_ID,
            List.of(new VaultApiClient.LiveItemState("row-1", null, 0L)));
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client, holding, button);

        assertEquals(0, holding.callCount);
        assertFalse(button.active);
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID));
        assertNotNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID));
        assertTrue(tab.statusMessage().contains("already given"), tab.statusMessage());
    }

    private void drainQueued() {
        while (background.pendingCount() > 0 || renderThread.pendingCount() > 0) {
            (background.pendingCount() > 0 ? background : renderThread).runNext();
        }
    }

    // ------------------------------------------------------------------
    // Issue #83's close/reopen follow-up: PendingReconcileTracker's new
    // claim-in-flight marker, which is what closes the gap claimRunInFlight
    // (a per-instance field) cannot: a full screen close/reopen hands the
    // player a genuinely different CheckoutTab instance, whose own
    // claimRunInFlight starts false, unaware that a claim dispatched by a
    // DIFFERENT instance against the SAME session is still pending. See
    // sdd/issue-83-close-reopen-fix-brief.md and this class's own
    // aSecondClaimAttemptIsRefusedWhileTheFirstIsStillInItsConfirmationWindow
    // above, which covers the already-closed same-instance case this new
    // section deliberately does not repeat.
    // ------------------------------------------------------------------

    /**
     * The close/reopen scenario itself, reproduced with two genuinely
     * independent {@code CheckoutTab} instances (not the same instance
     * rebuilt — that is
     * {@link #aSecondClaimAttemptIsRefusedWhileTheFirstIsStillInItsConfirmationWindow}'s
     * job, and it is left completely unchanged by this pass, still passing,
     * still exercising only {@code claimRunInFlight}). Both instances are
     * primed against the exact same fake vault session id ({@link
     * #SESSION_ID}), exactly like a fresh {@code VaultScreen}/{@code
     * CheckoutTab} pair constructed by a real close/reopen would resolve the
     * same still-{@code Active} session the first instance's claim has not
     * finished closing yet.
     *
     * <p>Uses {@link HoldingClaimDispatcher} for the first instance's claim,
     * exactly like the same-instance test above, so this proves the second
     * instance is refused <em>while the first is still genuinely
     * unconfirmed</em> — a provable fact about the test's construction, not
     * an assumption about timing.
     */
    @Test
    void aFreshInstanceCannotStartAClaimWhileADifferentInstancesClaimIsStillPending() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button firstButton = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client, holding, firstButton);

        assertEquals(1, holding.callCount, "the first (original) instance's claim must have dispatched");
        assertEquals(0, reconcileRequests.size(), "reconcile must not run until the first instance's confirmation pass settles");

        // A genuinely different CheckoutTab instance -- its own fields, its
        // own claimRunInFlight starting false -- primed against the exact
        // same session id, exactly what a full screen close/reopen hands the
        // player while the original instance's claim is still pending.
        ManualExecutor secondBackground = new ManualExecutor();
        ManualExecutor secondRenderThread = new ManualExecutor();
        CheckoutTab secondInstanceTab = new CheckoutTab(secondBackground, secondRenderThread);
        primeActiveSessionDetail(secondInstanceTab, secondBackground, secondRenderThread);

        Button secondButton = claimButtonForTests();
        AtomicInteger secondDispatchCount = new AtomicInteger();
        CheckoutTab.ClaimDispatcher secondDispatcher = (dispatches, onConfirmedDeltas) -> secondDispatchCount.incrementAndGet();

        secondInstanceTab.dispatchClaim(items, enchantments, false, client, secondDispatcher, secondButton);

        assertEquals(0, secondDispatchCount.get(),
            "a different, independent instance must be refused before it ever dispatches a single give for the same session");
        assertTrue(secondInstanceTab.statusMessage().contains("already in progress"), secondInstanceTab.statusMessage());
        assertEquals(0, reconcileRequests.size(), "the refused second-instance attempt must not have reached reconcile either");

        // The ORIGINAL instance's own claim must still complete normally,
        // exactly once, once its confirmation finally settles -- proving the
        // refusal above did not corrupt or double up the original run.
        holding.release(confirmAll(holding.lastDispatches));
        drainClose();

        assertEquals(1, reconcileRequests.size(), "only the original instance's claim may ever reach reconcile");
        assertTrue(reconcileRequests.getFirst().contains("row-1"));
        assertEquals(1, holding.callCount, "the dispatcher backing the original instance's run must never be invoked twice");
    }

    /**
     * Verified not a tautology: with the cross-instance {@code
     * PendingReconcileTracker.INSTANCE.isClaimInFlight(sessionId)} check
     * removed from {@code dispatchClaim}'s guard condition (leaving only
     * {@code claimRunInFlight}, i.e. exactly this pass's starting point),
     * this test fails at the {@code secondDispatchCount.get()} assertion —
     * confirmed by hand before writing this comment: the second, independent
     * instance's own {@code claimRunInFlight} is {@code false} (it has never
     * dispatched anything), so nothing stops its {@code dispatchClaim} call
     * from reaching the dispatcher, and {@code secondDispatchCount} reads
     * {@code 1} instead of the required {@code 0}. This is the same rigor
     * the sibling race-fix report and issue #83's own first pass applied to
     * their own new "holding" tests.
     */
    @Test
    void theInFlightMarkerClearsOnceTheOriginalClaimFinishesSoALaterClaimIsNotIncorrectlyBlocked() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        Button button = claimButtonForTests();

        // An ordinary, non-holding claim: dispatchAndConfirm answers
        // synchronously, so dispatchClaim runs start to finish -- including
        // finishClaim's unconditional cleanup -- within this one call.
        tab.dispatchClaim(items, enchantments, false, client,
            (dispatches, onConfirmedDeltas) -> onConfirmedDeltas.accept(confirmAll(dispatches)), button);
        drainClose();

        assertEquals(1, reconcileRequests.size(), "the first claim must have completed and reconciled");
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID),
            "finishClaim must clear the cross-instance in-flight marker once the run genuinely finishes, "
                + "the same unconditional guarantee claimRunInFlight itself already has");

        // A later claim, from a brand-new instance (the same close/reopen
        // shape the test above proves gets refused WHILE the earlier run is
        // still pending), must proceed normally now that the earlier run has
        // genuinely finished -- the marker must not have been left stuck.
        ManualExecutor laterBackground = new ManualExecutor();
        ManualExecutor laterRenderThread = new ManualExecutor();
        CheckoutTab laterTab = new CheckoutTab(laterBackground, laterRenderThread);
        primeActiveSessionDetail(laterTab, laterBackground, laterRenderThread);

        Button laterButton = claimButtonForTests();
        AtomicInteger laterDispatchCount = new AtomicInteger();
        CheckoutTab.ClaimDispatcher laterDispatcher = (dispatches, onConfirmedDeltas) -> {
            laterDispatchCount.incrementAndGet();
            onConfirmedDeltas.accept(confirmAll(dispatches));
        };

        laterTab.dispatchClaim(items, enchantments, false, client, laterDispatcher, laterButton);
        laterBackground.runNext();
        laterRenderThread.runNext();

        assertEquals(1, laterDispatchCount.get(),
            "a later claim, once the earlier one has genuinely finished, must not be incorrectly refused");
        assertFalse(laterTab.statusMessage().contains("already in progress"), laterTab.statusMessage());
        assertEquals(2, reconcileRequests.size(), "the later claim must have reached reconcile normally, not been refused");
    }

    // ------------------------------------------------------------------
    // B4: finishClaim must reconcile/record its PendingReconcileTracker
    // bookkeeping off the sessionId dispatchClaim captured at the top of its
    // own run, not the live sessionDetail field -- applyOutcome can null
    // sessionDetail out from under a run still waiting on its own
    // confirmation (a tab-switch-triggered refresh whose getActiveSession
    // call fails lands here -- see anUnreachableVaultLandsOnTheStatusOnlyViewOnceDrained
    // above for the same production path driven in isolation), and before
    // this fix that silently skipped both the reconcile attempt
    // (closeSession's own guard) and the failure recording (the
    // sent > 0 && ... guard around recordFailure/clear) -- leaving the
    // session Active and the tracker completely empty for a claim whose
    // gives had already landed, with no warning shown either.
    // ------------------------------------------------------------------

    /**
     * Reproduces the brief's exact failure scenario: a claim is genuinely
     * still confirming ({@link HoldingClaimDispatcher} never answers on its
     * own) when the player switches tabs and back, triggering a fresh
     * {@link CheckoutTab#refreshSession} whose {@code getActiveSession}
     * lookup fails against an unreachable vault -- landing on {@code
     * applyOutcome}'s failure branch, which nulls {@link
     * CheckoutTab#sessionDetail}. The original claim's own confirmation then
     * settles. Before B4, {@code finishClaim}'s reconcile/failure-recording
     * guard read that now-null field instead of the {@code sessionId}
     * {@code dispatchClaim} captured, so {@code closeSession} returned
     * {@code false} without attempting reconcile at all and the failure
     * record was never written either -- only {@code clearClaimInFlight}
     * (unconditional, and already using the captured id even before this
     * fix) ran, removing the one marker that had been protecting the
     * session and leaving it Active with nothing tracked.
     */
    @Test
    void finishClaimReconcilesOffTheCapturedSessionIdEvenWhenSessionDetailGoesNullMidRun() throws IOException {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();

        tab.dispatchClaim(items, enchantments, false, client, holding, button);
        assertEquals(1, holding.callCount, "the claim must have dispatched");
        assertEquals(0, reconcileRequests.size(), "reconcile must not run until the confirmation pass settles");

        // Simulates the tab-switch-triggered refresh failure landing mid-claim:
        // a fresh refreshSession call against an unreachable vault fails, and
        // applyOutcome's failure branch nulls sessionDetail -- the same
        // production path anUnreachableVaultLandsOnTheStatusOnlyViewOnceDrained
        // drives in isolation, here interleaved with a still-pending claim.
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");
        tab.refreshSession(unreachable);
        background.runNext();
        renderThread.runNext();
        assertFalse(tab.claimAvailable(), "sessionDetail must have gone null for this to be a real reproduction");

        // Only now does the ORIGINAL claim's confirmation settle -- after
        // sessionDetail is already null.
        holding.release(confirmAll(holding.lastDispatches));
        drainClose();

        assertEquals(1, reconcileRequests.size(),
            "finishClaim must still reconcile off the sessionId captured at dispatch even though sessionDetail "
                + "is now null -- before B4 this silently skipped reconcile entirely");
        assertTrue(reconcileRequests.getFirst().contains("row-1"));
        assertNull(PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID),
            "a successful reconcile must clear any pending entry -- proving recordFailure/clear ran off the "
                + "captured id, not the (now null) live sessionDetail");
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID),
            "the run must not still read as in flight once it has genuinely finished");
    }

    /**
     * The failure-recording half of the same fix: when {@link
     * #sessionDetail} has gone null mid-run <em>and</em> the reconcile
     * itself then fails (a doubly-unlucky vault), the confirmed items must
     * still be recorded for {@link PendingReconcileTracker#recordFailure}'s
     * retry — not silently dropped the way the {@code sessionDetail != null}
     * guard used to drop them.
     */
    @Test
    void aFailedReconcileIsStillRecordedWhenSessionDetailGoesNullMidRun() throws IOException {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        HoldingClaimDispatcher holding = new HoldingClaimDispatcher();
        Button button = claimButtonForTests();
        reconcileResponseStatus = 500;

        tab.dispatchClaim(items, enchantments, false, client, holding, button);

        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        VaultApiClient unreachable = new VaultApiClient("http://localhost:" + deadPort, "test-token");
        tab.refreshSession(unreachable);
        background.runNext();
        renderThread.runNext();
        assertFalse(tab.claimAvailable());

        holding.release(confirmAll(holding.lastDispatches));
        drainClose();

        assertEquals(1, reconcileRequests.size(), "the reconcile attempt itself must still have been made");
        List<VaultApiClient.LiveItemState> pending = PendingReconcileTracker.INSTANCE.pendingClaimedStates(SESSION_ID);
        assertNotNull(pending,
            "a failed reconcile must still be recorded for retry even though sessionDetail went null mid-run -- "
                + "before B4 the sent > 0 && sessionDetail != null guard silently dropped this");
        assertEquals("row-1", pending.getFirst().itemId());
        assertFalse(PendingReconcileTracker.INSTANCE.isClaimInFlight(SESSION_ID),
            "a finished run -- successful or failed -- must never still read as in flight");
    }

    // ------------------------------------------------------------------
    // Layout budget
    // ------------------------------------------------------------------

    /**
     * Rows have to fit between the control line and the strip reserved for
     * "Back to Game", with room left for the status line — which on this tab
     * carries whole {@code VaultApiException} messages and so wraps.
     */
    @Test
    void rowCapacityLeavesRoomForTheStatusLineAndTheCloseButton() {
        // 64 (first row) + 6*20 (rows) + 34 (reserved) = 218 -> 6 rows fit, 4 offered.
        assertEquals(4, CheckoutTab.rowCapacity(218));
        assertEquals(0, CheckoutTab.rowCapacity(100), "a window too short offers no rows");
        assertEquals(0, CheckoutTab.rowCapacity(0), "and a degenerate height must not go negative");
    }

    /**
     * The control line sits in the gap between the tab bar (bottom edge y=40)
     * and the first row, and must clear the scrollbar gutter on the narrowest
     * window Minecraft's GUI scaling produces. Collisions here are only visible
     * while playing, which is exactly what makes them worth pinning.
     */
    @Test
    void theStartButtonFitsBetweenTheTabBarAndTheRows() {
        assertTrue(CheckoutTab.controlLineTop() >= 40, "the control line must clear the tab bar");
        assertTrue(CheckoutTab.controlLineBottom() <= CheckoutTab.rowStartY(),
            "and must sit entirely above the first row");
        assertTrue(CheckoutTab.startButtonRight() <= ScrollWindow.left(320),
            "the start button must not reach into the scrollbar gutter at the minimum GUI-scaled width");
    }

    /**
     * The tier explanation shares that line, so it has to clear the start button
     * on one side and the scrollbar gutter on the other — a collision only
     * visible while playing, on the narrowest window Minecraft's GUI scaling
     * produces.
     */
    @Test
    void theTierExplanationSitsBesideTheStartButtonWithoutCollidingWithEither() {
        assertTrue(CheckoutTab.tierHelpLeft() >= CheckoutTab.startButtonRight(),
            "the tier button must start after the start button ends");
        assertTrue(CheckoutTab.tierHelpRight() <= ScrollWindow.left(320),
            "and must not reach into the scrollbar gutter at the minimum GUI-scaled width");
        assertEquals(CheckoutTab.controlLineBottom(), CheckoutTab.controlLineTop() + TierHelp.HEIGHT,
            "and shares the control line's height, so it cannot overhang the first row");
    }

    @Test
    void onAServerThatDoesTheVaultWorkNothingIsClaimedOrGiven() {
        primeActiveSessionDetail();
        List<VaultApiClient.SessionItem> items = List.of(sessionItem("row-1", "minecraft:coal", null, 1, List.of()));
        try (ServerMode server = ServerMode.enter()) {
            tab.dispatchClaim(items, enchantments, false, client,
                (dispatches, onConfirmedDeltas) -> { throw new AssertionError("a command was sent"); },
                claimButtonForTests());
        }
        assertEquals(0, background.pendingCount(), "no vault call may be queued");
        assertNull(InventoryBusy.running());
    }
}
