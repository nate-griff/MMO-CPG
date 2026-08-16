package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.PendingReconcileTracker;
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
import java.util.concurrent.Executor;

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
 *
 * <h2>The permission gate {@link #claim} checks before sending anything (issue #59)</h2>
 *
 * <p>{@code sendCommand} above is fire-and-forget — the client has no reliable
 * way to learn whether the server actually ran a {@code /give} it sent. Before
 * this issue, nothing checked whether it would even be allowed to: on a fresh
 * survival world (cheats off, no server op), every {@code give} in the loop
 * above would be silently rejected server-side while the loop still reported
 * each item to the vault as claimed — permanent, silent item loss, since the
 * vault's {@code Reconcile} maps a reported quantity to {@code Consumed}
 * regardless of whether the give actually landed. {@link #claim} now checks
 * {@link PermissionGate#hasGamemasterPermission} once, at the top of the
 * method and fresh on every call (a player's level can change mid-session),
 * before the loop above ever runs. See {@link PermissionGate}'s own class
 * javadoc for the javap corroboration behind the exact check: both {@code
 * /give} and {@code /item replace} (the import side's equivalent, gated in
 * {@link ImportTab#runImport}) are registered server-side with the identical
 * {@code Commands.LEVEL_GAMEMASTERS} requirement in 26.2's real command tree.
 *
 * <h2>Why a rebuild after a failed reconcile cannot re-arm the Claim button (issue #60)</h2>
 *
 * <p>{@code button.active = false} at the end of {@link #claim} stops the
 * <em>live widget instance</em> from being pressed twice, but says nothing
 * about a rebuild: {@link #addClaimButton} constructs a brand-new, enabled
 * button every time it runs, whether that is the same {@code CheckoutTab}
 * instance being rebuilt on a tab switch or a fresh instance from a full
 * screen close/reopen. A session whose {@code give}s all landed but whose
 * closing reconcile then failed (timeout, vault restart, a reverse-proxy
 * hiccup) stays {@code Active}, so a rebuild finds it again through the
 * ordinary active-session lookup and would otherwise hand the player a fresh,
 * enabled Claim button one tab switch away from re-sending every {@code
 * give} it already sent.
 *
 * <p>{@link PendingReconcileTracker} is what closes that gap: {@link #claim}
 * records the session's id and the exact {@code claimedStates} it built
 * whenever {@code sent > 0} and the reconcile fails, and {@link
 * #addClaimButton} checks it before deciding what to build. A session with a
 * pending entry gets {@link #addRetryReconcileButton} instead — wired to
 * {@link #retryReconcile}, which only ever retries the {@code reconcile}
 * call itself and never touches {@code sendCommand} again. See {@link
 * PendingReconcileTracker}'s own class javadoc for why this is a small,
 * dedicated, statically-reachable class rather than a retrofit of {@code
 * CheckoutSessionKeeper}.
 *
 * <h2>Why {@link #build} no longer blocks the render thread (issue #46, second pass)</h2>
 *
 * <p>{@link #build} used to make its vault calls — the active-session lookup,
 * then either {@link #loadSessionDetail} or the two-call {@link #fetchRows}
 * — synchronously, on the render thread, the same "accepted Phase 1
 * tradeoff" {@link MyVaultTab} and {@link ShopTab}'s listing fetch made. That
 * stopped being acceptable once a live re-test confirmed {@code
 * VaultScreen.switchTo} runs {@code rebuildWidgets()} — and with it, {@link
 * #build} — synchronously from a tab button's own click handler: a vault slow
 * to answer (or simply not up yet) froze the entire game, not just this tab,
 * for up to {@code VaultApiClient}'s connect-plus-request timeout every time
 * the player switched to Checkout.
 *
 * <p>{@link #refreshSession} is what {@link #build} now calls instead. It
 * runs the whole lookup sequence on {@link #fetchExecutor} as one background
 * task — all three possible vault calls, since which ones are needed depends
 * on the previous one's answer — and applies whatever it settles on back on
 * {@link #renderThreadExecutor} via {@link #applyOutcome}, the same
 * background-call/render-thread-continuation split {@code
 * ShopTab.dispatchTrade} uses for its trades. {@link #fetchOutcome} and the
 * private methods it calls are pure data: they take a {@link VaultApiClient}
 * and return an {@link Outcome}, touching no widget and no {@link
 * VaultScreen}, which is what makes them safe to run off-thread at all.
 * {@link #applyOutcome} is the only place an {@code Outcome} is turned into
 * the fields and widgets the rest of this class already knew how to build —
 * {@link #layoutSelection}, {@link #buildControls}, {@link #buildRows} and
 * {@link #addClaimButton} are all reused exactly as they were, just called
 * from a render-thread continuation instead of from {@link #build} directly.
 *
 * <p>Deliberately <em>not</em> touched: {@link #startCheckout} (the Start
 * Checkout button) and {@link #claim} (the Claim button), including the
 * {@link #loadSessionDetail} call {@code startCheckout} makes to read a
 * freshly created session back. Both still run synchronously on the render
 * thread, exactly as before. That is a scope decision, not an oversight —
 * see issue #46's brief: those two sit next to the real item-giving safety
 * invariants this class's javadoc spends most of its length on (the
 * {@code /give} command, the world-save-before-reconcile ordering, the
 * always-disable-after-claim rule), and folding them into this same pass
 * would risk changing behaviour those invariants depend on rather than only
 * fixing the freeze. They are marked out of scope for a reason, and are left
 * for a separate, careful pass of their own. This is also why {@link
 * #fetchSessionDetailOutcome} below is a deliberately independent copy of
 * {@link #loadSessionDetail}'s logic rather than a shared helper: {@code
 * startCheckout} still calls {@link #loadSessionDetail} directly, and
 * factoring the two together would couple a change meant only for {@link
 * #build}'s path into the one method this pass is explicitly not supposed to
 * touch.
 *
 * <h2>Why a rebuild mid-fetch cannot corrupt what is shown</h2>
 *
 * <p>{@link #build} calls {@link #refreshSession} again on every tab switch
 * and screen re-layout, on the <em>same</em> {@code CheckoutTab} instance — a
 * fresh instance only appears after the whole vault screen is closed and
 * reopened, per {@code VaultScreen}'s constructor. So a player who switches
 * away and back to this tab before an earlier fetch has landed leaves two
 * requests outstanding against one instance, and whichever answers
 * <em>last</em> is not automatically the one that should win: if the earlier
 * request happens to land after the later one already has, applying it would
 * silently replace fresher state with stale, and — since {@link
 * #applyOutcome} adds widgets — potentially add a second set of checkboxes or
 * a second Claim button on top of what the current build already put on
 * screen.
 *
 * <p>{@link #buildGeneration} is what rules that out. {@link #refreshSession}
 * bumps it and captures the new value into the background task's closure;
 * {@link #applyOutcome} compares its captured value against the field when
 * its answer lands and discards the answer if they no longer match — the
 * same generation-counter shape {@link dev.nategriff.mmocpg.LinkManager} uses
 * for its own poll loop, and for an analogous reason: like a poll task that
 * has already received its HTTP response and is about to write shared state,
 * a fetch here cannot be reliably cancelled once dispatched (there is no
 * cheap way to abort an in-flight {@code HttpClient.send}), so the guard has
 * to be "don't apply a stale answer" rather than "never let a stale request
 * finish".
 *
 * <p>Unlike {@code LinkManager}'s {@code generation} — and unlike {@code
 * ShopTab}'s {@code inFlight}/{@code tradeButtons} — this does not need to be
 * {@code static} or shared across instances. Both of those exist because the
 * state a stale task could clobber is shared or has a real-world side effect
 * a duplicate could repeat (a link flow's saved token; a trade the vault has
 * no idempotency key to deduplicate). {@link #refreshSession} dispatches a
 * read-only lookup with no such effect: a fresh {@code CheckoutTab} handed to
 * the player by a screen close/reopen has nothing to inherit from the
 * instance it replaced, and simply making its own independent request is the
 * right behaviour. So {@link #buildGeneration} only ever has to answer "is
 * this instance's own most recent fetch," which a plain, per-instance
 * {@code int} already does.
 *
 * <p>There is also no screen-closed case to special-case here the way {@code
 * ShopTab.dispatchTrade}'s completion callback has to. {@link #applyOutcome}
 * only ever touches this instance's own fields and, when the generation check
 * passes, the {@link VaultScreen} stashed in {@link #screen} — the same
 * screen {@link #build} was called with, since (per the paragraph above) this
 * instance is never handed a different one. If that screen has since been
 * closed, adding a widget to it is inert for exactly the reason {@code
 * ShopTab}'s class javadoc gives for its own case 1: nothing in any render or
 * input path still points at it.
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
     * Not {@code volatile}, for {@link ImportTab}'s reason: every write happens on
     * the render thread — from {@link #applyOutcome}, the button handlers'
     * {@code onPress}, or {@link #build} itself — and the only read is in
     * {@link #renderExtra}. {@link #build}'s own fetch moved off the render
     * thread in issue #46's second pass (see the class javadoc), but every write
     * this field sees still happens through a render-thread continuation
     * ({@link #applyOutcome}), so there is still no second thread to establish
     * an edge with.
     */
    private String statusMessage = "";

    /**
     * The <em>detail</em> response from {@code GET /api/sessions/{id}}, never the one
     * from the active-session lookup — see {@link #build} for why only the former
     * carries items.
     */
    private VaultApiClient.SessionResponse sessionDetail;

    /**
     * Set the instant {@link #refreshSession} dispatches and cleared the
     * instant its (non-stale) answer lands — see {@link #applyOutcome}.
     * Checked first in {@link #renderExtra}, ahead of {@link #showingSelection}
     * and {@link #statusMessage}, since neither view is known yet while this
     * is true: which one {@link #renderExtra} should even attempt to draw is
     * itself part of the answer being waited on.
     */
    private boolean loading;

    /**
     * Bumped by every {@link #refreshSession} call and captured into the
     * closure it dispatches; {@link #applyOutcome} compares its own captured
     * value against the current field to tell a superseded fetch from the
     * live one. See the class javadoc's "Why a rebuild mid-fetch cannot
     * corrupt what is shown" section for why a plain, per-instance field is
     * enough here, unlike {@code ShopTab.inFlight}.
     */
    private int buildGeneration;

    private final Executor fetchExecutor;
    private final Executor renderThreadExecutor;

    /** Stashed in {@link #build} because {@link #renderExtra} needs the font and dimensions. */
    private VaultScreen screen;

    // ------------------------------------------------------------------
    // Selection view state. All render-thread-only, for the reason
    // statusMessage above is: every write happens on the render thread
    // (applyOutcome, a checkbox's onValueChange, or the button handlers
    // below), so there is no second thread to establish an edge with, even
    // though the fetch that eventually calls applyOutcome runs off it.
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

    public CheckoutTab() {
        this(BuildFetchExecutor.EXECUTOR, BuildFetchExecutor.RENDER_THREAD);
    }

    /**
     * Package-private seam for {@code CheckoutTabTest}: the real fetch
     * executor is a background thread and the real render-thread executor
     * needs a running game, neither of which a unit test can step through.
     * Same testability concession {@code ShopTab}'s two-executor constructor
     * takes, for the same reason.
     */
    CheckoutTab(Executor fetchExecutor, Executor renderThreadExecutor) {
        this.fetchExecutor = fetchExecutor;
        this.renderThreadExecutor = renderThreadExecutor;
    }

    @Override
    public String label() {
        return "Checkout";
    }

    /**
     * Shows an immediate loading state and hands off to {@link
     * #refreshSession}, which asks whether there is a session to claim and,
     * once that answer (and whichever further call it implies) is in, shows
     * whichever of the two views it calls for — see the class javadoc's "Why
     * {@link #build} no longer blocks the render thread" section, and {@link
     * #fetchOutcome} for the routing logic itself. A 404 from the
     * active-session lookup is the ordinary "nothing checked out yet" answer
     * rather than a failure, and is what routes into {@link
     * #fetchSelectionOutcome}.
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
    /**
     * Invalidates a fetch still outstanding when the player switches to a
     * different tab — see {@code VaultTab.discard()}'s javadoc for the report
     * this fixes (Checkout's Claim button/checkboxes appearing on top of
     * whatever tab the player had switched to by the time this tab's fetch
     * landed). Bumping {@link #buildGeneration} with nothing dispatched
     * against the new value means {@link #applyOutcome} discards the answer
     * when it lands, exactly as it already does for a same-tab rebuild.
     */
    @Override
    public void discard() {
        ++buildGeneration;
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        // The screen cleared its widget set before calling this, so every widget
        // reference held here is already off the screen. Dropping them now means
        // a rebuild that turns out to need refreshStartButton (once the fetch
        // below lands and, if it lands on the selection view, buildControls
        // creates a fresh startButton) is never confused by a stale one.
        rowCheckboxes.clear();
        startButton = null;
        tierHelpButton = null;
        refreshSession(screen.client());
    }

    /**
     * Dispatches the fetch {@link #build} used to make synchronously before
     * issue #46's second pass — see the class javadoc's "Why {@link #build}
     * no longer blocks the render thread" section for the full reasoning.
     * Resolves the whole lookup ({@link #fetchOutcome}) on {@link
     * #fetchExecutor} as one background task, then applies whatever it
     * settled on via {@link #applyOutcome} on {@link #renderThreadExecutor}.
     *
     * <p>The three possible vault calls run as one background task rather
     * than as separate render-thread round trips (contrast {@code
     * ShopTab.dispatchInventorySellStack}, whose loop deliberately re-enters
     * the render thread between calls to remove an item that already sold):
     * nothing in this lookup has a per-step, render-thread-only side effect
     * to interleave with the next call, so there is nothing gained by
     * splitting the sequence up and every reason to keep the render thread
     * out of it until there is an actual answer to show.
     *
     * <p>Sets {@link #loading} and a neutral status line immediately, before
     * dispatching — the loading state a player switching to (or opening)
     * this tab needs to see right away, per the brief this pass was written
     * against — rather than leaving that to {@link #build}, so a test
     * driving this method directly (bypassing {@link #build}'s {@link
     * VaultScreen} requirement) observes the same immediate state a real tab
     * open would.
     *
     * <p>Package-private so {@code CheckoutTabTest} can drive it without a
     * live screen — same seam {@link #startCheckout} and {@link #fetchRows}
     * already provide.
     */
    void refreshSession(VaultApiClient client) {
        int myGeneration = ++buildGeneration;
        loading = true;
        statusMessage = "Checking your vault...";
        fetchExecutor.execute(() -> {
            Outcome outcome = fetchOutcome(client);
            renderThreadExecutor.execute(() -> applyOutcome(myGeneration, outcome));
        });
    }

    /**
     * Everything {@link #build} used to decide synchronously — which view to
     * show and what it should say — computed off the render thread. Pure:
     * takes a {@link VaultApiClient} and returns an {@link Outcome}, touching
     * no widget and no {@link VaultScreen}, mirroring exactly what the old
     * synchronous {@link #build} used to do inline, so {@link #applyOutcome}
     * has nothing left to decide, only to apply.
     */
    private static Outcome fetchOutcome(VaultApiClient client) {
        VaultApiClient.SessionResponse active;
        try {
            active = client.getActiveSession(GAME_ID);
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 404) {
                // No session yet, which is the ordinary state — this is where
                // the player starts one, rather than being sent to the
                // dashboard.
                return fetchSelectionOutcome(client);
            }
            return Outcome.claimSide(null, false, "Failed to check for a session: " + e.getMessage());
        } catch (InterruptedException e) {
            // Re-assert rather than swallow, matching MyVaultTab/ShopTab —
            // whatever owns this thread's interruption policy still needs it.
            // This thread is the shared fetch executor's, so leaving the flag
            // set is what lets it wind down properly.
            Thread.currentThread().interrupt();
            return Outcome.claimSide(null, false, "Failed to check for a session (interrupted).");
        } catch (Exception e) {
            return Outcome.claimSide(null, false, "Failed to check for a session: " + e.getMessage());
        }

        // A 2xx with an unusable body still has to be caught here: Gson hands back
        // null for an empty body and leaves any absent field null, so neither the
        // envelope nor its id is assumed present just because the call did not throw.
        if (active == null || active.id() == null || active.id().isEmpty()) {
            return Outcome.claimSide(null, false, "Active session lookup returned no session id.");
        }
        return fetchSessionDetailOutcome(client, active.id());
    }

    /**
     * Off-render-thread twin of {@link #loadSessionDetail}: the same vault
     * call and the same three-way outcome, but returned as an {@link
     * Outcome} instead of written straight to {@link #sessionDetail}/{@link
     * #statusMessage}, so {@link #fetchOutcome} can call it from {@link
     * #fetchExecutor}'s background thread.
     *
     * <p>Deliberately independent of {@link #loadSessionDetail} rather than
     * sharing a helper with it — see the class javadoc's "Why {@link #build}
     * no longer blocks the render thread" section for why: {@link
     * #loadSessionDetail} is also called from {@link #startCheckout}, which
     * this pass leaves running synchronously on the render thread on purpose,
     * and coupling the two would risk a change meant only for {@link
     * #build}'s path leaking into the one this pass is explicitly not
     * supposed to touch.
     */
    private static Outcome fetchSessionDetailOutcome(VaultApiClient client, String sessionId) {
        VaultApiClient.SessionResponse detail;
        try {
            detail = client.getSession(sessionId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.claimSide(null, false, "Failed to load session details (interrupted).");
        } catch (Exception e) {
            return Outcome.claimSide(null, false, "Failed to load session details: " + e.getMessage());
        }

        List<VaultApiClient.SessionItem> items = sessionItemsOf(detail);
        if (items.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            return Outcome.claimSide(detail, false, "Active session, but it holds no items.");
        }
        return Outcome.claimSide(detail, true, "Active session with " + items.size() + " item(s).");
    }

    /**
     * Off-render-thread version of what the old synchronous {@link #build}'s
     * no-active-session branch used to do inline: the same two-call {@link
     * #fetchRows} and the same status wording, returned as an {@link Outcome}
     * rather than written straight to fields.
     */
    private static Outcome fetchSelectionOutcome(VaultApiClient client) {
        List<CheckoutRow> fetched;
        try {
            fetched = fetchRows(client);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.selectionFailed("No active checkout. Failed to load your vault items (interrupted).");
        } catch (Exception e) {
            return Outcome.selectionFailed("No active checkout. Failed to load your vault items: " + e.getMessage());
        }

        String message = fetched.isEmpty()
            ? "No active checkout, and your vault holds nothing that can be checked out."
            : "No active checkout — tick the items you want and start one.";
        return Outcome.selectionSide(fetched, message);
    }

    /**
     * What {@link #fetchOutcome} settled on, carrying everything {@link
     * #applyOutcome} needs to reproduce the exact view the old synchronous
     * {@link #build} used to construct inline. {@code rows} is {@code null}
     * exactly when the selection fetch itself failed — the one case that used
     * to leave the tab with a bare status line and no controls at all — which
     * distinguishes it from an empty-but-successful fetch (an empty, non-null
     * list), where {@link #buildControls}/{@link #buildRows} still run so the
     * player at least sees the (empty) selection view rather than nothing.
     */
    private record Outcome(
        boolean selection, List<CheckoutRow> rows,
        VaultApiClient.SessionResponse sessionDetail, boolean claimable, String statusMessage
    ) {
        /** The claim-ish branch: either a Claim button (claimable) or just a status line. */
        static Outcome claimSide(VaultApiClient.SessionResponse sessionDetail, boolean claimable, String statusMessage) {
            return new Outcome(false, null, sessionDetail, claimable, statusMessage);
        }

        /** The selection branch, with rows to show (possibly none). */
        static Outcome selectionSide(List<CheckoutRow> rows, String statusMessage) {
            return new Outcome(true, rows, null, false, statusMessage);
        }

        /** The selection branch, but the fetch itself failed — no rows, no controls. */
        static Outcome selectionFailed(String statusMessage) {
            return new Outcome(true, null, null, false, statusMessage);
        }
    }

    /**
     * Runs on the render thread. Turns a finished {@link #fetchOutcome} into
     * the fields and widgets {@link #build} used to construct directly —
     * unless {@link #build} (via {@link #refreshSession}) has since run
     * again, in which case {@code myGeneration} no longer matches {@link
     * #buildGeneration} and this answer is discarded as superseded. See the
     * class javadoc's "Why a rebuild mid-fetch cannot corrupt what is shown"
     * section for why that comparison is enough on its own, with no
     * screen-closed case to special-case separately.
     */
    private void applyOutcome(int myGeneration, Outcome outcome) {
        if (myGeneration != buildGeneration) {
            return;
        }
        loading = false;
        statusMessage = outcome.statusMessage();
        VaultScreen currentScreen = this.screen;

        if (outcome.selection()) {
            List<CheckoutRow> fetchedRows = outcome.rows();
            if (fetchedRows == null) {
                // The selection fetch itself failed: nothing to tick, no
                // controls to offer — matches the old synchronous build()'s
                // own catch branches, which left the tab with a bare status
                // line and no widgets either.
                layoutSelection(List.of(), 0);
                return;
            }
            // rowCapacity needs a real screen's height; a test that calls
            // refreshSession directly (screen still null) gets "show
            // everything" instead, the same test-mode fallback ShopTab's own
            // layoutForTests uses in place of a live screen's dimensions.
            int capacity = currentScreen != null ? rowCapacity(currentScreen.height) : fetchedRows.size();
            layoutSelection(fetchedRows, capacity);
            if (currentScreen != null) {
                buildControls(currentScreen);
                buildRows(currentScreen);
            }
            return;
        }

        showingSelection = false;
        sessionDetail = outcome.sessionDetail();
        if (outcome.claimable() && currentScreen != null) {
            addClaimButton(currentScreen);
        }
    }

    /**
     * Loads a session's items and describes what it holds in the status line.
     * Still called synchronously, on the render thread, from {@link
     * #startCheckout}'s button-click handler — see the class javadoc's "Why
     * {@link #build} no longer blocks the render thread" section for why this
     * one is deliberately left as-is rather than folded into {@link
     * #fetchSessionDetailOutcome}'s async twin.
     *
     * <p>Factored out of the old synchronous {@link #build} because {@link
     * #startCheckout} needs exactly the same thing: the create response
     * carries only {@code {"id", "gameId", "status"}}, the same item-less
     * envelope the active-session lookup returns, so a freshly created
     * session has to be read back through {@code GET /api/sessions/{id}}
     * before there is anything to claim. Sharing this with what {@link
     * #build} used to do directly is what made the post-create view
     * genuinely the same view a rebuild would produce, rather than a second
     * one that had to be kept in step by hand — {@link
     * #fetchSessionDetailOutcome} now plays that same role for {@link
     * #build}'s own (async) path.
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

    /**
     * Puts up whichever button matches this session's state: the ordinary
     * Claim button, or — issue #60 — a "Retry closing session" button when
     * {@link PendingReconcileTracker} says this session's items were already
     * given out and only the closing reconcile is still outstanding. Folding
     * the check in here rather than at each call site means every caller
     * (currently just {@link #applyOutcome}) gets the swap for free, and a
     * freshly created session from {@link #onStartPressed} — whose id cannot
     * possibly have a pending entry yet — pays only a single, harmless map
     * lookup to confirm that.
     */
    private void addClaimButton(VaultScreen screen) {
        if (sessionDetail != null
                && PendingReconcileTracker.INSTANCE.pendingClaimedStates(sessionDetail.id()) != null) {
            addRetryReconcileButton(screen);
            return;
        }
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
     * The issue #60 stand-in for the ordinary Claim button: same bounds, same
     * placement, but wired to {@link #retryReconcile} instead of {@link
     * #claim}, so pressing it can never re-send a {@code /give}.
     */
    private void addRetryReconcileButton(VaultScreen screen) {
        screen.addRenderableWidget(Button.builder(Component.literal("Retry closing session"), this::retryReconcile)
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
     * can drive it straight against a fake vault; {@link #fetchSelectionOutcome}
     * is the one production caller and is where the failure is turned into a
     * status line.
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
     * Puts a joined item list on the tab: nothing ticked, window back at the
     * top, no lock. The half of the selection view's build-out that needs no
     * screen (see {@link #applyOutcome}), which is what lets {@code
     * CheckoutTabTest} drive the real code path — same seam {@link
     * ImportTab#layout} provides, and like it, on the production path too.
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
     * calls for. Called from {@link #applyOutcome} — where the removals are
     * usually no-ops, since the screen cleared its widget set before {@link
     * #build} kicked off the fetch that led here — and from every scroll,
     * where they are not.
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

    boolean loading() {
        return loading;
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
        // Issue #59: gate before the per-item loop below ever calls sendCommand.
        // Checked fresh on every claim, not cached — a player's permission level
        // can change mid-session (op'd, cheats toggled) — and before anything
        // else in this method runs: nothing is sent, nothing is touched, and the
        // session is left exactly as it was (no closeSession, no button change)
        // when this fails. See PermissionGate's class javadoc for the javap
        // corroboration behind this exact check.
        if (!PermissionGate.hasGamemasterPermission(player.permissions())) {
            statusMessage = "Insufficient permission to claim — this requires cheats enabled "
                + "(singleplayer) or operator status (server).";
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
        // Issue #60: a reconcile that fails here leaves the session Active with
        // the player already holding sent items — a rebuild (tab switch, or a
        // full screen close/reopen) must not offer a fresh, enabled Claim button
        // that would resend every /give above. Recorded only when sent > 0: if
        // nothing was actually given, there is nothing a re-claim could
        // duplicate, so there is nothing worth tracking. See
        // PendingReconcileTracker's class javadoc for the full design.
        //
        // sessionDetail != null is checked explicitly here, matching
        // closeSession's own guard just above, rather than relying on
        // closeSession(null session) already returning false: that would
        // route here into the recordFailure branch and NPE on
        // sessionDetail.id() below it.
        if (sent > 0 && sessionDetail != null) {
            if (closed) {
                PendingReconcileTracker.INSTANCE.clear(sessionDetail.id());
            } else {
                PendingReconcileTracker.INSTANCE.recordFailure(sessionDetail.id(), claimedStates);
            }
        }
        button.active = false;
        button.setMessage(Component.literal(closed ? "Claimed — vault session closed" : "Claim sent"));
        statusMessage = status.toString();
    }

    /**
     * Retries {@link #closeSession} for a session whose original claim
     * already sent its {@code /give} commands but whose reconcile then
     * failed — the button {@link #addClaimButton} substitutes in place of a
     * fresh Claim button when {@link PendingReconcileTracker} has a pending
     * entry for {@link #sessionDetail}'s id. See issue #60.
     *
     * <p>Never calls {@code sendCommand}: the items were already given on
     * the run that recorded the pending entry, so all this does is retry the
     * {@code POST /api/sessions/{id}/reconcile} call with the exact {@code
     * claimedStates} that run built. On success the entry is cleared and the
     * button locks, mirroring {@link #claim}'s own success path. On failure
     * the button is deliberately left active so the player can retry again —
     * there is no fallback to a plain enabled Claim button here, since that
     * would resend the gives and duplicate the items.
     */
    private void retryReconcile(Button button) {
        if (sessionDetail == null || sessionDetail.id() == null) {
            statusMessage = "No session to retry.";
            return;
        }
        String sessionId = sessionDetail.id();
        List<VaultApiClient.LiveItemState> claimedStates = PendingReconcileTracker.INSTANCE.pendingClaimedStates(sessionId);
        if (claimedStates == null) {
            // Nothing pending anymore — e.g. cleared by a retry that landed
            // through some other path. Reopening the tab re-derives the right
            // view via the ordinary build() flow.
            statusMessage = "Nothing pending to retry — reopen this tab.";
            return;
        }

        StringBuilder status = new StringBuilder("Retrying vault sync for previously claimed items.");
        boolean closed = closeSession(claimedStates, status);
        if (closed) {
            PendingReconcileTracker.INSTANCE.clear(sessionId);
            button.active = false;
            button.setMessage(Component.literal("Claimed — vault session closed"));
        }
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
        return sessionItemsOf(sessionDetail);
    }

    /**
     * Static twin of {@link #sessionItems} that reads a passed-in {@code
     * SessionResponse} instead of {@link #sessionDetail}, so {@link
     * #fetchSessionDetailOutcome} can call it from the background thread
     * without touching this instance at all.
     */
    private static List<VaultApiClient.SessionItem> sessionItemsOf(VaultApiClient.SessionResponse detail) {
        if (detail == null || detail.items() == null) {
            return List.of();
        }
        return detail.items();
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        if (loading) {
            // Neither view is known yet, and on a rebuild (a tab switch away
            // and back, a resize) showingSelection/rows may still hold the
            // *previous* fetch's answer until applyOutcome overwrites them —
            // rendering through either branch below during that window would
            // show a stale, checkbox-less scrollbar or a claim view for a
            // session that may no longer be the active one. The centred
            // layout is reused here (rather than renderSelection's) since it
            // is the more neutral of the two: the selection view's rows have
            // nothing to scroll yet either way.
            renderCenteredStatus(graphics, currentScreen);
            return;
        }
        if (showingSelection) {
            renderSelection(graphics, currentScreen);
            return;
        }
        renderCenteredStatus(graphics, currentScreen);
    }

    /**
     * The claim view's chrome, and — since issue #46's second pass — the
     * loading state too: a status line centred under where the Claim button
     * sits (or would sit). Word-wrapped for LinkTab/ImportTab's reason: the
     * failure branches put a whole {@code VaultApiException} message
     * ("vault API error 500: <body>") in here, which would otherwise run off
     * both edges.
     */
    private void renderCenteredStatus(GuiGraphicsExtractor graphics, VaultScreen screen) {
        if (statusMessage.isEmpty()) {
            return;
        }
        int wrapWidth = statusWrapWidth(screen.width);
        graphics.textWithWordWrap(
            screen.font(),
            Component.literal(statusMessage),
            screen.width / 2 - wrapWidth / 2,
            screen.height / 2 + STATUS_Y_OFFSET,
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
