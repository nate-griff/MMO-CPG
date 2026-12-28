package dev.nategriff.mmocpg;

import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link InventoryScanner#buildRemoveCommand} and {@link
 * InventoryScanner#buildReduceCommand} (issue #58), the two pieces of this
 * class's command-string logic that are both load-bearing and otherwise
 * unverifiable without a live server — see issue #40 for the former and #58's
 * brief for the latter, including the decompiled-26.2 grammar evidence {@link
 * InventoryScanner#reduceImportedStack}'s javadoc records. {@code
 * commandSlotName}'s own slot-index mapping is exercised indirectly here
 * (slot 0) but is not the point of this test class.
 *
 * <p>Issues #76/#78 added {@link InventoryScanner#confirmSlotState} — the
 * retry/backoff/render-thread-marshal engine behind {@link
 * InventoryScanner#removeImportedStackAndConfirm}/{@link
 * InventoryScanner#reduceImportedStackAndConfirm} — and its own coverage
 * lives here too, via {@link FakeDelayScheduler} and {@link ManualExecutor}:
 * {@code confirmSlotState} takes a {@code Supplier<ItemStack>} rather than a
 * {@code (LocalPlayer, int slotIndex)} pair specifically so this retry logic
 * is unit-testable without a live game — see that method's own javadoc.
 * {@code expectEmptySlot}/{@code expectReducedTo} need a real {@link
 * ItemStack} and {@code Bootstrap.bootStrap()} for the registry lookup
 * {@code expectReducedTo} makes, unlike the reduce-command tests below.
 */
class InventoryScannerTest {

    @BeforeAll
    static void bootstrapGameRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        bakeItemComponents();
    }

    /**
     * {@code Bootstrap.bootStrap()} alone is not enough for {@code new
     * ItemStack(Items.COAL, 1)} — in 26.2 an item's default components are
     * baked from {@code BuiltInRegistries.DATA_COMPONENT_INITIALIZERS}
     * against a {@link HolderLookup.Provider} and bound onto each item's
     * registry holder at runtime (the server does this in {@code
     * ReloadableServerResources}); skip the bake and the constructor throws
     * {@code NullPointerException: Components not bound yet}. Copied
     * verbatim from {@code CheckoutTabTest.bakeItemComponents} — see that
     * copy's own javadoc for why {@link TagTolerantLookup} is needed on top
     * of {@link VanillaRegistries#createLookup()}.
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

    private static final String COAL = "minecraft:coal";
    private static final String IRON_SWORD = "minecraft:iron_sword";
    private static final String DIAMOND_SWORD = "minecraft:diamond_sword";

    private static VaultApiClient.ImportItem item(
        String nativeItemId, long quantity, Long currentDurability, Long maxDurability,
        List<VaultApiClient.EnchantmentReport> enchantments
    ) {
        return new VaultApiClient.ImportItem(nativeItemId, quantity, currentDurability, maxDurability, enchantments);
    }

    private static VaultApiClient.ImportItem plainItem(String nativeItemId, long quantity) {
        return item(nativeItemId, quantity, null, null, List.of());
    }

    @Test
    void defaultUsesPlainItemCommand() {
        String command = InventoryScanner.buildRemoveCommand(0, false);

        assertEquals("item replace entity @s container.0 with air", command);
    }

    @Test
    void namespacedCommandsFlagPrefixesItemWithMinecraft() {
        String command = InventoryScanner.buildRemoveCommand(0, true);

        assertEquals("minecraft:item replace entity @s container.0 with air", command);
    }

    /**
     * Issue #78's live-testing follow-up: a real Bukkit-family server with a
     * plugin shadowing {@code /item} rejected the {@code minecraft:}-prefixed
     * form of the {@code air} item id specifically, even with the command name
     * itself correctly namespaced. Bare {@code air} is used unconditionally
     * now, so this never toggles with {@code useNamespacedCommands} — but for
     * the opposite reason the old version of this test asserted.
     */
    @Test
    void airArgumentStaysBareRegardlessOfFlag() {
        assertTrue(InventoryScanner.buildRemoveCommand(0, false).endsWith("with air"));
        assertTrue(InventoryScanner.buildRemoveCommand(0, true).endsWith("with air"));
    }

    // -- buildReduceCommand (issue #58) --------------------------------------

    @Test
    void plainStackableItemGetsNoComponentBracketsInReduceCommand() {
        String command = InventoryScanner.buildReduceCommand(0, plainItem(COAL, 9), 8, false);

        assertEquals("item replace entity @s container.0 with minecraft:coal 8", command);
    }

    @Test
    void namespacedCommandsFlagPrefixesItemInReduceCommand() {
        String command = InventoryScanner.buildReduceCommand(0, plainItem(COAL, 9), 8, true);

        assertEquals("minecraft:item replace entity @s container.0 with minecraft:coal 8", command);
    }

    /**
     * The reported bug's own worked example: x1 against a stack of 9 leaves 8
     * behind, in slot 0.
     */
    @Test
    void reducingASingleUnitOffANineStackLeavesEight() {
        String command = InventoryScanner.buildReduceCommand(0, plainItem(COAL, 9), 8, false);

        assertEquals("item replace entity @s container.0 with minecraft:coal 8", command);
    }

    @Test
    void slotIndexUsesTheSameCommandSlotNameMappingAsRemove() {
        String command = InventoryScanner.buildReduceCommand(36, plainItem(COAL, 9), 8, false);

        assertEquals("item replace entity @s armor.feet with minecraft:coal 8", command);
    }

    /**
     * {@code currentDurability}/{@code maxDurability} are exact integers read
     * straight off the live stack, not a fraction, so this is a plain
     * subtraction rather than the round()-based conversion {@code
     * CheckoutTab.damageOverride} needs for the vault's wire-format fraction.
     */
    @Test
    void damagedItemGetsAbsoluteDamageTaken() {
        String command = InventoryScanner.buildReduceCommand(
            0, item(IRON_SWORD, 1, 125L, 250L, List.of()), 1, false);

        assertEquals("item replace entity @s container.0 with minecraft:iron_sword[minecraft:damage=125] 1", command);
    }

    @Test
    void pristineItemGetsZeroDamage() {
        String command = InventoryScanner.buildReduceCommand(
            0, item(IRON_SWORD, 1, 250L, 250L, List.of()), 1, false);

        assertEquals("item replace entity @s container.0 with minecraft:iron_sword[minecraft:damage=0] 1", command);
    }

    /** A non-damageable item has no damage component, so a null durability pair is dropped, not emitted as 0. */
    @Test
    void nonDamageableItemHasNoDamageComponent() {
        String command = InventoryScanner.buildReduceCommand(0, plainItem(COAL, 9), 8, false);

        assertEquals("item replace entity @s container.0 with minecraft:coal 8", command);
    }

    @Test
    void damageOverrideIsNullWhenDurabilityDataIsAbsent() {
        assertNull(InventoryScanner.damageOverride(plainItem(COAL, 1)));
    }

    /** Same bare id-to-level map syntax {@code CheckoutTab.enchantmentsOverride} verified against 26.2 — no {@code levels} wrapper. */
    @Test
    void enchantedItemUsesBareIdToLevelMap() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(DIAMOND_SWORD, 1, null, null, List.of(new VaultApiClient.EnchantmentReport("sharpness", 5))), 1, false);

        assertEquals(
            "item replace entity @s container.0 with minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5}] 1",
            command);
    }

    @Test
    void multipleEnchantmentsAreCommaSeparated() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(DIAMOND_SWORD, 1, null, null, List.of(
                new VaultApiClient.EnchantmentReport("sharpness", 5),
                new VaultApiClient.EnchantmentReport("unbreaking", 3)
            )), 1, false);

        assertEquals(
            "item replace entity @s container.0 with "
                + "minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5,\"minecraft:unbreaking\":3}] 1",
            command);
    }

    @Test
    void damagedAndEnchantedItemCarriesBothComponents() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(IRON_SWORD, 1, 125L, 250L, List.of(new VaultApiClient.EnchantmentReport("sharpness", 5))), 1, false);

        assertEquals(
            "item replace entity @s container.0 with minecraft:iron_sword"
                + "[minecraft:damage=125,minecraft:enchantments={\"minecraft:sharpness\":5}] 1",
            command);
    }

    @Test
    void enchantmentsOverrideIsNullWhenListIsEmptyOrNull() {
        assertNull(InventoryScanner.enchantmentsOverride(plainItem(COAL, 1)));
        assertNull(InventoryScanner.enchantmentsOverride(item(COAL, 1, null, null, null)));
    }

    /**
     * {@code ItemEnchantments.CODEC}'s {@code LEVEL_CODEC} is {@code
     * Codec.intRange(1, 255)}, mirroring {@code CheckoutTab.enchantmentsOverride}'s
     * identical guard; not a realistic case for data read straight off a live
     * item, but defended anyway since one bad entry would otherwise fail the
     * whole component and take the whole command down with it.
     */
    @Test
    void outOfRangeEnchantmentLevelIsDropped() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(DIAMOND_SWORD, 1, null, null, List.of(
                new VaultApiClient.EnchantmentReport("sharpness", 999),
                new VaultApiClient.EnchantmentReport("unbreaking", 3)
            )), 1, false);

        assertEquals(
            "item replace entity @s container.0 with minecraft:diamond_sword[minecraft:enchantments={\"minecraft:unbreaking\":3}] 1",
            command);
    }

    /** Every entry being unusable must produce no component at all, not an empty {@code minecraft:enchantments={}}. */
    @Test
    void allEnchantmentsUnusableLeavesNoBracketSection() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(DIAMOND_SWORD, 1, null, null, List.of(
                new VaultApiClient.EnchantmentReport("", 5),
                new VaultApiClient.EnchantmentReport(null, 5),
                new VaultApiClient.EnchantmentReport("sharpness", 0)
            )), 1, false);

        assertEquals("item replace entity @s container.0 with minecraft:diamond_sword 1", command);
    }

    // ------------------------------------------------------------------
    // Read-back confirmation (issues #76/#78): expectEmptySlot/expectReducedTo
    // ------------------------------------------------------------------

    @Test
    void expectEmptySlotMatchesAnEmptyStackAndNothingElse() {
        assertTrue(InventoryScanner.expectEmptySlot().test(ItemStack.EMPTY));
        assertFalse(InventoryScanner.expectEmptySlot().test(new ItemStack(Items.COAL, 1)));
    }

    @Test
    void expectReducedToMatchesTheExactItemAndCount() {
        var predicate = InventoryScanner.expectReducedTo("minecraft:coal", 8);

        assertTrue(predicate.test(new ItemStack(Items.COAL, 8)));
        assertFalse(predicate.test(new ItemStack(Items.COAL, 9)), "a different count must not match");
        assertFalse(predicate.test(new ItemStack(Items.DIRT, 8)), "a different item must not match");
        assertFalse(predicate.test(ItemStack.EMPTY), "an empty slot is not \"reduced to N\" -- it is emptied");
    }

    // ------------------------------------------------------------------
    // Read-back confirmation (issues #76/#78): confirmSlotState's retry/
    // backoff/render-thread-marshal engine. FakeDelayScheduler and
    // ManualExecutor stand in for InventoryScanner.PRODUCTION_DELAY_SCHEDULER
    // and Minecraft.getInstance()::execute respectively -- same "make the
    // background hop explicit and drive it by hand" concession WalletHudTest
    // and ShopTabTest already use for their own background/render-thread
    // splits.
    // ------------------------------------------------------------------

    /** Queues {@code (task, delayMs)} pairs instead of waiting on a real clock. */
    private static final class FakeDelayScheduler implements InventoryScanner.DelayScheduler {
        private final Deque<Runnable> tasks = new ArrayDeque<>();
        private final List<Long> delaysMs = new ArrayList<>();

        @Override
        public void schedule(Runnable task, long delayMs) {
            delaysMs.add(delayMs);
            tasks.add(task);
        }

        boolean hasPending() {
            return !tasks.isEmpty();
        }

        void runNext() {
            Runnable task = tasks.poll();
            if (task == null) {
                throw new IllegalStateException("nothing scheduled");
            }
            task.run();
        }
    }

    /** Queues tasks instead of running them inline, so a test can assert what ran on which "thread". */
    private static final class ManualExecutor implements Executor {
        private final Deque<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        boolean hasPending() {
            return !tasks.isEmpty();
        }

        void runNext() {
            Runnable task = tasks.poll();
            if (task == null) {
                throw new IllegalStateException("nothing queued");
            }
            task.run();
        }
    }

    /** A slot whose state a test can flip mid-run, standing in for a live {@code player.getInventory().getItem(slot)}. */
    private static final class MutableSlot implements Supplier<ItemStack> {
        private ItemStack current;

        MutableSlot(ItemStack initial) {
            this.current = initial;
        }

        @Override
        public ItemStack get() {
            return current;
        }

        void set(ItemStack next) {
            this.current = next;
        }
    }

    @Test
    void confirmSlotStateSucceedsOnTheFirstAttemptWhenTheStateAlreadyMatches() {
        FakeDelayScheduler scheduler = new FakeDelayScheduler();
        ManualExecutor renderThread = new ManualExecutor();
        MutableSlot slot = new MutableSlot(ItemStack.EMPTY);
        AtomicBoolean result = new AtomicBoolean(false);
        AtomicInteger callCount = new AtomicInteger();

        InventoryScanner.confirmSlotState(slot, InventoryScanner.expectEmptySlot(), scheduler, renderThread,
            confirmed -> { result.set(confirmed); callCount.incrementAndGet(); });

        assertTrue(scheduler.hasPending(), "the first check must be scheduled, not run inline");
        assertFalse(renderThread.hasPending());
        assertEquals(0, callCount.get(), "onResult must not fire before the scheduled check runs");

        scheduler.runNext();
        assertTrue(renderThread.hasPending(), "the actual read-back must run on the render thread, not the scheduler");
        assertEquals(0, callCount.get());

        renderThread.runNext();

        assertEquals(1, callCount.get());
        assertTrue(result.get());
        assertFalse(scheduler.hasPending(), "a match on the first attempt must not schedule a retry");
    }

    @Test
    void confirmSlotStateRetriesWithDoublingBackoffUntilTheStateMatches() {
        FakeDelayScheduler scheduler = new FakeDelayScheduler();
        ManualExecutor renderThread = new ManualExecutor();
        MutableSlot slot = new MutableSlot(new ItemStack(Items.COAL, 5)); // does not match "empty" yet
        AtomicReference<Boolean> result = new AtomicReference<>();

        InventoryScanner.confirmSlotState(slot, InventoryScanner.expectEmptySlot(), scheduler, renderThread, result::set);

        // Attempt 1: does not match.
        scheduler.runNext();
        renderThread.runNext();
        assertNull(result.get(), "an unmatched attempt must not report a result yet");
        assertTrue(scheduler.hasPending(), "a retry must be scheduled after an unmatched attempt");

        // The slot changes between attempts, the same way a real removal
        // eventually syncs back to the client after the first check or two.
        slot.set(ItemStack.EMPTY);

        // Attempt 2: matches.
        scheduler.runNext();
        renderThread.runNext();

        assertEquals(Boolean.TRUE, result.get());
        assertFalse(scheduler.hasPending(), "confirming must stop retrying once it succeeds");
        assertEquals(
            List.of(InventoryScanner.CONFIRM_INITIAL_DELAY_MS, InventoryScanner.CONFIRM_INITIAL_DELAY_MS * 2),
            scheduler.delaysMs,
            "the second attempt's delay must be longer than the first -- backoff, not a fixed interval");
    }

    @Test
    void confirmSlotStateGivesUpAfterTheMaxAttemptsAndStopsScheduling() {
        FakeDelayScheduler scheduler = new FakeDelayScheduler();
        ManualExecutor renderThread = new ManualExecutor();
        MutableSlot slot = new MutableSlot(new ItemStack(Items.COAL, 5)); // never matches "empty"
        AtomicReference<Boolean> result = new AtomicReference<>();

        InventoryScanner.confirmSlotState(slot, InventoryScanner.expectEmptySlot(), scheduler, renderThread, result::set);

        for (int attempt = 1; attempt <= InventoryScanner.CONFIRM_MAX_ATTEMPTS; attempt++) {
            assertNull(result.get(), "no result before the last attempt has even run: attempt " + attempt);
            scheduler.runNext();
            renderThread.runNext();
        }

        assertEquals(Boolean.FALSE, result.get(), "exhausting every attempt without a match must report false");
        assertFalse(scheduler.hasPending(), "a failed confirmation must not schedule a fourth attempt");
        assertEquals(InventoryScanner.CONFIRM_MAX_ATTEMPTS, scheduler.delaysMs.size());
    }

    @Test
    void expectReducedToConfirmsAPartialReduceTheSameWay() {
        FakeDelayScheduler scheduler = new FakeDelayScheduler();
        ManualExecutor renderThread = new ManualExecutor();
        // Simulates a stack of 9 that the server reduced to 8 -- issue #58's
        // reduce-in-place path, now wrapped in a read-back confirmation.
        MutableSlot slot = new MutableSlot(new ItemStack(Items.COAL, 9));
        AtomicReference<Boolean> result = new AtomicReference<>();

        InventoryScanner.confirmSlotState(slot, InventoryScanner.expectReducedTo("minecraft:coal", 8),
            scheduler, renderThread, result::set);

        scheduler.runNext();
        renderThread.runNext();
        assertNull(result.get(), "the count has not changed yet -- must not confirm early");

        slot.set(new ItemStack(Items.COAL, 8));
        scheduler.runNext();
        renderThread.runNext();

        assertEquals(Boolean.TRUE, result.get());
    }

    @org.junit.jupiter.api.Test
    void sameStackIgnoresEnchantmentOrderButNotContents() {
        VaultApiClient.EnchantmentReport sharp = new VaultApiClient.EnchantmentReport("sharpness", 5);
        VaultApiClient.EnchantmentReport unbreaking = new VaultApiClient.EnchantmentReport("unbreaking", 3);
        VaultApiClient.ImportItem scanned = new VaultApiClient.ImportItem(
            "minecraft:diamond_sword", 1, 100L, 1561L, java.util.List.of(sharp, unbreaking));

        org.junit.jupiter.api.Assertions.assertTrue(InventoryScanner.sameStack(scanned, new VaultApiClient.ImportItem(
            "minecraft:diamond_sword", 1, 100L, 1561L, java.util.List.of(unbreaking, sharp))));
        org.junit.jupiter.api.Assertions.assertFalse(InventoryScanner.sameStack(scanned, new VaultApiClient.ImportItem(
            "minecraft:diamond_sword", 1, 99L, 1561L, java.util.List.of(sharp, unbreaking))));
        org.junit.jupiter.api.Assertions.assertFalse(InventoryScanner.sameStack(scanned, new VaultApiClient.ImportItem(
            "minecraft:diamond_sword", 1, 100L, 1561L, java.util.List.of(sharp))));
    }

    // -- stacks the vault would not give back as they are ---------------------

    @Test
    void aPlainDamagedOrRepairedStackLosesNothing() {
        ItemStack sword = new ItemStack(Items.IRON_SWORD, 1);
        assertNull(InventoryScanner.dataNotKept(sword));

        sword.set(DataComponents.DAMAGE, 12);
        sword.set(DataComponents.REPAIR_COST, 3);

        assertNull(InventoryScanner.dataNotKept(sword));
    }

    @Test
    void aRenamedStackIsReportedAsCarryingData() {
        ItemStack sword = new ItemStack(Items.IRON_SWORD, 1);
        sword.set(DataComponents.CUSTOM_NAME, Component.literal("Sting"));

        assertEquals("custom name", InventoryScanner.dataNotKept(sword));
    }

    // -- late read-backs ------------------------------------------------------

    @Test
    void anEmptiedSlotIsTakenAtItsWordForTheQuickAttemptsOnly() {
        // The item was moved, so the player still holds as many as before.
        var predicate = InventoryScanner.lateNeedsFewer(InventoryScanner.expectEmptySlot(), () -> 5, 0);

        for (int attempt = 1; attempt <= InventoryScanner.QUICK_CONFIRM_ATTEMPTS; attempt++) {
            assertTrue(predicate.test(ItemStack.EMPTY), "attempt " + attempt);
        }
        assertFalse(predicate.test(ItemStack.EMPTY), "a late attempt also needs the player to hold fewer");
    }

    @Test
    void aLateRemovalStillConfirmsOnceThePlayerHoldsFewer() {
        var predicate = InventoryScanner.lateNeedsFewer(InventoryScanner.expectEmptySlot(), () -> 0, 0);

        for (int attempt = 1; attempt <= InventoryScanner.QUICK_CONFIRM_ATTEMPTS; attempt++) {
            assertFalse(predicate.test(new ItemStack(Items.COAL, 5)));
        }
        assertTrue(predicate.test(ItemStack.EMPTY));
    }
}
