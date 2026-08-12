package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.StringSplitter;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Starts a checkout from in-game and pulls its items back into the world.
 *
 * <h2>The tab's two modes</h2>
 *
 * <p>{@link #build} asks the vault for an active {@code minecraft} session and
 * shows one of two things depending on the answer:
 *
 * <ul>
 *   <li><b>A session exists</b> — the Claim view: a single button that gives the
 *       session's items to the player and closes the session out. Everything
 *       below this section is about that path, which is the older and by far the
 *       more dangerous of the two.</li>
 *   <li><b>No session (a 404)</b> — the selection view: one checkbox per
 *       {@code Stored} vault item, ticked by the player, and a button that calls
 *       {@code POST /api/sessions} with what they ticked. On success this hands
 *       straight over to the Claim view in place (see {@link #startCheckout}), so
 *       the whole round trip happens without leaving the tab or the game. Before
 *       issue #21 this branch was a dead end that told the player to go and use
 *       the dashboard.</li>
 * </ul>
 *
 * <p>The selection view is deliberately a port of {@code CheckoutView.tsx}
 * rather than a new design: it fetches the same two lists ({@code
 * GET /api/players/me/items} and {@code POST /api/games/minecraft/eligibility}),
 * joins them the same way, shows ineligible items greyed out with the vault's
 * own {@code reason} beside them rather than hiding them, and starts with
 * <em>nothing</em> ticked. That last one is the opposite of {@link ImportTab}'s
 * everything-ticked default, and the difference is not an oversight: an import
 * moves an item into persistent storage, where the worst case of an accidental
 * extra selection is having to check it out again, while a checkout moves it out
 * into a physical, loseable {@link ItemStack}. Only what the player explicitly
 * asked for leaves the vault.
 *
 * <p>The rows themselves are real {@link Checkbox} widgets over a shared
 * {@link ScrollWindow}, the same construction {@link ImportTab} uses, including
 * the reason the tick state lives in {@link #selectedIds} rather than on the
 * widgets: {@code Checkbox} has no setter for its own tick, and a row scrolled
 * out of view has its widget destroyed. An ineligible row still gets a checkbox,
 * built with {@code active = false} — verified against 26.2 rather than assumed:
 * {@code AbstractWidget.mouseClicked} returns false before anything else when
 * {@code !isActive()}, so the click really is blocked, and nothing more is
 * needed for that half. The visual half is not free, though, despite {@code
 * Checkbox} descending from {@code AbstractWidget.WithInactiveMessage}: {@code
 * Checkbox} overrides {@code extractContents} entirely and renders {@code
 * this.textWidget} — a {@code MultiLineTextWidget} built once, in the
 * constructor, straight from the raw {@code message} passed to {@code
 * Checkbox.builder} — instead of going through {@code AbstractButton.
 * extractDefaultLabel}, so {@code getMessage()}, the one place {@code
 * WithInactiveMessage}'s grey re-styling would apply, is never called for the
 * label. The same override also picks its sprite from {@code selected}/{@code
 * isFocused()} alone, so there is no disabled sprite either. So the label is
 * styled grey here, by hand, in {@link #rowLabelComponent}: {@code 0xA0A0A0},
 * the same colour {@code WithInactiveMessage.defaultInactiveMessage} paints a
 * genuinely-disabled vanilla widget with, read out of 26.2's decompiled source
 * rather than picked arbitrarily. That works because {@code MultiLineTextWidget}
 * honours a {@link Component}'s own style regardless of the path that got it
 * there — it just never reaches vanilla's own disabled-label path to apply one
 * automatically. {@link #setSelected} refuses ineligible ids anyway: the
 * selection, not the widget, is what {@link #startCheckout} reads, so the rule
 * is enforced where it is load-bearing rather than only where it is visible.
 *
 * <p>Left uncapped, a {@code Checkbox.builder} call sizes itself to the label's
 * full natural width — {@code Checkbox.Builder}'s own {@code maxWidth} field
 * defaults to {@code getDefaultWidth(message, font)}, read out of 26.2's
 * decompiled bytecode — which is exactly wrong once {@link ItemDisplay#name}
 * (issue #24) can hand a row a name far longer than the {@code subcategory}
 * this used to print: the row would simply grow past the edge of the screen,
 * taking the trailing {@code (T<n>) x<qty>} and eligibility reason with it.
 * {@link #buildRows} bounds both the label text and the widget itself to the
 * row's real available width — see {@link #labelMaxWidth} and the
 * {@code .maxWidth(rowWidth)} call there for why it needs both: {@code
 * Checkbox} wraps an over-width label onto a second line rather than clipping
 * or ellipsising it (its {@code textWidget} is a two-row {@code
 * MultiLineTextWidget}), so a {@code maxWidth} bound on its own would still
 * risk pushing the trailing fields onto a line the player has to notice is
 * there rather than keeping them visible on the first.
 *
 * <h2>Why the claim issues a {@code /give} command instead of building an ItemStack</h2>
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
    /** The only game in Phase 1 — see the spec's Scope, and {@code CheckoutView.tsx}'s own constant. */
    private static final String GAME_ID = "minecraft";

    private static final int BUTTON_WIDTH = 200;
    private static final int BUTTON_HEIGHT = 20;
    private static final int BUTTON_Y_OFFSET = -10;
    private static final int STATUS_Y_OFFSET = 16;
    private static final int STATUS_MAX_WIDTH = 280;
    private static final int STATUS_SIDE_MARGIN = 20;
    private static final int STATUS_MIN_WIDTH = 80;
    private static final int OPAQUE_WHITE = 0xFFFFFFFF;

    // ------------------------------------------------------------------
    // Selection-view layout. Deliberately the same numbers ImportTab uses:
    // the two tabs show the same kind of list, and a player switching between
    // them should not have the rows jump.
    // ------------------------------------------------------------------

    /** Rows start below the control line — see {@link #CONTROL_Y}. */
    private static final int ROW_START_Y = 64;
    /**
     * A checkbox is {@code Checkbox.getBoxSize(font)} = 17px tall for a
     * single-line label on the standard 9px font, so this leaves 3px between
     * rows.
     */
    private static final int ROW_HEIGHT = 20;
    private static final int ROW_X = 20;
    /**
     * Pixel gap {@code Checkbox} leaves between its box sprite and the start of
     * its label — {@code Checkbox.SPACING}, a private constant, read as {@code
     * 4} out of 26.2's decompiled bytecode ({@code getDefaultWidth} computes
     * {@code getBoxSize(font) + 4 + font.width(message)}). Needed here because
     * {@link #labelMaxWidth} has to reserve the same box-plus-gap space
     * {@code Checkbox} itself will, or a label truncated to the row's full
     * available width would still make the checkbox wider than the row.
     */
    private static final int CHECKBOX_LABEL_SPACING = 4;

    /** Sits in the gap between the tab bar (bottom edge y=40) and {@link #ROW_START_Y}. */
    private static final int CONTROL_Y = 42;
    private static final int CONTROL_HEIGHT = 16;
    /** Wide enough for the longest label this button wears ({@link #STARTED_LABEL}). */
    private static final int START_BUTTON_WIDTH = 170;
    /** Gap between the start button and {@link TierHelp}'s button beside it. */
    private static final int TIER_HELP_GAP = 8;

    /**
     * Vertical space kept clear at the bottom for {@code VaultScreen}'s "Back to
     * Game" button, whose top edge sits at {@code height - 26}. Same budget
     * {@link ImportTab}, {@link ShopTab} and {@link MyVaultTab} use, and it
     * matters here for {@code ImportTab}'s reason: these rows are clickable
     * widgets, so a row drawn past the bottom would sit on top of the close
     * button and steal its clicks.
     */
    private static final int BOTTOM_RESERVED = 34;
    /**
     * Rows held back from {@link #rowCapacity} for the status line. Two,
     * matching {@code ImportTab}: the failure branches put a whole
     * {@code VaultApiException} message ("vault API error 400: <body>") in
     * there, which wraps.
     */
    private static final int STATUS_RESERVED_ROWS = 2;
    private static final int STATUS_TOP_GAP = 4;

    /** Label the start button wears once a session has actually been created. */
    private static final String STARTED_LABEL = "Checkout started";

    /**
     * What an ineligible row says when the vault gave no reason at all, and
     * what a {@code Stored} item the eligibility response never mentioned says.
     * The second case is a real race, not a defect: the two fetches are separate
     * requests, so an item can stop being {@code Stored} between them. Either
     * way the row is offered read-only rather than dropped, so the player can
     * see the item is there and simply not takeable right now.
     */
    private static final String NO_REASON_GIVEN = "not eligible";
    private static final String NO_VERDICT = "not offered for checkout right now";

    /**
     * The grey an ineligible row's label is painted, matching the colour vanilla's
     * own {@code AbstractWidget.WithInactiveMessage.defaultInactiveMessage} paints
     * a genuinely-disabled widget with: {@code Style.EMPTY.withColor(-6250336)},
     * read out of 26.2's decompiled source, which is {@code 0xA0A0A0} in RGB (the
     * leading {@code 0xFF} above is full alpha, harmless to keep since {@code
     * Style.withColor(int)} only reads the low 24 bits). {@code Checkbox} does not
     * apply that colour on its own — see the class javadoc — so {@link
     * #rowLabelComponent} applies it directly to the label {@link Component}.
     */
    private static final int INELIGIBLE_LABEL_COLOR = 0xFFA0A0A0;

    /** {@code GiveCommand} registers {@code count} as {@code IntegerArgumentType.integer(1)}. */
    private static final int MIN_GIVE_COUNT = 1;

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

    // ------------------------------------------------------------------
    // Selection view state. All render-thread-only, for the reason
    // statusMessage above is: every fetch and send this tab makes is
    // synchronous, so there is no second thread to establish an edge with.
    // ------------------------------------------------------------------

    /**
     * Which of the two views {@link #renderExtra} is drawing. Not derivable from
     * {@link #rows} being empty: a vault with nothing checkout-able still shows
     * the selection view, and its status line belongs under the (absent) rows
     * rather than centred where the Claim button would be.
     */
    private boolean showingSelection;

    /** The joined vault items, in the vault's own order. The window and the selection index off this. */
    private List<CheckoutRow> rows = List.of();

    /**
     * Item ids the player has ticked. Never contains an ineligible id — see
     * {@link #setSelected} — and, per the class javadoc, is the source of truth
     * rather than the checkbox widgets.
     */
    private final Set<String> selectedIds = new HashSet<>();

    /** Index into {@link #rows} of the item drawn on the first row. */
    private int scrollOffset;

    /** How many rows the window is wide; {@code min(row count, row capacity)}. */
    private int visibleCount;

    /**
     * Set the moment {@code POST /api/sessions} returns successfully, cleared
     * only by a fresh {@link #layoutSelection}. Separate from the button's own
     * {@code active} flag because {@link #refreshStartButton} recomputes that
     * from the selection on every tick, and this lock has to survive the player
     * carrying on clicking afterwards — those items are checked out now, and a
     * second create against the same ids is at best a guaranteed 400.
     */
    private boolean checkoutStarted;

    /** The row checkboxes currently on screen, so a scroll can take them off it again. */
    private final List<Checkbox> rowCheckboxes = new ArrayList<>();

    /**
     * The current start button. Held rather than passed through
     * {@code Button.OnPress} because the selection can change without a press —
     * every checkbox click has to move this button's label and enabled state.
     */
    private Button startButton;

    /**
     * {@link TierHelp}'s button, held for the same reason {@link #startButton}
     * is: {@link #clearSelectionWidgets} has to take it off the screen when a
     * started checkout swaps this tab over to the claim view, which prints no
     * tier for it to explain.
     */
    private Button tierHelpButton;

    @Override
    public String label() {
        return "Checkout";
    }

    /**
     * Asks whether there is a session to claim, and shows whichever of the two
     * views the answer calls for — see the class javadoc. A 404 from the
     * active-session lookup is the ordinary "nothing checked out yet" answer
     * rather than a failure, and is what routes into {@link #buildSelection}.
     *
     * <p>The claim side takes two calls, not one, because no single vault route
     * answers both questions.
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
        // The screen cleared its widget set before calling this, so every widget
        // reference held here is already off the screen. Dropping them now means
        // buildRows' removal loop only ever has real work to do on the scroll
        // path, and that a build which bails out below cannot leave
        // refreshStartButton writing to a button nothing renders.
        rowCheckboxes.clear();
        startButton = null;
        tierHelpButton = null;
        showingSelection = false;
        sessionDetail = null;

        VaultApiClient.SessionResponse active;
        try {
            active = screen.client().getActiveSession(GAME_ID);
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 404) {
                // No session yet, which is the ordinary state — this is where the
                // player starts one, rather than being sent to the dashboard.
                buildSelection(screen);
                return;
            }
            statusMessage = "Failed to check for a session: " + e.getMessage();
            return;
        } catch (InterruptedException e) {
            // Re-assert rather than swallow, matching MyVaultTab/ShopTab —
            // whatever owns this thread's interruption policy still needs it.
            Thread.currentThread().interrupt();
            statusMessage = "Failed to check for a session (interrupted).";
            return;
        } catch (Exception e) {
            statusMessage = "Failed to check for a session: " + e.getMessage();
            return;
        }

        // A 2xx with an unusable body still has to be caught here: Gson hands back
        // null for an empty body and leaves any absent field null, so neither the
        // envelope nor its id is assumed present just because the call did not throw.
        if (active == null || active.id() == null || active.id().isEmpty()) {
            statusMessage = "Active session lookup returned no session id.";
            return;
        }

        if (loadSessionDetail(screen.client(), active.id())) {
            addClaimButton(screen);
        }
    }

    /**
     * Loads a session's items and describes what it holds in the status line.
     *
     * <p>Factored out of {@link #build} because {@link #startCheckout} needs
     * exactly the same thing: the create response carries only
     * {@code {"id", "gameId", "status"}}, the same item-less envelope the
     * active-session lookup returns, so a freshly created session has to be read
     * back through {@code GET /api/sessions/{id}} before there is anything to
     * claim. Sharing this is what makes the post-create view genuinely the same
     * view a rebuild would produce, rather than a second one that has to be kept
     * in step by hand.
     *
     * @return whether the session is claimable, i.e. whether the caller should
     *         put a Claim button on the screen
     */
    private boolean loadSessionDetail(VaultApiClient client, String sessionId) {
        try {
            sessionDetail = client.getSession(sessionId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sessionDetail = null;
            statusMessage = "Failed to load session details (interrupted).";
            return false;
        } catch (Exception e) {
            sessionDetail = null;
            statusMessage = "Failed to load session details: " + e.getMessage();
            return false;
        }

        List<VaultApiClient.SessionItem> items = sessionItems();
        if (items.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            statusMessage = "Active session, but it holds no items.";
            return false;
        }
        statusMessage = "Active session with " + items.size() + " item(s).";
        return true;
    }

    private void addClaimButton(VaultScreen screen) {
        screen.addRenderableWidget(Button.builder(Component.literal("Claim"), this::claim)
            .bounds(
                screen.width / 2 - BUTTON_WIDTH / 2,
                screen.height / 2 + BUTTON_Y_OFFSET,
                BUTTON_WIDTH,
                BUTTON_HEIGHT
            )
            .build());
    }

    // ==================================================================
    // The selection view: choosing items and creating the session.
    // ==================================================================

    /**
     * One vault item offered for checkout, together with the vault's verdict on
     * it. {@code reason} is only meaningful when {@code eligible} is false, and
     * is never null in that case — {@link #joinRows} substitutes a stand-in for
     * a verdict that carried none, since a row the player cannot tick has to say
     * why or it reads as the tab being broken.
     */
    record CheckoutRow(VaultApiClient.CanonicalItem item, boolean eligible, String reason) {}

    /**
     * Fetches both halves of the selection list and joins them.
     *
     * <p>Two calls, because no single vault route answers both questions:
     * {@code GET /api/players/me/items} knows what the player owns but nothing
     * about what this game will accept, and {@code POST
     * /api/games/{gameId}/eligibility} answers the reverse — it returns a
     * verdict per item id and no item detail at all, not even a name. The
     * dashboard's {@code CheckoutView} shows the raw item id precisely because
     * it only makes the second call; making both is what lets a Minecraft row
     * read {@code Sword (T10) x1} instead of a UUID.
     *
     * <p>Static and throwing rather than swallowing, so {@code CheckoutTabTest}
     * can drive it straight against a fake vault; {@link #buildSelection} is the
     * one production caller and is where the failure is turned into a status
     * line.
     */
    static List<CheckoutRow> fetchRows(VaultApiClient client) throws IOException, InterruptedException {
        return joinRows(client.getMyItems(), client.getEligibility(GAME_ID));
    }

    /**
     * Joins the vault's item list to its eligibility verdicts, keyed by item id.
     *
     * <p>Both directions of mismatch are ordinary rather than exceptional, so
     * neither throws. The two fetches are separate requests, so a concurrent
     * state change lands between them routinely enough to design for:
     * <ul>
     *   <li><b>An item with no verdict</b> is shown, but ineligible. It cannot
     *       be assumed takeable on no evidence, and dropping it silently would
     *       make an item the player can see on the My Vault tab vanish from this
     *       one with no explanation.</li>
     *   <li><b>A verdict with no item</b> is dropped: there is nothing to draw a
     *       row for, and the id alone is not something a player can act on.</li>
     * </ul>
     *
     * <p>Non-{@code Stored} items are filtered out entirely rather than shown as
     * ineligible. {@code GET /api/players/me/items} returns everything except
     * {@code Consumed} — {@code Locked} and {@code CheckedOut} rows included, on
     * purpose, so a stuck item stays visible somewhere — but none of them can be
     * checked out, the eligibility endpoint does not evaluate them either (it
     * queries {@code Stored} only), and this list is a "what can I take out?"
     * list rather than an inventory. {@link MyVaultTab} is where everything the
     * vault holds is shown.
     */
    static List<CheckoutRow> joinRows(
        List<VaultApiClient.CanonicalItem> items,
        List<VaultApiClient.EligibilityResult> eligibility
    ) {
        if (items == null) {
            return List.of();
        }
        Map<String, VaultApiClient.EligibilityResult> verdicts = new HashMap<>();
        if (eligibility != null) {
            for (VaultApiClient.EligibilityResult result : eligibility) {
                if (result != null && result.itemId() != null) {
                    verdicts.put(result.itemId(), result);
                }
            }
        }

        List<CheckoutRow> joined = new ArrayList<>(items.size());
        for (VaultApiClient.CanonicalItem item : items) {
            if (item == null || item.id() == null || !"Stored".equals(item.vaultState())) {
                continue;
            }
            VaultApiClient.EligibilityResult verdict = verdicts.get(item.id());
            if (verdict == null) {
                joined.add(new CheckoutRow(item, false, NO_VERDICT));
            } else if (verdict.eligible()) {
                joined.add(new CheckoutRow(item, true, null));
            } else {
                String reason = verdict.reason() == null || verdict.reason().isEmpty()
                    ? NO_REASON_GIVEN
                    : verdict.reason();
                joined.add(new CheckoutRow(item, false, reason));
            }
        }
        return List.copyOf(joined);
    }

    /**
     * The no-active-session branch of {@link #build}: fetch, join, lay out and
     * add the widgets.
     */
    private void buildSelection(VaultScreen screen) {
        List<CheckoutRow> fetched;
        try {
            fetched = fetchRows(screen.client());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            layoutSelection(List.of(), 0);
            statusMessage = "No active checkout. Failed to load your vault items (interrupted).";
            return;
        } catch (Exception e) {
            layoutSelection(List.of(), 0);
            statusMessage = "No active checkout. Failed to load your vault items: " + e.getMessage();
            return;
        }

        layoutSelection(fetched, rowCapacity(screen.height));
        statusMessage = fetched.isEmpty()
            ? "No active checkout, and your vault holds nothing that can be checked out."
            : "No active checkout — tick the items you want and start one.";
        buildControls(screen);
        buildRows(screen);
    }

    /**
     * Puts a joined item list on the tab: nothing ticked, window back at the
     * top, no lock. The half of {@link #buildSelection} that needs no screen,
     * which is what lets {@code CheckoutTabTest} drive the real code path —
     * same seam {@link ImportTab#layout} provides, and like it, on the
     * production path too.
     */
    void layoutSelection(List<CheckoutRow> rows, int rowCapacity) {
        this.rows = List.copyOf(rows);
        this.selectedIds.clear();
        this.visibleCount = Math.min(this.rows.size(), Math.max(0, rowCapacity));
        this.scrollOffset = 0;
        this.checkoutStarted = false;
        this.showingSelection = true;
        this.sessionDetail = null;
    }

    /**
     * The control line: the start button, and {@link TierHelp}'s explanation
     * beside it.
     *
     * <p>No Select All/None to go with them, unlike {@link ImportTab}. Those two
     * exist there to make the everything-ticked default undoable in one click;
     * here the default is nothing ticked, so the only thing a Select All would
     * add is a single click that empties the vault into the world — the exact
     * direction this tab should make deliberate rather than easy. It would also
     * have to quietly skip every ineligible row, which is not what "all" reads
     * as.
     *
     * <p>Only the selection view gets the tier explanation, because only the
     * selection view prints a tier: the claim view is one button and a status
     * line.
     */
    private void buildControls(VaultScreen screen) {
        startButton = Button.builder(Component.literal(""), this::onStartPressed)
            .bounds(ROW_X, CONTROL_Y, START_BUTTON_WIDTH, CONTROL_HEIGHT)
            .build();
        screen.addRenderableWidget(startButton);
        tierHelpButton = TierHelp.button(tierHelpLeft(), CONTROL_Y);
        screen.addRenderableWidget(tierHelpButton);
        refreshStartButton();
    }

    /**
     * Replaces the row checkboxes with the ones the current {@link #scrollOffset}
     * calls for. Called from {@link #buildSelection} — where the removals are
     * no-ops, since the screen cleared its widget set before calling it — and
     * from every scroll, where they are not.
     *
     * <p>Rebuilt rather than relabelled or re-ticked for {@link ImportTab}'s two
     * reasons: a checkbox <em>is</em> its item, since the item id is baked into
     * its {@code onValueChange} handler, and {@code Checkbox} has no setter for
     * its own tick anyway.
     */
    private void buildRows(VaultScreen screen) {
        for (Checkbox stale : rowCheckboxes) {
            screen.removeWidget(stale);
        }
        rowCheckboxes.clear();

        // Bounds both the label text (truncated with an ellipsis, so the
        // trailing tier/quantity/reason survive) and the checkbox widget itself
        // (.maxWidth below) to the row's actual available width — see the
        // class javadoc's note on why a bare Checkbox.builder call with no
        // width bound is exactly the bug this fixes. Computed once per build
        // rather than per row: neither the font nor the screen width changes
        // between rows.
        Font font = screen.font();
        StringSplitter splitter = font.getSplitter();
        int rowWidth = rowMaxWidth(screen.width);
        int labelWidth = labelMaxWidth(screen.width, font);

        int y = ROW_START_Y;
        for (CheckoutRow row : visibleRows()) {
            String itemId = row.item().id();
            Checkbox box = Checkbox.builder(rowLabelComponent(row, splitter, labelWidth), font)
                .pos(ROW_X, y)
                // A pre-truncated label already fits within labelWidth, so this
                // is a backstop against Checkbox's own default sizing (which,
                // uncapped, grows to the label's full natural width — see the
                // class javadoc) rather than the thing doing the truncating:
                // Checkbox wraps an over-width label across up to two lines
                // instead of clipping or ellipsising it, which would push the
                // trailing fields onto a second line the player may never
                // scroll to, not keep them visible the way an ellipsis does.
                .maxWidth(rowWidth)
                .selected(selectedIds.contains(itemId))
                // Checkbox.onPress flips its own state first and hands the new
                // value here, so this only has to record it.
                .onValueChange((checkbox, selected) -> setSelected(itemId, selected))
                .build();
            // Blocks the click. Does NOT grey the label — that's rowLabelComponent's
            // job, above — see the class javadoc for why active alone can't do it.
            box.active = row.eligible();
            rowCheckboxes.add(box);
            screen.addRenderableWidget(box);
            y += ROW_HEIGHT;
        }
    }

    /**
     * What a row says: {@link MyVaultTab}'s existing wording, minus the
     * {@code [state]} suffix — every row here is {@code Stored} by construction,
     * so printing it would be noise — plus the vault's rejection reason when
     * there is one, mirroring {@code CheckoutView.tsx}'s
     * {@code {!r.eligible && <span> ({r.reason})</span>}}.
     *
     * <p>The name is {@link ItemDisplay}'s (issue #24), not the bare
     * {@code subcategory} this used to print. It matters more here than on any
     * other tab: this is the list a player ticks items out of, and three
     * identical {@code Sword (T10) x1} rows are not something anyone can choose
     * between — which is exactly the complaint issue #24 opened with. The tier
     * stays out of the name and keeps its own {@code (T<n>)}; {@link TierHelp}'s
     * button on the control line is where what it means lives.
     */
    static String rowLabel(CheckoutRow row) {
        VaultApiClient.CanonicalItem item = row.item();
        String base = String.format("%s (T%d) x%d", ItemDisplay.name(item), item.tier(), item.quantity());
        return row.eligible() ? base : base + " — " + row.reason();
    }

    /**
     * {@link #rowLabel(CheckoutRow)}, with the name truncated (ellipsised, via
     * {@link RowText#truncate}) when the full row would not fit in {@code
     * maxWidth} pixels — so {@code (T<n>) x<qty>} and, on an ineligible row,
     * the trailing {@code — <reason>}, never get pushed off screen by a long
     * {@link ItemDisplay#name} (issue #24 made those far longer than the bare
     * {@code subcategory} this used to print). Matters more here than on
     * {@link MyVaultTab}: the trailing text is a checkbox {@link Component}
     * label, not hand-drawn text with nothing else claiming the row, and
     * {@code Checkbox} wraps rather than clips an over-length label (see
     * {@link #buildRows}) — a label this method leaves too wide can push the
     * suffix onto a second, invisible line instead of merely running off the
     * right edge.
     *
     * <p>The suffix is built and measured first and never itself truncated,
     * the same split {@link MyVaultTab#rowLabel(
     * dev.nategriff.mmocpg.VaultApiClient.CanonicalItem, StringSplitter, int)}
     * makes: it is short, fixed-shape, and the one part of the row that must
     * survive; what is left over after it is the name's budget.
     *
     * <p>Package-private so {@code CheckoutTabTest} can assert truncation
     * against a hand-built {@link StringSplitter} without a live game.
     */
    static String rowLabel(CheckoutRow row, StringSplitter splitter, int maxWidth) {
        VaultApiClient.CanonicalItem item = row.item();
        String suffix = String.format(" (T%d) x%d", item.tier(), item.quantity())
            + (row.eligible() ? "" : " — " + row.reason());
        int nameBudget = maxWidth - (int) Math.ceil(splitter.stringWidth(suffix));
        return RowText.truncate(splitter, ItemDisplay.name(item), nameBudget) + suffix;
    }

    /**
     * The {@link Component} a row's checkbox is actually built with: {@link
     * #rowLabel}, painted {@link #INELIGIBLE_LABEL_COLOR} when the row is
     * ineligible. Split out from {@link #rowLabel} — which stays a plain
     * {@link String} for {@code CheckoutTabTest}'s existing assertions — because
     * {@code Checkbox} will not grey the label on its own; see the class javadoc
     * for why that assumption doesn't hold in 26.2 and this method is what
     * actually produces the disabled look.
     */
    static Component rowLabelComponent(CheckoutRow row) {
        return row.eligible()
            ? Component.literal(rowLabel(row))
            : Component.literal(rowLabel(row)).withColor(INELIGIBLE_LABEL_COLOR);
    }

    /** {@link #rowLabelComponent(CheckoutRow)}, built from the width-bounded {@link #rowLabel(CheckoutRow, StringSplitter, int)}. */
    static Component rowLabelComponent(CheckoutRow row, StringSplitter splitter, int maxWidth) {
        String label = rowLabel(row, splitter, maxWidth);
        return row.eligible() ? Component.literal(label) : Component.literal(label).withColor(INELIGIBLE_LABEL_COLOR);
    }

    /**
     * Pixel budget available for a whole row — checkbox box, gap and label —
     * before it reaches whatever sits at the right edge of the screen. Bounded
     * by {@link ScrollWindow#left}, the same scrollbar-gutter reference point
     * {@link #startButtonRight()} and {@link #tierHelpRight()} below are
     * already measured against, and the one {@code CheckoutTabTest} polices
     * for those widgets at the narrowest GUI-scaled width.
     */
    static int rowMaxWidth(int screenWidth) {
        return ScrollWindow.left(screenWidth) - ROW_X;
    }

    /**
     * Pixel budget left for the label {@link Component} itself once {@link
     * #rowMaxWidth}'s row budget has paid for the checkbox's own box sprite
     * and the gap {@link #CHECKBOX_LABEL_SPACING} leaves before the label
     * starts — see {@link Checkbox#getBoxSize} and this class's own
     * {@link #CHECKBOX_LABEL_SPACING}, both read out of 26.2's decompiled
     * {@code Checkbox.getDefaultWidth}, which computes a checkbox's natural
     * width as exactly {@code getBoxSize(font) + 4 + font.width(message)}.
     */
    static int labelMaxWidth(int screenWidth, Font font) {
        return rowMaxWidth(screenWidth) - Checkbox.getBoxSize(font) - CHECKBOX_LABEL_SPACING;
    }

    /**
     * Records a checkbox's new state. The only path from a widget back into
     * {@link #selectedIds}, and the place the eligibility rule is actually
     * enforced: the row's checkbox is built inactive so this is not reachable by
     * clicking, but {@link #startCheckout} reads the set rather than the
     * widgets, so the set is where the guarantee has to live.
     */
    void setSelected(String itemId, boolean selected) {
        if (selected) {
            if (!isEligible(itemId)) {
                return;
            }
            selectedIds.add(itemId);
        } else {
            selectedIds.remove(itemId);
        }
        refreshStartButton();
    }

    private boolean isEligible(String itemId) {
        for (CheckoutRow row : rows) {
            if (itemId != null && itemId.equals(row.item().id())) {
                return row.eligible();
            }
        }
        return false;
    }

    /**
     * Keeps the start button honest about what a press would do right now. The
     * lock wins over the count: once a session exists those items are checked
     * out, and ticking more rows afterwards must not quietly re-arm a second
     * create.
     */
    private void refreshStartButton() {
        Button button = this.startButton;
        if (button == null) {
            return;
        }
        button.setMessage(Component.literal(
            checkoutStarted ? STARTED_LABEL : "Start Checkout (" + selectedIds.size() + ")"));
        button.active = !checkoutStarted && !selectedIds.isEmpty();
    }

    /** The rows the window currently puts on screen. */
    List<CheckoutRow> visibleRows() {
        return rows.subList(scrollOffset, scrollOffset + visibleCount);
    }

    /**
     * The ticked item ids, in the vault's order — on screen or not. Scrolling is
     * a view, not a filter: a row the player ticked and then scrolled past still
     * goes.
     */
    private List<String> selectedItemIds() {
        List<String> selected = new ArrayList<>(selectedIds.size());
        for (CheckoutRow row : rows) {
            if (selectedIds.contains(row.item().id())) {
                selected.add(row.item().id());
            }
        }
        return selected;
    }

    /**
     * Rows that fit between the first row and the strip reserved for "Back to
     * Game", less the ones held back for the status line.
     *
     * <p>Takes the height rather than the screen so {@code CheckoutTabTest} can
     * check the budget without a live game.
     */
    static int rowCapacity(int screenHeight) {
        int fits = (screenHeight - ROW_START_Y - BOTTOM_RESERVED) / ROW_HEIGHT;
        return Math.max(0, fits - STATUS_RESERVED_ROWS);
    }

    /**
     * Moves the window by whole rows on a wheel turn. Returns whether the event
     * was consumed, so a vault that fits on screen — and the Claim view, which
     * has no rows at all — leaves the wheel to whatever else might want it.
     *
     * <p>Only the sign of {@code scrollY} is used: a mouse reports ±1 per notch
     * but a trackpad reports arbitrary fractions, and a fractional row has no
     * meaning when a row is a checkbox.
     */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY == 0) {
            return false;
        }
        int delta = scrollY > 0 ? -ScrollWindow.ROWS_PER_NOTCH : ScrollWindow.ROWS_PER_NOTCH;
        int target = ScrollWindow.clamp(scrollOffset + delta, rows.size(), visibleCount);
        if (target == scrollOffset) {
            return false;
        }
        scrollOffset = target;
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            buildRows(currentScreen);
        }
        return true;
    }

    /**
     * Resolves the screen and, when a checkout actually started, swaps the
     * selection UI for the Claim button in place.
     *
     * <p>Doing the swap here rather than telling the player to switch tabs and
     * back is the point of issue #21: the round trip is supposed to be
     * completable from one screen. Because {@link #startCheckout} goes through
     * the same {@link #loadSessionDetail} {@link #build} does, what the player
     * lands on is the same view a rebuild would have produced anyway — the
     * transition is a shortcut past a tab switch, not a second implementation of
     * the claim view.
     */
    private void onStartPressed(Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        if (!startCheckout(currentScreen.client())) {
            return;
        }
        clearSelectionWidgets(currentScreen);
        addClaimButton(currentScreen);
    }

    /**
     * Creates the session from the current selection and reads it back so the
     * claim view can take over.
     *
     * <p>Package-private, taking the client rather than reading it off the
     * screen, so {@code CheckoutTabTest} can drive it against a fake vault —
     * same seam {@link ImportTab#importSelected} takes.
     *
     * <p>Three outcomes, and they need different handling:
     * <ul>
     *   <li><b>The create failed.</b> Nothing left the vault, so the selection
     *       stays exactly as it was and the button stays live: this is the
     *       expected outcome when the eligibility snapshot went stale between the
     *       fetch and the click (the vault re-validates every id inside its own
     *       transaction and 400s the lot), and re-pressing is a perfectly good
     *       response. Discarding the ticks and re-fetching would make the player
     *       redo the selection to find out whether anything changed.</li>
     *   <li><b>The create succeeded and the detail read back.</b> Hand over to
     *       the claim view.</li>
     *   <li><b>The create succeeded but the detail did not.</b> The items are
     *       checked out regardless — the create is committed server-side — so the
     *       button locks even though there is nothing to claim yet. Pressing it
     *       again could only attempt a second checkout of ids that are no longer
     *       {@code Stored}. Reopening the tab re-runs {@link #build}, which finds
     *       the session through the ordinary active-session lookup, so the
     *       recovery path is one the player already knows.</li>
     * </ul>
     *
     * @return whether the caller should now show the Claim button
     */
    boolean startCheckout(VaultApiClient client) {
        List<String> itemIds = selectedItemIds();
        if (itemIds.isEmpty()) {
            // Not reachable by pressing — the button is disabled at zero — but
            // the call must still be inert rather than falling back to
            // checking out the whole list.
            statusMessage = "Nothing ticked — choose the items you want to check out.";
            return false;
        }

        VaultApiClient.SessionResponse created;
        try {
            created = client.createSession(GAME_ID, itemIds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            statusMessage = "Failed to start checkout (interrupted).";
            return false;
        } catch (Exception e) {
            statusMessage = "Failed to start checkout: " + e.getMessage();
            return false;
        }

        // Past this point the vault has committed the checkout, so no failure
        // below may leave the button armed for a second attempt.
        checkoutStarted = true;
        refreshStartButton();

        // Gson hands back null for an empty body and leaves any absent field
        // null, so the id is not assumed present just because the call returned.
        if (created == null || created.id() == null || created.id().isEmpty()) {
            statusMessage = "Checkout started, but the vault returned no session id — reopen this tab to claim it.";
            return false;
        }
        if (!loadSessionDetail(client, created.id())) {
            statusMessage = statusMessage + " Checkout started — reopen this tab to claim it.";
            return false;
        }
        showingSelection = false;
        return true;
    }

    /**
     * Takes the selection UI off the screen and forgets it, leaving the tab in
     * the same shape a {@link #build} that found an active session would have
     * left it. Only called after a create the vault accepted, so there is no
     * selection left worth preserving.
     */
    private void clearSelectionWidgets(VaultScreen screen) {
        for (Checkbox stale : rowCheckboxes) {
            screen.removeWidget(stale);
        }
        rowCheckboxes.clear();
        if (startButton != null) {
            screen.removeWidget(startButton);
            startButton = null;
        }
        if (tierHelpButton != null) {
            screen.removeWidget(tierHelpButton);
            tierHelpButton = null;
        }
        rows = List.of();
        selectedIds.clear();
        visibleCount = 0;
        scrollOffset = 0;
    }

    // ------------------------------------------------------------------
    // Layout arithmetic, split out so CheckoutTabTest can check the placement
    // without a live screen — the collisions that matter here (the tab bar
    // above, the first row below, the scrollbar gutter to the right on the
    // narrowest window) are only visible while playing.
    // ------------------------------------------------------------------

    static int controlLineTop() {
        return CONTROL_Y;
    }

    static int controlLineBottom() {
        return CONTROL_Y + CONTROL_HEIGHT;
    }

    static int rowStartY() {
        return ROW_START_Y;
    }

    static int startButtonRight() {
        return ROW_X + START_BUTTON_WIDTH;
    }

    static int tierHelpLeft() {
        return startButtonRight() + TIER_HELP_GAP;
    }

    static int tierHelpRight() {
        return tierHelpLeft() + TierHelp.WIDTH;
    }

    // ------------------------------------------------------------------
    // Package-private accessors for CheckoutTabTest. renderExtra and the
    // button handlers are the only production readers.
    // ------------------------------------------------------------------

    String statusMessage() {
        return statusMessage;
    }

    int scrollOffset() {
        return scrollOffset;
    }

    int selectedCount() {
        return selectedIds.size();
    }

    boolean isSelected(String itemId) {
        return selectedIds.contains(itemId);
    }

    boolean showingSelection() {
        return showingSelection;
    }

    /** Whether {@link #build} or {@link #startCheckout} would have put a Claim button up. */
    boolean claimAvailable() {
        return sessionDetail != null && !sessionItems().isEmpty();
    }

    /**
     * Test-only stand-in for the button {@link #buildControls} creates, which a
     * test cannot get at because it cannot construct a {@link VaultScreen}. A
     * {@link Button} on its own needs nothing but the game registries, so the
     * test builds a real one and this hands it to the same
     * {@link #refreshStartButton} the production button goes through. Same seam
     * {@link ImportTab#useSendButtonForTests} provides.
     */
    void useStartButtonForTests(Button button) {
        this.startButton = button;
        refreshStartButton();
    }

    /**
     * Sends one {@code give} per session item, then closes the vault session out
     * with a reconcile — see this class's javadoc for why the reconcile is
     * load-bearing rather than tidy-up.
     *
     * <p>The reconcile is also what makes re-claiming structurally impossible
     * rather than merely discouraged: once the session is {@code Reconciled}, the
     * vault's {@code Active} lookup 404s, so switching tabs away and back re-runs
     * {@link #build} and lands on the selection view — a fresh checkout the
     * player has to choose items for — instead of a fresh Claim button.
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
            String command = buildGiveCommand(sessionItem, enchantmentRegistry, screen.linkManager().useNamespacedCommands());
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
            requestWorldSave();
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
     * Forces an immediate, flushed world save by calling straight into the
     * integrated server's own {@code saveEverything}, sent before {@link
     * #closeSession} rather than after.
     *
     * <p>This exists for a specific, reported failure: {@code give}'s effect on
     * the world only survives a crash if it has already been written to disk.
     * Minecraft otherwise autosaves on its own schedule (minutes apart by
     * default), and {@link #closeSession} marks the claimed items {@code
     * Consumed} — permanently gone from the vault — as soon as the reconcile
     * call returns. A crash landing between an unset claim and the next
     * autosave used to mean the item was gone from the world save (never
     * persisted) <em>and</em> already {@code Consumed} server-side: a genuine
     * double loss, not just a duplication risk. Doing this first, before the
     * vault is told anything is Consumed, means that if a crash does land in
     * that window, the world has already been asked to save the given items
     * before the vault gives up its copy.
     *
     * <p>This is a mitigation, not a guarantee, and is deliberately scoped as
     * one — see GitHub issue #20 for the fuller design discussion this was
     * intentionally kept out of. Full transactional safety between the vault
     * and the world save (two-phase-commit semantics) is out of scope for a
     * Phase 1 stability pass. What this narrows the risk window down to is
     * "however long a flushed save takes to complete for one small
     * singleplayer world" — typically well under a second — instead of "up to
     * a full autosave interval," which is the concrete improvement this issue
     * asked for.
     *
     * <p><b>Why this doesn't go through the {@code /save-all flush} command
     * anymore (see GitHub issue #43):</b> that was this method's original
     * mechanism, and it can <em>never</em> work on an integrated server —
     * confirmed via the real decompiled {@code Commands.java} constructor.
     * {@code SaveAllCommand.register} (along with {@code save-off}/{@code
     * save-on}/{@code stop}/{@code whitelist}/{@code ban}/{@code op}/{@code
     * deop}/{@code transfer}/{@code perf}) is only invoked when {@code
     * CommandSelection.includeDedicated} is true, and {@code MinecraftServer}
     * always builds its dispatcher with {@code CommandSelection.INTEGRATED}
     * whenever {@code isDedicatedServer()} is false — which {@link
     * IntegratedServer#isDedicatedServer()} hardcodes to {@code false}
     * unconditionally, LAN-published or not. So {@code save-all} is never
     * registered in singleplayer's or LAN-hosted-singleplayer's Brigadier
     * command tree at all, regardless of permission level or "Allow Cheats"
     * state; sending it always produced "Unknown command" — exactly what was
     * reported. This is not a race, a permission gap, or a one-off testing
     * artifact: it is 100% reproducible, by vanilla design, in every
     * singleplayer world there is. (It does work on a real dedicated server,
     * which is why earlier live testing on a hosted/dedicated server saw it
     * succeed — dedicated servers build with {@code
     * CommandSelection.DEDICATED}, which does include it.)
     *
     * <p>The fix calls {@code MinecraftServer.saveEverything} directly on the
     * {@link IntegratedServer} instance living in this same JVM — the exact
     * method {@code SaveAllCommand} itself calls server-side, just invoked
     * straight as a Java call instead of round-tripping through a command
     * dispatcher that was never going to contain this node. Bypassing the
     * dispatcher also means the old level-4-permission gate ({@code
     * Commands.LEVEL_OWNERS}, confirmed via decompiled {@code
     * SaveAllCommand.java}) no longer applies — this call needs no permission
     * check at all, which is arguably more correct: a crash-safety mitigation
     * for item loss should not have depended on the player having cheats
     * enabled in the first place. This specifically still covers what it
     * needs to because {@code /give} writes to the player's own data file
     * ({@code playerdata/<uuid>.dat}), and {@code saveEverything} saves player
     * data before it saves chunks — confirmed via decompiled source.
     *
     * <p>Calling {@code MinecraftServer.executeBlocking} also closes a gap
     * the old fire-and-forget {@code sendCommand} approach could not: it
     * genuinely blocks the calling (client) thread until the server thread
     * finishes running the save, via a plain {@code
     * CompletableFuture.join()} (confirmed via decompiled {@code
     * BlockableEventLoop.executeBlocking} — safe to call from a thread other
     * than the server's own; the two loops are distinct threads in the same
     * process, and this is the same mechanism vanilla's own {@code
     * IntegratedServer.halt} uses to reach into the server from the client
     * thread). That means, unlike before, {@link #closeSession} now runs only
     * after the save has actually completed — real confirmation, not an
     * assumption. The tradeoff is that this method now blocks the GUI/render
     * thread for however long the flushed save takes (still well under a
     * second for one small world) rather than only stalling the server's own
     * thread — a brief visible hitch right after Claim is expected and is
     * this fix working, not a regression (no repeat of issue #27, since this
     * is a bounded, one-shot block tied to a user-initiated action, not an
     * unbounded synchronous network call on every frame).
     *
     * <p>Only fires in singleplayer ({@code Minecraft.isLocalServer()} —
     * confirmed via decompiled source to track exactly "connected to our own
     * integrated server," flipping true when it starts and false on
     * disconnect from any world), because the reasoning above is entirely
     * about the <em>client</em> crashing and taking an unsaved integrated
     * server down with it. On a real dedicated/hosted server the client
     * disconnecting has no effect on the server's own independent save
     * schedule, so there is nothing this call protects against there — and
     * live multiplayer testing confirmed the old command-based version cost
     * something real instead: a visible lag spike, plus a startling (if
     * harmless) visual glitch where claimed items briefly render as both
     * in-inventory and dropped on the ground until the save finishes. See
     * GitHub issue #35.
     */
    private static void requestWorldSave() {
        Minecraft minecraft = Minecraft.getInstance();
        if (!minecraft.isLocalServer()) {
            return;
        }
        saveIntegratedServer(minecraft.getSingleplayerServer());
    }

    /**
     * Split out from {@link #requestWorldSave} purely so the null-server guard
     * is testable without a running game client. {@code Minecraft.getInstance()}
     * is a real singleton that is {@code null} outside a booted client, so
     * nothing upstream of this call (including the {@code isLocalServer()}
     * check) can run in this module's headless test suite — this is the one
     * piece of the mechanism that can, and it is the cheap-insurance branch
     * described in {@link #requestWorldSave}'s javadoc: {@code
     * getSingleplayerServer()} is {@code @Nullable} even when {@code
     * isLocalServer()} is true, and this must not throw if that ever happens.
     */
    static void saveIntegratedServer(IntegratedServer server) {
        if (server == null) {
            return;
        }
        server.executeBlocking(() -> server.saveEverything(true, true, true));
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
     * @param useNamespacedCommands see {@link dev.nategriff.mmocpg.VaultConfig#load}
     *                              — {@code false} on vanilla, {@code true} only
     *                              for a Bukkit-family server with a plugin
     *                              shadowing {@code /give}
     */
    static String buildGiveCommand(
        VaultApiClient.SessionItem sessionItem,
        Registry<Enchantment> enchantmentRegistry,
        boolean useNamespacedCommands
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
        String giveCommandName = useNamespacedCommands ? "minecraft:give" : "give";
        return giveCommandName + " @s " + itemArgument + " " + giveCount(sessionItem.item());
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
     * <p>The tag format and the codec's level range are {@link ItemDisplay}'s
     * constants rather than private copies: it parses the same
     * {@code enchant:<id>:<level>} tags to build a name, and two independently
     * maintained definitions of what a tag looks like are two chances to fix a
     * parsing bug in only one of them. The one rule that genuinely differs
     * between the two — what happens to an out-of-range level — is documented
     * there, on the method that makes the other choice.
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
            if (tag == null || !tag.startsWith(ItemDisplay.ENCHANT_TAG_PREFIX)) {
                continue;
            }
            // Task 17 stores the bare path ("sharpness", not "minecraft:sharpness"),
            // precisely so this split lands on exactly three parts.
            String[] parts = tag.split(":");
            if (parts.length != ItemDisplay.ENCHANT_TAG_PARTS) {
                continue;
            }
            int level;
            try {
                level = Integer.parseInt(parts[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (level < ItemDisplay.MIN_ENCHANT_LEVEL || level > ItemDisplay.MAX_ENCHANT_LEVEL) {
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
        if (currentScreen == null) {
            return;
        }
        if (showingSelection) {
            renderSelection(graphics, currentScreen);
            return;
        }
        if (statusMessage.isEmpty()) {
            return;
        }
        // Centred under where the Claim button sits. Word-wrapped for
        // LinkTab/ImportTab's reason: the failure branches put a whole
        // VaultApiException message ("vault API error 500: <body>") in here,
        // which would otherwise run off both edges.
        int wrapWidth = statusWrapWidth(currentScreen.width);
        graphics.textWithWordWrap(
            currentScreen.font(),
            Component.literal(statusMessage),
            currentScreen.width / 2 - wrapWidth / 2,
            currentScreen.height / 2 + STATUS_Y_OFFSET,
            wrapWidth,
            OPAQUE_WHITE
        );
    }

    /**
     * The selection view's own chrome: the scroll indicator and a status line
     * under the last row. Left-aligned with the rows rather than centred like the
     * claim view's, since it annotates a list that starts at {@link #ROW_X}
     * — the same placement {@link ImportTab} uses for the same reason.
     *
     * <p>The rows themselves are {@link Checkbox} widgets and draw themselves.
     */
    private void renderSelection(GuiGraphicsExtractor graphics, VaultScreen screen) {
        ScrollWindow.draw(graphics, screen.width, ROW_START_Y,
            visibleCount * ROW_HEIGHT, scrollOffset, visibleCount, rows.size());

        if (statusMessage.isEmpty()) {
            return;
        }
        graphics.textWithWordWrap(
            screen.font(),
            Component.literal(statusMessage),
            ROW_X,
            ROW_START_Y + visibleCount * ROW_HEIGHT + STATUS_TOP_GAP,
            statusWrapWidth(screen.width),
            OPAQUE_WHITE
        );
    }

    private static int statusWrapWidth(int screenWidth) {
        return Math.min(STATUS_MAX_WIDTH, Math.max(STATUS_MIN_WIDTH, screenWidth - 2 * STATUS_SIDE_MARGIN));
    }
}
