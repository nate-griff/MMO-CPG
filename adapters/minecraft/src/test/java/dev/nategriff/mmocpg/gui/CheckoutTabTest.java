package dev.nategriff.mmocpg.gui;

import com.mojang.serialization.Lifecycle;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.SharedConstants;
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Covers the exact string {@link CheckoutTab#buildGiveCommand} hands to the
 * server. Nothing else on the mod side is both this load-bearing and this
 * unobservable: {@code sendCommand} is fire-and-forget, so a malformed component
 * is rejected server-side and reported only as a red chat line the mod never
 * sees. These assertions are the only automated check that the grammar this
 * class's javadoc derived from 26.2's parser is actually what gets emitted.
 *
 * <p>No game client is needed. {@code Bootstrap.bootStrap()} is what populates
 * {@code BuiltInRegistries.ITEM} (item ids and their durability components), and
 * it runs standalone off the Minecraft jar Loom already puts on the test
 * classpath. The enchantment registry cannot come from there — enchantments are
 * datapack-driven and normally arrive over the network — so it is built by hand
 * below, which is also what lets the "enchantment this game does not have" case
 * be tested at all.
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
            sessionItem("minecraft:coal", null, 32, List.of()), enchantments);

        assertEquals("minecraft:give @s minecraft:coal 32", command);
    }

    /**
     * The vault stores a fraction where the component wants absolute damage
     * <em>taken</em>, so this is a real conversion and not a pass-through:
     * 0.5 of a 250-durability iron sword is 250 - round(0.5 * 250) = 125.
     */
    @Test
    void damagedItemGetsAbsoluteDamageTaken() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:iron_sword", 0.5, 1, List.of()), enchantments);

        assertEquals("minecraft:give @s minecraft:iron_sword[minecraft:damage=" + IRON_SWORD_MAX_DAMAGE / 2 + "] 1", command);
    }

    @Test
    void pristineItemGetsZeroDamage() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:iron_sword", 1.0, 1, List.of()), enchantments);

        assertEquals("minecraft:give @s minecraft:iron_sword[minecraft:damage=0] 1", command);
    }

    /** A non-damageable item has no damage component, so the fraction is dropped, not emitted as 0. */
    @Test
    void durabilityOnNonDamageableItemIsIgnored() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:coal", 0.5, 1, List.of()), enchantments);

        assertEquals("minecraft:give @s minecraft:coal 1", command);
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
            sessionItem("minecraft:diamond_sword", null, 1, List.of("enchant:sharpness:5")), enchantments);

        assertEquals("minecraft:give @s minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5}] 1", command);
    }

    @Test
    void damagedAndEnchantedItemCarriesBothComponents() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:iron_sword", 0.5, 1, List.of("enchant:sharpness:5", "enchant:unbreaking:3")),
            enchantments);

        assertEquals(
            "minecraft:give @s minecraft:iron_sword[minecraft:damage=125,"
                + "minecraft:enchantments={\"minecraft:sharpness\":5,\"minecraft:unbreaking\":3}] 1",
            command);
    }

    @Test
    void unknownNativeItemIdIsSkipped() {
        assertNull(CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:not_a_real_item", null, 1, List.of()), enchantments));
    }

    @Test
    void malformedNativeItemIdIsSkipped() {
        assertNull(CheckoutTab.buildGiveCommand(
            sessionItem("NOT AN ID", null, 1, List.of()), enchantments));
        assertNull(CheckoutTab.buildGiveCommand(
            sessionItem(null, null, 1, List.of()), enchantments));
        assertNull(CheckoutTab.buildGiveCommand(null, enchantments));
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
            enchantments);

        assertEquals("minecraft:give @s minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5}] 1", command);
    }

    /** {@code LEVEL_CODEC} is {@code Codec.intRange(1, 255)}; 999 would fail the component parse. */
    @Test
    void outOfRangeEnchantmentLevelIsDropped() {
        String command = CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:diamond_sword", null, 1,
                List.of("enchant:sharpness:999", "enchant:unbreaking:3")),
            enchantments);

        assertEquals("minecraft:give @s minecraft:diamond_sword[minecraft:enchantments={\"minecraft:unbreaking\":3}] 1", command);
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
            enchantments);

        assertEquals("minecraft:give @s minecraft:diamond_sword 1", command);
    }

    @Test
    void nullTagListIsTolerated() {
        VaultApiClient.CanonicalItem item = new VaultApiClient.CanonicalItem(
            "item-1", "Resource", "Coal", 1, null, null, 8, "CheckedOut");
        String command = CheckoutTab.buildGiveCommand(
            new VaultApiClient.SessionItem(item, "minecraft:coal", null), enchantments);

        assertEquals("minecraft:give @s minecraft:coal 8", command);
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
        assertEquals("minecraft:give @s minecraft:iron_sword[minecraft:damage=0] 1", CheckoutTab.buildGiveCommand(
            sessionItem("minecraft:iron_sword", 2.0, 1, List.of()), enchantments));
        assertEquals(
            "minecraft:give @s minecraft:iron_sword[minecraft:damage=" + IRON_SWORD_MAX_DAMAGE + "] 1",
            CheckoutTab.buildGiveCommand(sessionItem("minecraft:iron_sword", -1.0, 1, List.of()), enchantments));
    }
}
