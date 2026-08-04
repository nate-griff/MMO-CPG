package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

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

    private VaultApiClient.SessionResponse activeSession;

    /** Stashed in {@link #build} because {@link #renderExtra} needs the font and dimensions. */
    private VaultScreen screen;

    @Override
    public String label() {
        return "Checkout";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        try {
            activeSession = screen.client().getActiveSession("minecraft");
        } catch (VaultApiClient.VaultApiException e) {
            activeSession = null;
            statusMessage = e.statusCode == 404
                ? "No active checkout — start one on the dashboard."
                : "Failed to check for a session: " + e.getMessage();
            return;
        } catch (InterruptedException e) {
            // Re-assert rather than swallow, matching WalletTab/MyVaultTab —
            // whatever owns this thread's interruption policy still needs it.
            Thread.currentThread().interrupt();
            activeSession = null;
            statusMessage = "Failed to check for a session (interrupted).";
            return;
        } catch (Exception e) {
            activeSession = null;
            statusMessage = "Failed to check for a session: " + e.getMessage();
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
     * Sends one {@code give} per session item.
     *
     * <p>The button is disabled afterwards for the same reason {@link ImportTab}
     * disables its own: nothing here consumes the session. Phase 1 has no
     * reconcile-on-claim step, so the session stays open server-side and a second
     * click would hand the player a second copy of everything — a straight
     * duplication. Disabling is also the only honest option because the sends are
     * fire-and-forget: {@code sendCommand} enqueues a packet and returns without
     * waiting for the server to execute it, so there is nothing to re-check
     * against. Switching tabs away and back re-runs {@link #build} and hands back
     * a fresh, enabled button.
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

        int sent = 0;
        for (VaultApiClient.SessionItem sessionItem : items) {
            String command = buildGiveCommand(sessionItem);
            if (command != null) {
                player.connection.sendCommand(command);
                sent++;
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
        statusMessage = status.toString();

        if (sent > 0) {
            button.active = false;
            button.setMessage(Component.literal("Claim sent — reopen this tab to claim again"));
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
     */
    private static String buildGiveCommand(VaultApiClient.SessionItem sessionItem) {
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
        String enchantments = enchantmentsOverride(sessionItem.item());
        if (enchantments != null) {
            overrides.add(enchantments);
        }

        StringBuilder itemArgument = new StringBuilder(sessionItem.nativeItemId());
        if (!overrides.isEmpty()) {
            itemArgument.append('[').append(String.join(",", overrides)).append(']');
        }
        return "give @s " + itemArgument + " " + giveCount(sessionItem.item());
    }

    /**
     * Converts the vault's {@code durabilityFraction} (1.0 = pristine) into the
     * absolute "damage taken" integer the component wants. Clamped at both ends:
     * the codec is {@code NON_NEGATIVE_INT}, so a fraction above 1.0 from a
     * misbehaving vault would otherwise produce a negative value that fails the
     * component parse and takes the whole command down with it.
     */
    private static String damageOverride(ItemStack referenceStack, Double durabilityFraction) {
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
     * id-to-level map. Malformed tags are skipped individually rather than aborting
     * the item: one unparseable level would otherwise cost the player the whole
     * stack, and an item minus one enchantment beats no item at all.
     */
    private static String enchantmentsOverride(VaultApiClient.CanonicalItem item) {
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
            // Validate the id here rather than letting the server reject it: an
            // unresolvable id fails the component codec, which fails the whole
            // command. The explicit emptiness check is not redundant —
            // Identifier.isValidPath("") is vacuously true, so tryParse would
            // happily hand back a real Identifier with an empty path for a tag
            // like "enchant::5", and only the server would notice.
            if (parts[1].isEmpty()) {
                continue;
            }
            Identifier enchantmentId = Identifier.tryParse("minecraft:" + parts[1]);
            if (enchantmentId == null) {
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
    private static int giveCount(VaultApiClient.CanonicalItem item) {
        if (item == null) {
            return MIN_GIVE_COUNT;
        }
        long quantity = Math.min(item.quantity(), Integer.MAX_VALUE);
        return (int) Math.max(MIN_GIVE_COUNT, quantity);
    }

    /** Gson leaves an omitted array null, so neither the session nor its list is trusted. */
    private List<VaultApiClient.SessionItem> sessionItems() {
        if (activeSession == null || activeSession.items() == null) {
            return List.of();
        }
        return activeSession.items();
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
