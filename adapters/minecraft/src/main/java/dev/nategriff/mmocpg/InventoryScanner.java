package dev.nategriff.mmocpg;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Reads a player's live inventory into ImportItem candidates the vault's
 * catalog can look up. Scanning is driven by {@link Inventory#getContainerSize()},
 * which covers every slot in the player's {@code Inventory} container (main
 * inventory plus whatever equipment slots that container exposes on the
 * running game version) — no ender chest, per the spec's stated Phase 1
 * scope. The exact slot count and layout are whatever the current Minecraft
 * version defines, not enumerated here, since that has changed across
 * versions before; any index without a real stack safely comes back as
 * {@code ItemStack.EMPTY} and is skipped, so the loop stays correct even if
 * it does again.
 *
 * <p>Removal, by contrast, is deliberately <em>not</em> a local mutation — see
 * {@link #removeImportedStack} for why a client-only mod has to go through the
 * server to empty a slot.
 *
 * <p>Note on naming: Minecraft 26.2 ships unobfuscated using Mojang's own
 * package/class names, so this reads {@code net.minecraft.client.player.LocalPlayer}
 * / {@code net.minecraft.world.entity.player.Inventory} /
 * {@code net.minecraft.world.item.ItemStack}, not the Yarn-community names
 * ({@code ClientPlayerEntity}, {@code PlayerInventory},
 * {@code net.minecraft.item.ItemStack}) older Fabric docs use.
 */
public class InventoryScanner {
    private InventoryScanner() {}

    /**
     * A scanned inventory stack paired with the raw inventory slot it came
     * from. {@code slotIndex} is a local-only concept used to call
     * back into {@link #removeImportedStack(LocalPlayer, int)} for exactly the
     * stack that was imported — it is not part of {@link VaultApiClient.ImportItem}
     * because that type is a wire-format DTO serialized into the HTTP
     * request body sent to the vault, and a local slot index has no
     * business going over the network.
     */
    public record ScannedStack(int slotIndex, VaultApiClient.ImportItem item, String dataNotKept) {
        public ScannedStack(int slotIndex, VaultApiClient.ImportItem item) {
            this(slotIndex, item, null);
        }
    }

    public static List<ScannedStack> scanForImport(LocalPlayer player) {
        List<ScannedStack> results = new ArrayList<>();
        Inventory inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            results.add(new ScannedStack(i, toImportItem(stack), dataNotKept(stack)));
        }
        return results;
    }

    /** Whether a slot holds worn equipment. The offhand is held, not worn. */
    public static boolean isWornSlot(int slotIndex) {
        return slotIndex >= Inventory.INVENTORY_SIZE && slotIndex != Inventory.SLOT_OFFHAND;
    }

    /** Whether a scanned stack is enchanted. The shop's price takes no account of that. */
    public static boolean isEnchanted(ScannedStack stack) {
        return !stack.item().enchantments().isEmpty();
    }

    /**
     * Whether the slot still holds the stack that was scanned. Removal confirms
     * by reading the slot back as empty, so a stack the player moved while the
     * vault was being asked would otherwise count as removed and be imported
     * while they still hold it.
     */
    public static boolean slotStillHolds(LocalPlayer player, int slotIndex, VaultApiClient.ImportItem scanned) {
        ItemStack stack = player.getInventory().getItem(slotIndex);
        // The data check also covers a stack renamed or filled since the scan.
        return !stack.isEmpty() && dataNotKept(stack) == null && sameStack(scanned, toImportItem(stack));
    }

    /**
     * What a stack carries that the vault does not store, such as a custom name,
     * armor trim or contents, or {@code null} if it would come back as it is. The
     * mod never removes such a stack. Only damage and vanilla enchantments are
     * stored; the anvil's repair cost is dropped on purpose, since losing it
     * only helps the player.
     */
    static String dataNotKept(ItemStack stack) {
        for (var entry : stack.getComponentsPatch().entrySet()) {
            DataComponentType<?> type = entry.getKey();
            if (type != DataComponents.DAMAGE && type != DataComponents.ENCHANTMENTS
                && type != DataComponents.REPAIR_COST) {
                return String.valueOf(BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type))
                    .replace("minecraft:", "").replace('_', ' ');
            }
        }
        for (var entry : EnchantmentHelper.getEnchantmentsForCrafting(stack).entrySet()) {
            // An enchantment is stored by its path alone, and comes back as vanilla.
            if (!entry.getKey().unwrapKey().map(key -> "minecraft".equals(key.identifier().getNamespace()))
                .orElse(false)) {
                return "modded enchantment";
            }
        }
        return null;
    }

    /** Equality of two scans of a stack, ignoring the order of its enchantments. */
    static boolean sameStack(VaultApiClient.ImportItem a, VaultApiClient.ImportItem b) {
        return a != null && b != null
            && a.nativeItemId().equals(b.nativeItemId())
            && a.quantity() == b.quantity()
            && Objects.equals(a.currentDurability(), b.currentDurability())
            && Objects.equals(a.maxDurability(), b.maxDurability())
            && new HashSet<>(a.enchantments()).equals(new HashSet<>(b.enchantments()));
    }

    private static VaultApiClient.ImportItem toImportItem(ItemStack stack) {
        String nativeItemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();

        Long currentDurability = null;
        Long maxDurability = null;
        if (stack.isDamageableItem()) {
            maxDurability = (long) stack.getMaxDamage();
            currentDurability = maxDurability - stack.getDamageValue();
        }

        List<VaultApiClient.EnchantmentReport> enchantments = new ArrayList<>();
        ItemEnchantments itemEnchantments = EnchantmentHelper.getEnchantmentsForCrafting(stack);
        for (var entry : itemEnchantments.entrySet()) {
            Holder<Enchantment> holder = entry.getKey();
            int level = entry.getIntValue();
            // .getPath() (not .toString()) — the vault stores/parses tags as
            // "enchant:<id>:<level>" (see the spec's tag format and Task 7's
            // fmt.Sprintf), a bare path like "sharpness" with no "minecraft:"
            // namespace prefix, or a real enchantment's tag would parse back
            // into 4 colon-separated parts instead of 3 in Task 20's claim
            // logic. Identifier.of("sharpness") defaults to the "minecraft"
            // namespace on the way back in, so round-tripping the bare path
            // loses nothing for vanilla enchantments.
            ResourceKey<Enchantment> key = holder.unwrapKey().orElseThrow();
            Identifier identifier = key.identifier();
            enchantments.add(new VaultApiClient.EnchantmentReport(identifier.getPath(), level));
        }

        return new VaultApiClient.ImportItem(nativeItemId, stack.getCount(), currentDurability, maxDurability, enchantments);
    }

    // ------------------------------------------------------------------
    // Read-back confirmation (issues #76/#78).
    //
    // sendCommand (below) is fire-and-forget: it enqueues the packet and
    // returns immediately, with no reply this mod can use to learn whether
    // the server actually applied the removal. Simply calling it and then
    // immediately calling the vault next, in sequence, does not confirm
    // anything -- it only changes which blind operation happens first. The
    // only way to know the removal actually took effect is to read the same
    // slot back, on the render thread, after giving the server a moment to
    // process the command and sync the result back to the client -- the same
    // ClientboundSetPlayerInventoryPacket / ClientboundContainerSetSlotPacket
    // / ClientboundContainerSetContentPacket path any other inventory change
    // takes (confirmed against the real 26.2 jar; see
    // sdd/command-confirmation-research.md), landing on the exact
    // Inventory.getItem(int) this class already calls from scanForImport.
    //
    // There is no existing tick-based delay mechanism in this mod to reuse.
    // What exists three times -- LinkManager, WalletHud, CheckoutSessionKeeper
    // -- is a background ScheduledExecutorService (daemon thread) firing
    // after a wall-clock delay, with the result marshalled back to the render
    // thread via Minecraft.getInstance().execute(...). confirmSlotState below
    // copies that shape rather than inventing a new one.
    // ------------------------------------------------------------------

    /**
     * How long to wait before the first read-back check, and the base of the
     * doubling backoff {@link #confirmSlotState} applies between subsequent
     * attempts (250ms, then 500ms, doubling to 8000ms for the default {@link
     * #CONFIRM_MAX_ATTEMPTS} of 6) -- long enough that an ordinary command
     * round trip has almost always already landed by the first check, short
     * enough that a genuine removal is confirmed well within a second even
     * when it is not.
     */
    static final long CONFIRM_INITIAL_DELAY_MS = 250;

    /**
     * How many times the read-back is retried before giving up and reporting
     * "not confirmed": about 16 seconds in all, so that a lagging server is not
     * mistaken for one that ignored the command. Covers that without turning a
     * genuine failure -- the command never ran at all, e.g. EssentialsX
     * shadowing {@code /item} per {@code VaultConfig}'s
     * {@code useNamespacedCommands} history -- into an unbounded wait.
     */
    public static final int CONFIRM_MAX_ATTEMPTS = 6;

    /**
     * The attempts an emptied slot is taken on its own word. Later ones also
     * need the player to hold fewer of the item, because with that much time a
     * stack can simply have been moved while the command never ran.
     */
    static final int QUICK_CONFIRM_ATTEMPTS = 3;

    /**
     * The delay-scheduling capability {@link #confirmSlotState} needs,
     * narrowed to exactly one method rather than the full JDK {@link
     * ScheduledExecutorService} interface so a test can fake it the same way
     * {@code ShopTab}'s {@code ManualExecutor} fakes a plain {@link Executor}
     * -- a queue of {@code (task, delayMs)} pairs the test runs on demand,
     * with no real wall-clock wait and no need to implement every method
     * {@code ScheduledExecutorService} declares.
     */
    @FunctionalInterface
    public interface DelayScheduler {
        void schedule(Runnable task, long delayMs);
    }

    /**
     * Backs {@link #PRODUCTION_DELAY_SCHEDULER}. A single-threaded daemon
     * executor, process-wide rather than per-call, for {@code ShopTab.TRADE_EXECUTOR}'s
     * reason: it is created once and never needs shutting down, and every
     * confirmation this mod ever schedules is happy to queue behind any
     * other rather than spawn its own thread.
     */
    private static final ScheduledExecutorService CONFIRM_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mmocpg-inventory-confirm");
        t.setDaemon(true);
        return t;
    });

    /** Production {@link DelayScheduler}, wired to {@link #CONFIRM_EXECUTOR}. */
    public static final DelayScheduler PRODUCTION_DELAY_SCHEDULER =
        (task, delayMs) -> CONFIRM_EXECUTOR.schedule(task, delayMs, TimeUnit.MILLISECONDS);

    /**
     * A slot that a removal command should have emptied entirely -- the
     * expected post-state for {@link #removeImportedStackAndConfirm}.
     */
    static Predicate<ItemStack> expectEmptySlot() {
        return ItemStack::isEmpty;
    }

    /**
     * A slot that a reduce command should have left holding exactly {@code
     * expectedQuantity} of {@code nativeItemId} -- the expected post-state
     * for {@link #reduceImportedStackAndConfirm}. Matched on native item id
     * and count only, not durability/enchantments: those came straight off
     * the same live stack the command's own component overrides were built
     * from (see {@link #reduceImportedStack}'s javadoc), so id and count are
     * exactly the part a broken or shadowed command would actually get
     * wrong -- either the slot was never touched (still the original id and
     * count) or the server rejected/ignored the command outright.
     */
    static Predicate<ItemStack> expectReducedTo(String nativeItemId, long expectedQuantity) {
        return stack -> !stack.isEmpty()
            && stack.getCount() == expectedQuantity
            && nativeItemId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
    }

    /**
     * Repeatedly re-reads a slot's state, via {@code currentState}, until it
     * matches {@code matchesExpected} or {@link #CONFIRM_MAX_ATTEMPTS} is
     * exhausted, and reports the outcome to {@code onResult} exactly once.
     *
     * <p>{@code currentState} is a {@link Supplier} rather than a {@code
     * (LocalPlayer, int)} pair so this method -- the actual retry/backoff/
     * marshalling logic -- is unit-testable without a live game: {@link
     * #removeImportedStackAndConfirm}/{@link #reduceImportedStackAndConfirm}
     * are the only production callers, and they are the ones that close over
     * a real {@code player.getInventory().getItem(slotIndex)}, the same
     * split {@code ImportTab}/{@code ShopTab} already use between a
     * live-player production entry point and a testable core.
     *
     * <p>{@code onResult} is always invoked from inside {@code
     * renderThreadExecutor}'s execution, never directly from {@code
     * delayScheduler}'s thread -- callers may safely touch render-thread-only
     * state (widgets, {@code LocalPlayer}) from inside it, exactly as {@link
     * #removeImportedStack}/{@link #reduceImportedStack} themselves require.
     */
    static void confirmSlotState(
        Supplier<ItemStack> currentState,
        Predicate<ItemStack> matchesExpected,
        DelayScheduler delayScheduler,
        Executor renderThreadExecutor,
        Consumer<Boolean> onResult
    ) {
        confirmSlotState(currentState, matchesExpected, delayScheduler, renderThreadExecutor,
            CONFIRM_INITIAL_DELAY_MS, CONFIRM_MAX_ATTEMPTS, onResult);
    }

    /**
     * Reads as recursion but never grows the call stack: each attempt that
     * does not confirm ends by handing the next one to {@code delayScheduler},
     * which enqueues rather than running inline, so the stack unwinds between
     * attempts regardless of how many are needed -- the same shape {@code
     * ShopTab.dispatchInventorySellStack} uses for its own per-stack loop.
     */
    private static void confirmSlotState(
        Supplier<ItemStack> currentState,
        Predicate<ItemStack> matchesExpected,
        DelayScheduler delayScheduler,
        Executor renderThreadExecutor,
        long delayMs,
        int attemptsRemaining,
        Consumer<Boolean> onResult
    ) {
        delayScheduler.schedule(() -> renderThreadExecutor.execute(() -> {
            ItemStack current = currentState.get();
            if (matchesExpected.test(current)) {
                onResult.accept(true);
            } else if (attemptsRemaining > 1) {
                confirmSlotState(currentState, matchesExpected, delayScheduler, renderThreadExecutor,
                    delayMs * 2, attemptsRemaining - 1, onResult);
            } else {
                onResult.accept(false);
            }
        }), delayMs);
    }

    /**
     * Sends the command that should destroy the physical stack at {@code
     * slotIndex}, but — as of issues #76/#78 — does not by itself confirm
     * anything: {@code sendCommand} enqueues the packet and returns
     * immediately, with no reply this mod can use to learn whether the
     * server actually applied it. Every production call site now sends this
     * <em>before</em> the corresponding vault call (mint or sell) rather than
     * after, and only proceeds to the vault once {@link
     * #removeImportedStackAndConfirm} (which wraps this call together with
     * the read-back check) reports the slot is genuinely empty — see that
     * method's javadoc for why a real removal-then-credit fix needs a
     * read-back and not just a reorder. This method is still exposed
     * separately from the confirming wrapper so its exact command string
     * stays testable via {@link #buildRemoveCommand} without a live player.
     *
     * <h2>Why this sends a command instead of just emptying the stack</h2>
     *
     * <p>This mod is {@code "environment": "client"} (see {@code fabric.mod.json}) —
     * it has no server-side half, not even in singleplayer, where the integrated
     * server is a logically separate environment reached over the ordinary network
     * protocol. {@link LocalPlayer}'s inventory is the client's own prediction and
     * rendering copy; the authoritative stacks live on the server's
     * {@code ServerPlayer}. Mutating the client copy directly (the old
     * {@code getItem(slot).setCount(0)}) never reaches the server, so the next
     * routine server-to-client inventory sync — which happens on almost any player
     * action — silently restores the stack. The item would come back while the
     * vault kept the minted copy: a permanent duplication, the exact failure the
     * whole checkout/import flow exists to prevent.
     *
     * <p>So the removal is routed through the server the same way a player typing
     * into chat does it: {@code LocalPlayer.connection} is a public
     * {@code ClientPacketListener} whose {@code sendCommand(String)} is what
     * {@code ChatScreen} calls for any message starting with {@code /} (passing
     * {@code msg.substring(1)}), which is why the string built below carries no
     * leading slash. The server parses and executes it against the real
     * {@code ServerPlayer} and broadcasts the resulting container change back, so
     * the slot is genuinely, authoritatively empty.
     *
     * <p>Note this inherits vanilla's permission gate: {@code /item} is registered
     * with {@code Commands.LEVEL_GAMEMASTERS}, so it only takes effect where the
     * player has permission level 2 (cheats enabled in singleplayer, op on a
     * server). Where it does not, the removal simply does not happen and the
     * server's state is untouched — no silent local desync.
     *
     * @param slotIndex a raw {@link Inventory} index as produced by
     *                  {@link #scanForImport}, translated to the command
     *                  argument's own slot-name scheme by {@link #commandSlotName}
     * @param useNamespacedCommands see {@link dev.nategriff.mmocpg.VaultConfig#load}
     *                              — {@code false} on vanilla, {@code true} only
     *                              for a Bukkit-family server with a plugin
     *                              shadowing {@code /item}
     */
    public static void removeImportedStack(LocalPlayer player, int slotIndex, boolean useNamespacedCommands) {
        player.connection.sendCommand(buildRemoveCommand(slotIndex, useNamespacedCommands));
    }

    /**
     * Builds {@link #removeImportedStack}'s command string without sending it,
     * so its exact grammar is testable the same way {@code CheckoutTab.buildGiveCommand}
     * is — the {@code minecraft:} prefix toggle is otherwise unverifiable
     * without a live server.
     *
     * <p>The {@code with} argument's item id is bare {@code air}, not
     * {@code minecraft:air} — issue #78's live-testing follow-up. An earlier
     * version of this method reasoned that a resource-location item id should
     * stay namespaced unconditionally, on the theory that vanilla's own
     * {@code ItemArgument}/{@code ItemInput} parser treats an unqualified id
     * as shorthand for the {@code minecraft:} namespace either way. Confirmed
     * live against a real Bukkit-family server with a plugin shadowing
     * {@code /item} (the exact {@code useNamespacedCommands = true} case this
     * toggle exists for): that server's own reimplementation of the item
     * argument rejected the explicit {@code minecraft:} prefix on {@code air}
     * specifically, even though the bare {@code item}/{@code minecraft:item}
     * command-name toggle itself worked as designed. Bare {@code air} is used
     * unconditionally now — it already worked on vanilla (where an unqualified
     * id has always been valid), and it is what actually works on the plugin
     * case this toggle is for.
     */
    static String buildRemoveCommand(int slotIndex, boolean useNamespacedCommands) {
        String itemCommandName = useNamespacedCommands ? "minecraft:item" : "item";
        return itemCommandName + " replace entity @s " + commandSlotName(slotIndex) + " with air";
    }

    /**
     * Issues #76/#78's actual fix for the import/sell duplication bug: sends
     * {@link #removeImportedStack} and then confirms it took effect by
     * re-reading the same slot back, rather than trusting the fire-and-forget
     * send and immediately telling the vault the item is gone.
     *
     * <p>{@code onResult} receives {@code true} once the slot reads back
     * empty, or {@code false} once {@link #CONFIRM_MAX_ATTEMPTS} read-backs
     * have all still shown the original stack — a permission failure
     * (no gamemaster level), a shadowed command (EssentialsX et al., see
     * {@code VaultConfig#useNamespacedCommands}'s history), or ordinary
     * packet loss all look identical from here: the slot never changed.
     * Callers must not call the vault until {@code onResult} reports {@code
     * true}, and must leave the stack alone (nothing left to undo — it was
     * never removed) when it reports {@code false}. See {@link
     * #confirmSlotState} for the retry/backoff/marshalling mechanics this
     * wraps.
     *
     * @param delayScheduler production callers pass {@link
     *                       #PRODUCTION_DELAY_SCHEDULER}; a test passes a fake
     *                       that runs its queued checks on demand instead of
     *                       waiting on the real clock
     * @param renderThreadExecutor where the read-back itself, and {@code
     *                             onResult}, run — {@code Minecraft.getInstance()::execute}
     *                             in production, matching every other
     *                             background-to-render-thread hop in this mod
     */
    public static void removeImportedStackAndConfirm(
        LocalPlayer player,
        int slotIndex,
        boolean useNamespacedCommands,
        DelayScheduler delayScheduler,
        Executor renderThreadExecutor,
        Consumer<Boolean> onResult
    ) {
        ItemStack before = player.getInventory().getItem(slotIndex).copy();
        long heldAtMost = countHeld(player, before) - before.getCount();
        removeImportedStack(player, slotIndex, useNamespacedCommands);
        confirmSlotState(() -> player.getInventory().getItem(slotIndex),
            lateNeedsFewer(expectEmptySlot(), () -> countHeld(player, before), heldAtMost),
            delayScheduler, renderThreadExecutor,
            confirmed -> onResult.accept(confirmed && isLivingPlayer(player)));
    }

    /**
     * Whether {@code player} is still the one in the world, and alive.
     *
     * <p>A death empties the inventory too, and drops it on the ground, so nothing
     * read from a dead or replaced player counts as removed by the command.
     */
    public static boolean isLivingPlayer(LocalPlayer player) {
        return Minecraft.getInstance().player == player && player.isAlive();
    }

    /** How many of exactly this item the player holds, the cursor included. */
    private static long countHeld(LocalPlayer player, ItemStack like) {
        Inventory inventory = player.getInventory();
        long held = 0;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (ItemStack.isSameItemSameComponents(stack, like)) {
                held += stack.getCount();
            }
        }
        ItemStack carried = player.containerMenu.getCarried();
        if (ItemStack.isSameItemSameComponents(carried, like)) {
            held += carried.getCount();
        }
        return held;
    }

    /** See {@link #QUICK_CONFIRM_ATTEMPTS}. The result counts attempts, so use it once. */
    static Predicate<ItemStack> lateNeedsFewer(
        Predicate<ItemStack> slotMatches, LongSupplier heldNow, long heldAtMost
    ) {
        AtomicInteger attempts = new AtomicInteger();
        return stack -> {
            int attempt = attempts.incrementAndGet();
            return slotMatches.test(stack)
                && (attempt <= QUICK_CONFIRM_ATTEMPTS || heldNow.getAsLong() <= heldAtMost);
        };
    }

    /**
     * Replaces the stack at {@code slotIndex} with a freshly built stack of
     * {@code remainingQuantity} of the same item — same durability, same
     * enchantments, a full component override — instead of clearing the slot
     * outright. This is issue #58's fix for inventory-mode Sell ignoring the
     * selected quantity: {@link #removeImportedStack} can only ever empty a
     * whole slot, which is correct after a sale that took the entire stack
     * but silently destroys the remainder, for free, after a sale that took
     * only part of it (selling x1 against a stack of 9 must leave 8 behind,
     * not remove all 9). Call this only when {@code remainingQuantity > 0};
     * a sale that consumed the whole stack should still go through {@link
     * #removeImportedStack}, the same whole-slot-clear path as before — see
     * {@code ShopTab.StackAdjuster}'s only implementation for where that
     * branch is made.
     *
     * <h2>Why one atomic command rather than sell-then-give-back</h2>
     *
     * <p>Issue #58's brief weighed two fixes: this one, or selling only the
     * needed amount, clearing the whole slot the existing way, and then
     * issuing a separate {@code /give} for the excess. This method won
     * because it has the smaller failure window. {@link #removeImportedStack}
     * already documents that a command sent through {@code
     * LocalPlayer.connection.sendCommand} is fire-and-forget — this mod has
     * no way to confirm the server actually applied it — and that risk is
     * pre-existing and already accepted everywhere a command is the only way
     * to touch the authoritative inventory. A single replace command does not
     * add to that risk: either it lands and the slot holds exactly {@code
     * remainingQuantity}, or it does not and the slot still holds the
     * original, untouched stack (same "no silent local desync" property
     * {@link #removeImportedStack}'s own javadoc describes for a permission
     * failure) — there is no window in between where only half of the
     * operation has happened, because there is only one operation. A
     * sell-then-give-back split would instead have a real gap: a crash (or a
     * lost connection) between the sell call and the give-back command would
     * leave the vault paid and the excess never returned, with no way for
     * this client-only mod to notice or recover. One command closes that gap
     * entirely rather than narrowing it.
     *
     * <h2>The command's exact shape (verified against 26.2, not guessed)</h2>
     *
     * <p>{@code item replace entity <targets> <slot> with <item> [<count>]} —
     * read directly out of {@code ItemCommands.class}'s decompiled bytecode
     * (26.2's merged-deobf jar), not assumed from memory of older versions.
     * The {@code entity} branch under {@code item replace} builds ({@code
     * javap -v} on {@code register}'s bytecode): {@code literal("entity") ->
     * argument("targets", EntityArgument.entities()) -> argument("slot",
     * SlotArgument.slot()) -> literal("with") -> argument("item",
     * ItemArgument.item(ctx))}, which by itself executes {@code
     * lambda$register$6} (count defaults to the literal {@code 1}, via a bare
     * {@code iconst_1} — no argument node read), with an optional {@code
     * argument("count", IntegerArgumentType.integer(1, 99))} attached after
     * it that executes {@code lambda$register$7} instead, reading the count
     * argument via {@code IntegerArgumentType.getInteger}. Both lambdas end
     * the same way: {@code ItemInput.createItemStack(count)} then {@code
     * setEntityItem(source, targets, slot, stack)}. {@code
     * ItemInput.createItemStack} (also read from its own decompiled
     * bytecode) builds a brand-new {@code new ItemStack(item, count,
     * components)} — a full replacement, components included, not a merge —
     * and throws {@code ERROR_STACK_TOO_BIG} if {@code count} exceeds the
     * item's max stack size. That can never happen here: {@code
     * remainingQuantity} is always less than the original stack's own
     * (already-legal) count, by construction — see {@code
     * ShopTab.dispatchRowSellStack}.
     *
     * <p>{@code <item>} is the exact same {@code ItemArgument}/{@code
     * ItemInput} grammar {@code CheckoutTab.buildGiveCommand} already
     * verified against 26.2 for {@code /give} — see that method's class
     * javadoc ("The command's exact shape") for the bracketed-component
     * syntax, the {@code minecraft:damage} absolute-integer-taken semantics
     * and the {@code minecraft:enchantments} bare id-to-level map with no
     * {@code levels} wrapper. Not re-derived here; {@link #itemArgument}
     * below reuses exactly that grammar, just fed from a different source of
     * truth than {@code buildGiveCommand}'s — see its own javadoc for why.
     *
     * @param item the scanned stack's own item data — {@link
     *             ScannedStack#item()} — read directly off the live {@link
     *             ItemStack} by {@link #toImportItem}, not reconstructed from
     *             anything the vault sent back
     * @param remainingQuantity must be at least 1; the {@code with <item>
     *                          <count>} grammar's {@code count} argument is
     *                          registered {@code integer(1, 99)}, so 0 would
     *                          fail the whole command's parse rather than
     *                          leaving an empty stack — call {@link
     *                          #removeImportedStack} instead for that case
     * @param useNamespacedCommands see {@link dev.nategriff.mmocpg.VaultConfig#load}
     *                              — {@code false} on vanilla, {@code true} only
     *                              for a Bukkit-family server with a plugin
     *                              shadowing {@code /item}
     */
    public static void reduceImportedStack(
        LocalPlayer player,
        int slotIndex,
        VaultApiClient.ImportItem item,
        long remainingQuantity,
        boolean useNamespacedCommands
    ) {
        player.connection.sendCommand(buildReduceCommand(slotIndex, item, remainingQuantity, useNamespacedCommands));
    }

    /**
     * Builds {@link #reduceImportedStack}'s command string without sending it,
     * so its exact grammar is testable the same way {@link #buildRemoveCommand}
     * and {@code CheckoutTab.buildGiveCommand} are.
     */
    static String buildReduceCommand(
        int slotIndex,
        VaultApiClient.ImportItem item,
        long remainingQuantity,
        boolean useNamespacedCommands
    ) {
        String itemCommandName = useNamespacedCommands ? "minecraft:item" : "item";
        return itemCommandName + " replace entity @s " + commandSlotName(slotIndex)
            + " with " + itemArgument(item) + " " + remainingQuantity;
    }

    /**
     * {@link #reduceImportedStack}'s counterpart to {@link
     * #removeImportedStackAndConfirm} — sends the reduce command and confirms
     * the slot actually ends up holding exactly {@code remainingQuantity} of
     * {@code item.nativeItemId()} before {@code onResult} reports success.
     * See {@link #removeImportedStackAndConfirm}'s javadoc for the full
     * reasoning; this differs only in which post-state {@link
     * #expectReducedTo} checks for.
     */
    public static void reduceImportedStackAndConfirm(
        LocalPlayer player,
        int slotIndex,
        VaultApiClient.ImportItem item,
        long remainingQuantity,
        boolean useNamespacedCommands,
        DelayScheduler delayScheduler,
        Executor renderThreadExecutor,
        Consumer<Boolean> onResult
    ) {
        ItemStack before = player.getInventory().getItem(slotIndex).copy();
        long heldAtMost = countHeld(player, before) - (before.getCount() - remainingQuantity);
        reduceImportedStack(player, slotIndex, item, remainingQuantity, useNamespacedCommands);
        confirmSlotState(() -> player.getInventory().getItem(slotIndex),
            lateNeedsFewer(expectReducedTo(item.nativeItemId(), remainingQuantity),
                () -> countHeld(player, before), heldAtMost),
            delayScheduler, renderThreadExecutor,
            confirmed -> onResult.accept(confirmed && isLivingPlayer(player)));
    }

    /**
     * Builds the bracketed {@code <item>} argument — native id plus any
     * component overrides — for {@link #buildReduceCommand}. Structurally
     * this is {@code CheckoutTab.buildGiveCommand}'s item-argument
     * construction ({@code nativeItemId} plus {@link #damageOverride} and
     * {@link #enchantmentsOverride} joined in brackets), not reinvented here,
     * but it is a deliberate sibling rather than a call into that method's
     * own {@code damageOverride}/{@code enchantmentsOverride} helpers — see
     * each of those methods' own javadoc for why the input shape genuinely
     * differs enough that sharing code would mean bolting a fraction-based,
     * registry-validating API onto data that is neither.
     */
    private static String itemArgument(VaultApiClient.ImportItem item) {
        List<String> overrides = new ArrayList<>();
        String damage = damageOverride(item);
        if (damage != null) {
            overrides.add(damage);
        }
        String enchantments = enchantmentsOverride(item);
        if (enchantments != null) {
            overrides.add(enchantments);
        }
        StringBuilder itemArgument = new StringBuilder(item.nativeItemId());
        if (!overrides.isEmpty()) {
            itemArgument.append('[').append(String.join(",", overrides)).append(']');
        }
        return itemArgument.toString();
    }

    /**
     * {@code minecraft:damage}'s absolute-damage-taken value, computed
     * directly from {@link VaultApiClient.ImportItem#currentDurability()} and
     * {@link VaultApiClient.ImportItem#maxDurability()}.
     *
     * <p>Deliberately not {@code CheckoutTab.damageOverride}, and not merely
     * for visibility reasons: that method exists to convert the vault's wire
     * format — a {@code durabilityFraction}, because a checkout session only
     * ever stores a fraction — into the component's absolute integer, and its
     * {@code Math.round(fraction * maxDamage)} step is a deliberate,
     * necessary lossy conversion for data that only ever existed as a
     * fraction. {@link VaultApiClient.ImportItem} was never a fraction: {@link
     * #toImportItem} reads {@code currentDurability} and {@code
     * maxDurability} as exact integers straight off the live {@link
     * ItemStack} moments before this runs. Routing that exact data through a
     * fraction and back would introduce a rounding step that does not need to
     * exist, for a value this method can instead compute exactly with a
     * single subtraction. Both methods still agree on what the component
     * wants — a clamped, non-negative "damage taken" integer, matching {@code
     * DataComponents}'s {@code NON_NEGATIVE_INT} codec — CheckoutTab's own
     * javadoc verifies that codec against 26.2 and it is not re-verified
     * here.
     */
    static String damageOverride(VaultApiClient.ImportItem item) {
        Long currentDurability = item.currentDurability();
        Long maxDurability = item.maxDurability();
        if (currentDurability == null || maxDurability == null || maxDurability <= 0) {
            return null;
        }
        long damage = maxDurability - currentDurability;
        damage = Math.max(0, Math.min(maxDurability, damage));
        return "minecraft:damage=" + damage;
    }

    /**
     * {@code minecraft:enchantments}'s bare id-to-level map, built from
     * {@link VaultApiClient.ImportItem#enchantments()}.
     *
     * <p>Deliberately not {@code CheckoutTab.enchantmentsOverride}: that
     * method parses {@code enchant:<id>:<level>} tag strings — the vault's
     * wire format for a session item's enchantments — and, because those
     * strings arrived over the network from a vault that could be behind a
     * different game version, validates each id against a live {@code
     * Registry<Enchantment>} before trusting it, dropping anything this game
     * does not actually have. {@link VaultApiClient.EnchantmentReport} never
     * goes through that wire hop: {@link #toImportItem} builds it directly
     * from {@link net.minecraft.world.item.enchantment.EnchantmentHelper}
     * reading the live stack this instant, so every entry already names a
     * real, currently-registered enchantment on this exact game — there is
     * nothing to validate, and no registry needs threading in here the way
     * {@code CheckoutTab.claim} threads one into {@code enchantmentsOverride}.
     * The one thing still worth guarding, defensively, is {@code level}: the
     * component's codec is {@code Codec.intRange(1, 255)}
     * ({@link ItemDisplay#MIN_ENCHANT_LEVEL}/{@link
     * ItemDisplay#MAX_ENCHANT_LEVEL}, the same constants {@code
     * CheckoutTab.enchantmentsOverride} checks against), and one bad entry
     * would fail the whole component — and with it the whole command —
     * rather than costing just that one enchantment.
     */
    static String enchantmentsOverride(VaultApiClient.ImportItem item) {
        List<VaultApiClient.EnchantmentReport> reports = item.enchantments();
        if (reports == null || reports.isEmpty()) {
            return null;
        }
        List<String> entries = new ArrayList<>();
        for (VaultApiClient.EnchantmentReport report : reports) {
            if (report.id() == null || report.id().isEmpty()) {
                continue;
            }
            long level = report.level();
            if (level < ItemDisplay.MIN_ENCHANT_LEVEL || level > ItemDisplay.MAX_ENCHANT_LEVEL) {
                continue;
            }
            // Bare path stored by toImportItem defaults to the minecraft
            // namespace on the way back in — see that method's own comment.
            entries.add("\"minecraft:" + report.id() + "\":" + level);
        }
        if (entries.isEmpty()) {
            return null;
        }
        return "minecraft:enchantments={" + String.join(",", entries) + "}";
    }

    /**
     * Translates a raw {@link Inventory} slot index (0-42) into the slot name the
     * {@code /item} command's slot argument expects.
     *
     * <p>The two schemes are not the same numbering, and treating them as one is
     * the easy way to delete the wrong item. {@code Inventory} builds its
     * {@code EQUIPMENT_SLOT_MAPPING} from {@code EquipmentSlot.getIndex(36)} for
     * the four armour slots plus hardcoded 40/41/42 for offhand/body/saddle, while
     * the command argument's names come from {@code SlotRanges}, which feeds the
     * same {@code getIndex(base)} formula entirely different bases (98 for
     * {@code weapon.*}, 100 for {@code armor.*}, 105 for {@code armor.body}, 106
     * for {@code saddle}). Only the flat 0-35 storage range happens to agree
     * numerically, because {@code SlotRanges} registers {@code container.N} at
     * offset 0.
     *
     * @throws IllegalArgumentException if the index is outside the range this
     *         mapping was verified against. Deliberately loud rather than falling
     *         through to {@code "container." + slotIndex}: {@code container.} is
     *         registered all the way up to 53, so a future version that grows
     *         {@code Inventory} past 42 would otherwise quietly point the command
     *         at some unrelated slot and destroy the wrong stack.
     */
    private static String commandSlotName(int slotIndex) {
        return switch (slotIndex) {
            case 36 -> "armor.feet";   // EquipmentSlot.FEET.getIndex(36)
            case 37 -> "armor.legs";   // EquipmentSlot.LEGS.getIndex(36)
            case 38 -> "armor.chest";  // EquipmentSlot.CHEST.getIndex(36)
            case 39 -> "armor.head";   // EquipmentSlot.HEAD.getIndex(36)
            case Inventory.SLOT_OFFHAND -> "weapon.offhand";
            case Inventory.SLOT_BODY_ARMOR -> "armor.body";
            case Inventory.SLOT_SADDLE -> "saddle";
            default -> {
                if (slotIndex < 0 || slotIndex >= Inventory.INVENTORY_SIZE) {
                    throw new IllegalArgumentException("unmapped inventory slot index: " + slotIndex);
                }
                yield "container." + slotIndex;
            }
        };
    }
}
