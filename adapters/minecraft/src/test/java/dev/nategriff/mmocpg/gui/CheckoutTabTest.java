package dev.nategriff.mmocpg.gui;

import com.mojang.serialization.Lifecycle;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        VaultApiClient.CanonicalItem item = new VaultApiClient.CanonicalItem(
            "item-1", "Weapon", "Sword", 10, "Iron", tags, quantity, "CheckedOut"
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

    /**
     * Dropping one enchantment costs the player one enchantment; letting it
     * through costs them the whole item, because a failed component parse fails
     * the whole command.
     */
    @Test
    void unresolvableEnchantmentIsDroppedAndTheRestStillBuilds() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:diamond_sword", null, 1,
                List.of("enchant:not_a_real_enchantment:2", "enchant:sharpness:5")),
            enchantments, false);

        assertEquals("give @s minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5}] 1", command);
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
    private CheckoutTab tab;

    /** Request bodies the fake vault saw, keyed by path — written from the server thread. */
    private final List<String> createRequests = new CopyOnWriteArrayList<>();
    private final List<String> eligibilityRequests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startFakeVault() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        client = new VaultApiClient("http://localhost:" + server.getAddress().getPort(), "test-token");
        tab = new CheckoutTab();
    }

    @AfterEach
    void stopFakeVault() {
        server.stop(0);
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
        tab.startCheckout(client);

        assertEquals(1, createRequests.size());
        assertTrue(createRequests.getFirst().contains("item0"), createRequests.toString());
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

        assertTrue(tab.startCheckout(client), "a create the vault accepted must hand over to the claim view");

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

        assertFalse(tab.startCheckout(client));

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

        assertFalse(tab.startCheckout(client));

        assertTrue(tab.showingSelection());
        assertEquals(1, tab.selectedCount());
        assertFalse(tab.statusMessage().isEmpty());
    }

    /** Not reachable by pressing — the button is dead at zero — but it must still never call the vault. */
    @Test
    void startingWithNothingTickedNeverReachesTheVault() {
        sessionsServer(200, sessionItemJson("a", "minecraft:diamond_sword"));
        layoutTwoEligibleAndOneNot();

        assertFalse(tab.startCheckout(client));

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

        assertFalse(tab.startCheckout(client));

        assertEquals(1, createRequests.size());
        assertFalse(button.active, "the items are already checked out; a second create must be impossible");
        assertFalse(tab.claimAvailable());
        assertFalse(tab.statusMessage().isEmpty());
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
}
