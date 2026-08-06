package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Pulls an active checkout session's items back into the game.
 *
 * <h2>Why this issues a {@code /give} command instead of building an ItemStack</h2>
 *
 * <p>This is the grant-direction mirror of {@link InventoryScanner#removeImportedStack},
 * and it fails the same way if done naively. The mod is {@code "environment": "client"}
 * (see {@code fabric.mod.json}) with no server-side half, not even in singleplayer,
 * where the integrated server is a logically separate environment reached over the
 * ordinary network protocol. {@link LocalPlayer}'s inventory is the client's own
 * prediction and rendering copy; the authoritative stacks live on the server's
 * {@code ServerPlayer}. So constructing an {@link ItemStack} and calling
 * {@code player.getInventory().add(stack)} would make the item appear locally and
 * then silently vanish on the next routine server-to-client inventory sync — while
 * the session that paid for it has already been spent. That is item <em>loss</em>,
 * the same class of bug as the duplication the import side had, and worse from the
 * player's side because they lose something they paid vault capacity for.
 *
 * <p>The claim therefore goes through the server exactly the way the removal does:
 * {@code LocalPlayer.connection} is a public {@code ClientPacketListener} whose
 * {@code sendCommand(String)} is what {@code ChatScreen} calls for any message
 * starting with {@code /} (passing {@code msg.substring(1)}), which is why the
 * strings built below carry no leading slash.
 *
 * <p>Note this inherits vanilla's permission gate: {@code GiveCommand} registers
 * with {@code Commands.LEVEL_GAMEMASTERS}, so it only takes effect where the player
 * has permission level 2 (cheats enabled in singleplayer, op on a server) — the same
 * gate {@code /item} imposes on the import side. Where the player lacks it, nothing
 * is given and the server's state is untouched.
 *
 * <h2>The command's exact shape (verified against 26.2, not guessed)</h2>
 *
 * <p>{@code give <targets> <item> [<count>]}, per {@code GiveCommand.register}:
 * {@code literal("give") -> argument("targets", EntityArgument.players()) ->
 * argument("item", ItemArgument.item(ctx)) -> [optional] argument("count",
 * IntegerArgumentType.integer(1))}. {@code count} must therefore be at least 1.
 *
 * <p>Per-item component overrides ride on the item argument in brackets.
 * {@code ItemParser} spells the grammar out in constants — {@code '['} opens,
 * {@code ']'} closes, {@code ','} separates, {@code '='} assigns — reads each
 * component's key with {@code Identifier.read} against
 * {@code BuiltInRegistries.DATA_COMPONENT_TYPE}, and parses each value as SNBT
 * through that component's own codec. So the value's shape is dictated by the
 * codec, and both of the ones used here were read out of 26.2's source rather
 * than carried over from an older version:
 * <ul>
 *   <li>{@code minecraft:damage} — {@code DataComponents} registers id
 *       {@code "damage"} with {@code ExtraCodecs.NON_NEGATIVE_INT}, so the value
 *       is a bare integer and must not go below zero. It is absolute damage
 *       <em>taken</em>, not a fraction, which is why {@link #buildGiveCommand}
 *       needs an item's {@code getMaxDamage()} to convert the vault's
 *       {@code durabilityFraction}.</li>
 *   <li>{@code minecraft:enchantments} — {@code DataComponents} registers id
 *       {@code "enchantments"} with {@code ItemEnchantments.CODEC}, which in 26.2
 *       is {@code Codec.unboundedMap(Enchantment.CODEC, Codec.intRange(1, 255))}:
 *       a <em>bare</em> map of enchantment id to level. There is no {@code levels}
 *       wrapper key. That wrapper existed in 1.20.5-1.21.4, when the component
 *       still carried a sibling {@code show_in_tooltip} flag and so needed a record
 *       codec; the flag moved to {@code TooltipDisplay} and the record codec went
 *       with it. Emitting {@code {levels:{...}}} here would make the map codec try
 *       to resolve {@code "levels"} as an enchantment id, failing the component
 *       parse and with it the entire command — the player would get nothing.
 *       {@code Enchantment.CODEC} is {@code RegistryFixedCodec.create(...)}, i.e. a
 *       plain id string, and keys are quoted because SNBT bare keys cannot contain
 *       the {@code ':'} of a namespaced id.</li>
 * </ul>
 *
 * <p>The one thing not verifiable without a live game is whether a real server
 * accepts the assembled string end to end; every individual piece of the grammar
 * above is read from 26.2's own parser, but the concatenation is not exercised until
 * the manual checkpoint.
 *
 * <h2>Why the claim closes the vault session out</h2>
 *
 * <p>{@link #claim} finishes by calling {@code POST /api/sessions/{id}/reconcile}
 * with {@code quantity: 0} for every item it actually sent a {@code give} for.
 * That is not bookkeeping politeness — without it the round trip does not close:
 * the vault's abandon sweeper ({@code reconcile.SweepAbandonedSessions}, started
 * from {@code cmd/vault/main.go} on a 60s tick with a 5 minute timeout) flips any
 * session that has neither heartbeated nor reconciled to {@code Abandoned} and
 * puts every item it holds into {@code Locked}, a state Phase 1 ships no recovery
 * tooling for. A claim that never reconciled would therefore leave the player's
 * items looking fine in-game and permanently bricked in the vault about five
 * minutes later.
 *
 * <p>{@code quantity: 0} is read by the vault's {@code Reconcile} handler as
 * {@code Consumed} — the item leaves the vault for good — and that is the honest
 * model for Phase 1: this mod does not track a claimed item afterwards, so a claim
 * <em>is</em> the item permanently leaving the vault, and it comes back only through
 * a fresh Import. Items deliberately skipped (an id this game cannot honour) are
 * left out of the reported list on purpose: {@code Reconcile} returns every session
 * item it was <em>not</em> told about to {@code Stored}, which is exactly right for
 * something that never reached the player.
 */
public class CheckoutTab implements VaultTab {
    private static final int BUTTON_WIDTH = 200;
    private static final int BUTTON_HEIGHT = 20;
    private static final int BUTTON_Y_OFFSET = -10;
    private static final int STATUS_Y_OFFSET = 16;
    private static final int STATUS_MAX_WIDTH = 280;
    private static final int STATUS_SIDE_MARGIN = 20;
    private static final int STATUS_MIN_WIDTH = 80;
    private static final int OPAQUE_WHITE = 0xFFFFFFFF;

    /** {@code ItemEnchantments}'s {@code LEVEL_CODEC} is {@code Codec.intRange(1, 255)}. */
    private static final int MIN_ENCHANT_LEVEL = 1;
    private static final int MAX_ENCHANT_LEVEL = 255;

    /** {@code GiveCommand} registers {@code count} as {@code IntegerArgumentType.integer(1)}. */
    private static final int MIN_GIVE_COUNT = 1;

    private static final String ENCHANT_TAG_PREFIX = "enchant:";
    /** {@code enchant:<id>:<level>} — see {@link InventoryScanner}'s note on the bare-path id. */
    private static final int ENCHANT_TAG_PARTS = 3;

    /**
     * Not {@code volatile}, for {@link ImportTab}'s reason: every write happens in
     * {@link #build} or in the button's {@code onPress}, the only read is in
     * {@link #renderExtra}, and all three run on the render thread because the
     * fetch and the sends below are fully synchronous.
     */
    private String statusMessage = "";

    /**
     * The <em>detail</em> response from {@code GET /api/sessions/{id}}, never the one
     * from the active-session lookup — see {@link #build} for why only the former
     * carries items.
     */
    private VaultApiClient.SessionResponse sessionDetail;

    /** Stashed in {@link #build} because {@link #renderExtra} needs the font and dimensions. */
    private VaultScreen screen;

    @Override
    public String label() {
        return "Checkout";
    }

    /**
     * Two calls, not one, because no single vault route answers both questions.
     *
     * <p>{@code GET /api/players/me/sessions/active} (the vault's {@code Active}
     * handler) writes only {@code {"id", "gameId", "status"}} — it has no
     * {@code items} key at all, so Gson leaves {@link VaultApiClient.SessionResponse#items()}
     * null and every downstream read sees an empty session. The item list lives
     * behind {@code GET /api/sessions/{id}} (the {@code Get} handler), which runs
     * {@code loadSessionItems} to resolve each checked-out row back to a native
     * item id. The vault's own end-to-end contract test claims in exactly this
     * order for exactly this reason.
     *
     * <p>The second call needs no extra auth or ownership handling: both routes sit
     * in the same {@code RequireAdapterTokenOrSession} group, so the one bearer
     * token covers both, and {@code Get} already 403s a session the caller does not
     * own before it returns anything.
     */
    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        VaultApiClient.SessionResponse active;
        try {
            active = screen.client().getActiveSession("minecraft");
        } catch (VaultApiClient.VaultApiException e) {
            sessionDetail = null;
            statusMessage = e.statusCode == 404
                ? "No active checkout — start one on the dashboard."
                : "Failed to check for a session: " + e.getMessage();
            return;
        } catch (InterruptedException e) {
            // Re-assert rather than swallow, matching WalletTab/MyVaultTab —
            // whatever owns this thread's interruption policy still needs it.
            Thread.currentThread().interrupt();
            sessionDetail = null;
            statusMessage = "Failed to check for a session (interrupted).";
            return;
        } catch (Exception e) {
            sessionDetail = null;
            statusMessage = "Failed to check for a session: " + e.getMessage();
            return;
        }

        // A 2xx with an unusable body still has to be caught here: Gson hands back
        // null for an empty body and leaves any absent field null, so neither the
        // envelope nor its id is assumed present just because the call did not throw.
        if (active == null || active.id() == null || active.id().isEmpty()) {
            sessionDetail = null;
            statusMessage = "Active session lookup returned no session id.";
            return;
        }

        try {
            sessionDetail = screen.client().getSession(active.id());
        } catch (VaultApiClient.VaultApiException e) {
            sessionDetail = null;
            statusMessage = "Failed to load session details: " + e.getMessage();
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sessionDetail = null;
            statusMessage = "Failed to load session details (interrupted).";
            return;
        } catch (Exception e) {
            sessionDetail = null;
            statusMessage = "Failed to load session details: " + e.getMessage();
            return;
        }

        List<VaultApiClient.SessionItem> items = sessionItems();
        if (items.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            statusMessage = "Active session, but it holds no items.";
            return;
        }

        statusMessage = "Active session with " + items.size() + " item(s).";
        screen.addRenderableWidget(Button.builder(Component.literal("Claim"), this::claim)
            .bounds(
                screen.width / 2 - BUTTON_WIDTH / 2,
                screen.height / 2 + BUTTON_Y_OFFSET,
                BUTTON_WIDTH,
                BUTTON_HEIGHT
            )
            .build());
    }

    /**
     * Sends one {@code give} per session item, then closes the vault session out
     * with a reconcile — see this class's javadoc for why the reconcile is
     * load-bearing rather than tidy-up.
     *
     * <p>The reconcile is also what makes re-claiming structurally impossible
     * rather than merely discouraged: once the session is {@code Reconciled}, the
     * vault's {@code Active} lookup 404s, so switching tabs away and back re-runs
     * {@link #build} and lands on "No active checkout" instead of a fresh Claim
     * button.
     *
     * <p>The button is always disabled afterwards, whether or not anything was
     * actually sent and regardless of the reconcile's outcome. A close is
     * attempted unconditionally, including when every item was skipped (an empty
     * report still closes the session and frees its items back to {@code Stored}
     * — see {@link #closeSession}), and the reconcile is the <em>last</em> thing
     * to happen and can itself fail over the network. The {@code give} packets
     * cannot be un-sent — {@code sendCommand} enqueues and returns without
     * waiting for the server to execute — so a second click after a failed
     * reconcile would duplicate items against a session that is still open.
     * Disabling unconditionally is the only option that never re-sends; the
     * failure is surfaced in the status line instead.
     */
    private void claim(Button button) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            statusMessage = "No player in world — open this from in-game.";
            return;
        }
        List<VaultApiClient.SessionItem> items = sessionItems();
        if (items.isEmpty()) {
            statusMessage = "Nothing to claim.";
            return;
        }

        // Enchantments are a *dynamic* registry — its contents come from the server's
        // datapacks over the network, not from a static class like BuiltInRegistries —
        // so the only honest source is the connected player's own RegistryAccess.
        // Resolved once here rather than per item: it is the same registry for every
        // command in this batch.
        Registry<Enchantment> enchantmentRegistry = player.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);

        int sent = 0;
        List<VaultApiClient.LiveItemState> claimedStates = new ArrayList<>();
        for (VaultApiClient.SessionItem sessionItem : items) {
            String command = buildGiveCommand(sessionItem, enchantmentRegistry);
            if (command == null) {
                continue;
            }
            player.connection.sendCommand(command);
            sent++;
            // The reported state is keyed by the *canonical* item id, not the
            // native one. A row with no canonical id cannot be reported at all,
            // so it is simply left out and the vault returns it to Stored — the
            // only available outcome, and unreachable in practice since the Go
            // handler always writes an id.
            if (sessionItem.item() != null && sessionItem.item().id() != null) {
                claimedStates.add(new VaultApiClient.LiveItemState(sessionItem.item().id(), null, 0L));
            }
        }

        int skipped = items.size() - sent;
        StringBuilder status = new StringBuilder()
            .append("Sent claim command for ").append(sent)
            .append(" of ").append(items.size()).append(" item(s) — check your inventory.");
        if (skipped > 0) {
            // Silent skips would look like the vault lost the item, so name them.
            status.append(' ').append(skipped)
                .append(" skipped (unknown item id — this game may not have that item).");
        }

        // Forces the world to disk before the vault is told these items are
        // Consumed — see requestWorldSave's javadoc for why this specific
        // ordering, and for the honest limits of what it does and doesn't fix.
        if (sent > 0) {
            requestWorldSave(player);
        }

        // Always attempt to close the session, even when sent == 0 (every item was
        // skipped): an all-skipped claim still leaves the session Active with the
        // same sweeper-Locks-everything exposure as a normal claim would, and an
        // empty claimedStates list is not a no-op here — the vault's Reconcile
        // handler treats "reported nothing" as "return everything in the session
        // to Stored, then close it," which is exactly the right outcome when
        // nothing was actually given to the player.
        boolean closed = closeSession(claimedStates, status);
        button.active = false;
        button.setMessage(Component.literal(closed ? "Claimed — vault session closed" : "Claim sent"));
        statusMessage = status.toString();
    }

    /**
     * Forces an immediate, flushed world save via {@code /save-all flush}, sent
     * before {@link #closeSession} rather than after.
     *
     * <p>This exists for a specific, reported failure: {@code give}'s effect on
     * the world only survives a crash if it has already been written to disk.
     * Minecraft otherwise autosaves on its own schedule (minutes apart by
     * default), and {@link #closeSession} marks the claimed items {@code
     * Consumed} — permanently gone from the vault — as soon as the reconcile
     * call returns. A crash landing between an unset claim and the next
     * autosave used to mean the item was gone from the world save (never
     * persisted) <em>and</em> already {@code Consumed} server-side: a genuine
     * double loss, not just a duplication risk. Sending this first, before the
     * vault is told anything is Consumed, means that if a crash does land in
     * that window, the world has already been asked to save the given items
     * before the vault gives up its copy.
     *
     * <p>This is a mitigation, not a guarantee, and is deliberately scoped as
     * one — see GitHub issue #20 for the fuller design discussion this was
     * intentionally kept out of. {@code sendCommand} is fire-and-forget, the
     * same as every other command this class sends, so there is still no
     * confirmation the save actually finished before {@link #closeSession}
     * runs right after it; closing that gap for real would mean either
     * blocking on a save-complete signal (this mod has no reliable one — the
     * chat feedback {@code save-all} sends back is exactly the kind of
     * string-matching this codebase avoids everywhere else) or building actual
     * two-phase-commit semantics between the vault and the world save, which
     * is out of scope for a Phase 1 stability pass. What this narrows the risk
     * window down to is "however long {@code save-all flush} takes to
     * complete for one small singleplayer world" — typically well under a
     * second — instead of "up to a full autosave interval," which is the
     * concrete improvement this issue asked for. Note this synchronously
     * stalls the integrated server's own thread (not the render thread — no
     * repeat of issue #27) for that duration, so a brief tick hitch right
     * after Claim is expected and is this fix working, not a regression.
     *
     * <p>This specifically works because {@code /give} writes to the
     * player's own data file ({@code playerdata/<uuid>.dat}), and {@code
     * MinecraftServer.saveEverything} saves player data before it saves
     * chunks — confirmed via decompiled source. A command that only forced a
     * chunk save would not have covered what this fix exists to protect.
     *
     * <p>{@code save-all} requires permission level 4 ({@code
     * Commands.LEVEL_OWNERS}, confirmed via decompiled {@code
     * SaveAllCommand.java}) rather than {@code give}/{@code item}'s level 2 —
     * a stricter gate than the rest of this mod relies on. A singleplayer
     * world with cheats enabled grants the local player every permission
     * level, the same gate that already makes {@code give} work, so this does
     * not add a new permission requirement in practice; on a dedicated server
     * it would need a level-4 op specifically, one tier above what claiming
     * already needs.
     *
     * <p>Only fires in singleplayer ({@code Minecraft.isLocalServer()} —
     * confirmed via decompiled source to track exactly "connected to our own
     * integrated server," flipping true when it starts and false on
     * disconnect from any world), because the reasoning above is entirely
     * about the <em>client</em> crashing and taking an unsaved integrated
     * server down with it. On a real dedicated/hosted server the client
     * disconnecting has no effect on the server's own independent save
     * schedule, so there is nothing this call protects against there — and
     * live multiplayer testing confirmed it costs something real instead: a
     * visible lag spike, plus a startling (if harmless) visual glitch where
     * claimed items briefly render as both in-inventory and dropped on the
     * ground until the save finishes. See GitHub issue #35.
     */
    private static void requestWorldSave(LocalPlayer player) {
        if (!Minecraft.getInstance().isLocalServer()) {
            return;
        }
        player.connection.sendCommand("save-all flush");
    }

    /**
     * Reports every claimed item as consumed and closes the session, appending a
     * warning to {@code status} if that fails. {@code claimedStates} may
     * legitimately be empty (nothing in the session resolved to a real item) —
     * this still calls {@code reconcile} with an empty list rather than skipping
     * the call, since an empty report is how the vault is told "close this
     * session, return everything in it to Stored."
     *
     * <p>Nothing here rethrows. By the time this runs the {@code give} packets are
     * already on the wire and cannot be recalled, so a thrown exception would
     * abort the button handler mid-way — leaving the button enabled and armed to
     * duplicate — while changing nothing about what the player already received.
     * A failed reconcile leaves the session Active, which means the abandon
     * sweeper will eventually Lock its items; that is bad, but it is strictly
     * better than duplicating them, and the player is told it happened.
     *
     * @return whether the session was successfully closed out
     */
    private boolean closeSession(List<VaultApiClient.LiveItemState> claimedStates, StringBuilder status) {
        if (sessionDetail == null || sessionDetail.id() == null) {
            return false;
        }
        try {
            screen.client().reconcile(sessionDetail.id(), claimedStates);
            return true;
        } catch (InterruptedException e) {
            // Re-assert rather than swallow, matching build() — whatever owns this
            // thread's interruption policy still needs to see it.
            Thread.currentThread().interrupt();
            status.append(" (warning: failed to close vault session — interrupted)");
            return false;
        } catch (Exception e) {
            status.append(" (warning: failed to close vault session — ").append(e.getMessage()).append(')');
            return false;
        }
    }

    /**
     * Builds the {@code give} for one session item, or returns {@code null} to skip
     * it when its native id does not resolve to an item this game actually has.
     *
     * <p>Note the command carries the raw {@code nativeItemId}, not an id derived
     * from the resolved holder: the lookup is only there to (a) reject ids this
     * game cannot possibly honour before wasting a command on them and (b) read
     * {@code getMaxDamage()} off a throwaway local stack. That reference stack is
     * never inserted, dropped, or sent anywhere — it exists purely to read a static
     * per-item-type property, so it does not reintroduce the client-only-mutation
     * bug this class's javadoc describes.
     *
     * <p>Package-private rather than {@code private}, along with the three helpers
     * below, so {@code CheckoutTabTest} in this package can assert the assembled
     * string directly. This is the one piece of logic on the mod side whose
     * correctness is entirely load-bearing and entirely unverifiable without a
     * live server, so it gets the same testability concession
     * {@link VaultScreen#addRenderableWidget} gets for framework access.
     *
     * @param enchantmentRegistry threaded in from {@link #claim} rather than read
     *                            from a static, because enchantments live in a
     *                            dynamic registry the client only learns from the
     *                            server it is connected to — see
     *                            {@link #enchantmentsOverride}
     */
    static String buildGiveCommand(
        VaultApiClient.SessionItem sessionItem,
        Registry<Enchantment> enchantmentRegistry
    ) {
        if (sessionItem == null || sessionItem.nativeItemId() == null) {
            return null;
        }
        Identifier itemId = Identifier.tryParse(sessionItem.nativeItemId());
        if (itemId == null) {
            return null;
        }
        // BuiltInRegistries.ITEM is a DefaultedRegistry, whose getValue()/getOptional()
        // both substitute air for an unknown id. get() is the one lookup it does not
        // override, so it still answers a genuine Optional.empty() and this guard
        // means "skip", not "hand the player air".
        Optional<Holder.Reference<Item>> itemHolder = BuiltInRegistries.ITEM.get(itemId);
        if (itemHolder.isEmpty()) {
            return null;
        }
        ItemStack referenceStack = new ItemStack(itemHolder.get(), 1);

        List<String> overrides = new ArrayList<>();
        String damage = damageOverride(referenceStack, sessionItem.durabilityFraction());
        if (damage != null) {
            overrides.add(damage);
        }
        String enchantments = enchantmentsOverride(sessionItem.item(), enchantmentRegistry);
        if (enchantments != null) {
            overrides.add(enchantments);
        }

        StringBuilder itemArgument = new StringBuilder(sessionItem.nativeItemId());
        if (!overrides.isEmpty()) {
            itemArgument.append('[').append(String.join(",", overrides)).append(']');
        }
        return "minecraft:give @s " + itemArgument + " " + giveCount(sessionItem.item());
    }

    /**
     * Converts the vault's {@code durabilityFraction} (1.0 = pristine) into the
     * absolute "damage taken" integer the component wants. Clamped at both ends:
     * the codec is {@code NON_NEGATIVE_INT}, so a fraction above 1.0 from a
     * misbehaving vault would otherwise produce a negative value that fails the
     * component parse and takes the whole command down with it.
     */
    static String damageOverride(ItemStack referenceStack, Double durabilityFraction) {
        if (durabilityFraction == null || !referenceStack.isDamageableItem()) {
            return null;
        }
        int maxDamage = referenceStack.getMaxDamage();
        if (maxDamage <= 0) {
            return null;
        }
        double fraction = Math.max(0.0, Math.min(1.0, durabilityFraction));
        int damage = maxDamage - (int) Math.round(fraction * maxDamage);
        return "minecraft:damage=" + Math.max(0, Math.min(maxDamage, damage));
    }

    /**
     * Renders the item's {@code enchant:<id>:<level>} tags as the component's bare
     * id-to-level map. Malformed <em>and</em> unresolvable tags are skipped
     * individually rather than aborting the item: one bad level or one enchantment
     * this game does not have would otherwise cost the player the whole stack, and
     * an item minus one enchantment beats no item at all.
     *
     * @param enchantmentRegistry the connected player's dynamic enchantment
     *                            registry, from {@code registryAccess()} — not a
     *                            {@code BuiltInRegistries} constant, because
     *                            enchantments are datapack-driven and so are only
     *                            knowable from the server the player is on
     */
    static String enchantmentsOverride(
        VaultApiClient.CanonicalItem item,
        Registry<Enchantment> enchantmentRegistry
    ) {
        if (item == null || item.tags() == null) {
            return null;
        }
        List<String> entries = new ArrayList<>();
        for (String tag : item.tags()) {
            if (tag == null || !tag.startsWith(ENCHANT_TAG_PREFIX)) {
                continue;
            }
            // Task 17 stores the bare path ("sharpness", not "minecraft:sharpness"),
            // precisely so this split lands on exactly three parts.
            String[] parts = tag.split(":");
            if (parts.length != ENCHANT_TAG_PARTS) {
                continue;
            }
            int level;
            try {
                level = Integer.parseInt(parts[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (level < MIN_ENCHANT_LEVEL || level > MAX_ENCHANT_LEVEL) {
                continue;
            }
            // Two separate gates, because parsing an id and having that id are
            // different questions and only the second one is what the codec asks.
            //
            // First, syntax: the explicit emptiness check is not redundant with
            // tryParse — Identifier.isValidPath("") is vacuously true, so tryParse
            // would happily hand back a real Identifier with an empty path for a
            // tag like "enchant::5".
            if (parts[1].isEmpty()) {
                continue;
            }
            Identifier enchantmentId = Identifier.tryParse("minecraft:" + parts[1]);
            if (enchantmentId == null) {
                continue;
            }
            // Second, existence: a well-formed id for an enchantment this game does
            // not have (a typo, or one removed in a later version than the vault's
            // row was written on) still fails Enchantment.CODEC's registry lookup,
            // and because that codec is nested inside the enchantments component's
            // map codec, that one bad key fails the entire component and with it the
            // entire give — the player gets nothing. Dropping the tag instead costs
            // one enchantment, mirroring how the nativeItemId path above skips an
            // item id this game cannot honour rather than sending it and hoping.
            //
            // Registry.get(Identifier) is the right lookup here for the same reason
            // it is on the item side: it returns a genuine Optional.empty() for an
            // absent id rather than substituting a default.
            if (enchantmentRegistry.get(enchantmentId).isEmpty()) {
                continue;
            }
            // Quoted because SNBT bare compound keys cannot contain ':'.
            entries.add('"' + enchantmentId.toString() + "\":" + level);
        }
        if (entries.isEmpty()) {
            return null;
        }
        return "minecraft:enchantments={" + String.join(",", entries) + "}";
    }

    /**
     * {@code count} is a brigadier {@code integer(1)} but the vault reports a
     * {@code long}, so the narrowing has to be clamped — an unclamped cast of a
     * huge value wraps negative and brigadier rejects the command outright.
     *
     * <p>Not clamped against {@code GiveCommand}'s own {@code maxStackSize * 100}
     * ceiling: exceeding that makes the server report {@code commands.give.failed.toomanyitems}
     * and give nothing, which is at least visible, whereas silently truncating
     * would hand the player fewer items than the vault says it spent.
     */
    static int giveCount(VaultApiClient.CanonicalItem item) {
        if (item == null) {
            return MIN_GIVE_COUNT;
        }
        long quantity = Math.min(item.quantity(), Integer.MAX_VALUE);
        return (int) Math.max(MIN_GIVE_COUNT, quantity);
    }

    /** Gson leaves an omitted array null, so neither the session nor its list is trusted. */
    private List<VaultApiClient.SessionItem> sessionItems() {
        if (sessionDetail == null || sessionDetail.items() == null) {
            return List.of();
        }
        return sessionDetail.items();
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null || statusMessage.isEmpty()) {
            return;
        }
        // Word-wrapped for LinkTab/ImportTab's reason: the failure branches put a
        // whole VaultApiException message ("vault API error 500: <body>") in here,
        // which would otherwise run off both edges.
        int wrapWidth = Math.min(
            STATUS_MAX_WIDTH,
            Math.max(STATUS_MIN_WIDTH, currentScreen.width - 2 * STATUS_SIDE_MARGIN)
        );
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
