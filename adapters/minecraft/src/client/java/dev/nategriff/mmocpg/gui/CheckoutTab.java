package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.MmoCpgMod;
import dev.nategriff.mmocpg.PendingReconcileTracker;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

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
 *   <li><b>No session (a 404)</b> — the selection view: one ticking slot per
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
 * <p>Each item is a ticking {@link SlotButton} in the grid. The ticks live in
 * {@link #selectedIds}, not on the widgets, because a slot scrolled out of view
 * has its widget destroyed. An ineligible item's slot is dimmed and inactive,
 * with the vault's reason in its tooltip. {@link #setSelected} refuses
 * ineligible ids anyway: the selection, not the widget, is what {@link
 * #startCheckout} reads.
 *
 * <h2>Why the claim issues a {@code /give} command instead of building an ItemStack</h2>
 *
 * <p>This is the grant-direction mirror of {@link InventoryScanner#removeImportedStack},
 * and it fails the same way if done naively. This flow runs in the player's
 * own game with no server-side half, not even in singleplayer,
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
 * the vault's abandon sweeper ({@code vault-worker/src/sweep.ts},
 * on a 60s tick with a 5 minute timeout) flips any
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
 * a fresh Import. Items deliberately skipped (an item id or enchantment this game lacks) are
 * left out of the reported list on purpose: {@code Reconcile} returns every session
 * item it was <em>not</em> told about to {@code Stored}, which is exactly right for
 * something that never reached the player. An item whose {@code give} was sent but
 * never seen to arrive is different: it is reported {@code unconfirmed}, and the
 * vault Locks it for an administrator to settle.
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
 * <h2>Why a full screen close/reopen mid-claim also needed {@link PendingReconcileTracker} (issue #83 follow-up)</h2>
 *
 * <p>{@link #claimRunInFlight} closes the same-instance version of this
 * problem — a tab switch away and back while a claim's confirmation is still
 * pending — but it is a plain, per-instance field. A full screen close/reopen
 * (Escape, then {@code V} again) constructs a genuinely new {@code
 * CheckoutTab} instance, per {@code VaultScreen}'s constructor building its
 * tab list exactly once, with its own fresh {@code claimRunInFlight} starting
 * {@code false}. The instance whose claim is still pending does not stop
 * running just because the screen closed: its scheduled confirmation
 * read-back runs on {@link #renderThreadExecutor}, a client-wide task queue
 * in production, not scoped to any screen or tab instance. Left unclosed, the
 * fresh instance's {@link #addClaimButton} would find the session still
 * {@code Active} (the reconcile that would close it has not run yet) and no
 * {@link PendingReconcileTracker} failure entry either (nothing has failed —
 * a claim is simply still in progress), and would fall through to a fresh,
 * enabled Claim button one click away from dispatching a second, independent
 * round of {@code /give} commands for the same session.
 *
 * <p>{@link PendingReconcileTracker#markClaimInFlight}/{@link
 * PendingReconcileTracker#isClaimInFlight}/{@link
 * PendingReconcileTracker#clearClaimInFlight} close this the same way the
 * paragraph above closes the reconcile-failure case: a static, session-id-
 * keyed marker that survives the instance boundary a plain field cannot.
 * {@link #dispatchClaim} marks it at the same instant it sets {@code
 * claimRunInFlight}, before the first {@code /give} is sent, and also
 * refuses to dispatch a second time when it is already set — closing the
 * gap at the point the side effect actually happens, not only where a button
 * is drawn, the same defense-in-depth {@link #claimRunInFlight}'s own check
 * already applies to the same-instance case. {@link #addClaimButton} checks
 * it too, alongside its existing {@link PendingReconcileTracker#pendingClaimedStates}
 * check, and substitutes a disabled, honestly-worded button (see {@link
 * #addClaimInFlightButton}) in place of either the ordinary Claim button or
 * the "Retry closing session" one — nothing has failed yet, so offering a
 * retry that could resend {@code /give} would be wrong. {@link #finishClaim}
 * clears the marker unconditionally, at the same point it unconditionally
 * clears {@code claimRunInFlight} — see {@link PendingReconcileTracker#clearClaimInFlight}'s
 * own javadoc for why that composes correctly with the reconcile-failure
 * tracking regardless of whether the run's reconcile ultimately succeeded or
 * failed.
 *
 * <h2>Why {@link #build} no longer blocks the render thread (issue #46, second pass)</h2>
 *
 * <p>{@link #build} used to make its vault calls — the active-session lookup,
 * then either the session read or the two-call {@link #fetchRows}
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
 * <p>The button presses follow the same split: {@link #startCheckout}, {@link
 * #retryReconcile}, the claim call and the closing reconcile at the end of a
 * claim all run on {@link #fetchExecutor}. That executor has one thread, which
 * is what lets a rebuilt tab trust its own lookup: it is queued behind
 * whatever call was already under way.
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

    // ------------------------------------------------------------------
    // Selection-view layout. Deliberately the same numbers ImportTab uses:
    // the two tabs show the same kind of list, and a player switching between
    // them should not have the rows jump.
    // ------------------------------------------------------------------


    /** Wide enough for the longest label this button wears ({@link #STARTED_LABEL}). */
    private static final int START_BUTTON_WIDTH = 170;
    /** Gap between the start button and {@link TierHelp}'s button beside it. */
    private static final int TIER_HELP_GAP = 8;


    /** Label the start button wears once a session has actually been created. */
    private static final String STARTED_LABEL = "Checkout started";
    private static final String CLOSING_LABEL = "Closing session...";
    private static final String RETRY_LABEL = "Retry closing session";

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

    /**
     * Issue #83's in-flight guard. Set the instant {@link #dispatchClaim}
     * dispatches its (now asynchronous) run and cleared, unconditionally,
     * only once that run has genuinely finished — every {@code give} sent,
     * the confirmation read-back settled, and {@link #closeSession} (plus
     * {@link PendingReconcileTracker} bookkeeping) attempted. See {@link
     * #dispatchClaim}'s javadoc for the full reasoning.
     *
     * <p><b>Deliberately not {@link #buildGeneration}, and not reset by
     * {@link #build}/{@link #refreshSession}/{@link #applyOutcome} the way
     * {@link #showingSelection}/{@link #sessionDetail}/etc. are.</b> Before
     * issue #83, {@link #claim} was fully synchronous — the whole give-loop,
     * the reconcile call, and the button's final state all ran to completion
     * within one render-thread button-press callback, with no in-flight flag
     * of any kind, because Minecraft's single-threaded input dispatch made a
     * second click physically impossible until the call returned. Waiting on
     * a read-back confirmation gives this method a real asynchronous gap for
     * the first time, and that implicit safety disappears the instant it
     * does — exactly the mechanism {@code sdd/issues-76-78-race-fix-report.md}
     * documents for {@code ImportTab.importRunInFlight}: a rebuild (a tab
     * switch away and back on this <em>same</em> {@code CheckoutTab}
     * instance — {@code VaultScreen.switchTo} reuses the tab list built once
     * in its constructor, per that class's own source) calls {@link #build}
     * again, which calls {@link #refreshSession}, which — once its fetch
     * lands — can call {@link #addClaimButton} again while the earlier
     * claim's confirmation is still pending. The session is still {@code
     * Active} at that point (the reconcile that would close it has not run
     * yet), so a fresh, would-be-enabled Claim button is exactly what a
     * rebuild produces unless this field stops it. If a rebuild reset this
     * field the way the pre-fix {@code importRunInFlight} was reset by
     * {@code layout()}, a second {@link #dispatchClaim} could start while
     * the first is still waiting on its read-back, sending a second round of
     * {@code give} commands for the same session items — real duplication,
     * not merely stale UI. This field changes only at {@link
     * #dispatchClaim}'s own check-and-set (the instant a run actually
     * starts) and {@link #finishClaim}'s unconditional clear (the instant
     * one actually ends), regardless of how many rebuilds happen in between.
     *
     * <p>Also deliberately <em>not</em> {@code static} — unlike {@code
     * ShopTab.inventorySellInFlight}, which has to be shared across the two
     * different call paths (bulk and row) that can race each other. A claim
     * only ever starts from this one instance's own {@link #claim} entry
     * point, so a per-instance field is enough to stop it racing itself, the
     * same per-instance shape {@code ImportTab.importRunInFlight} uses for
     * an analogous single-entry-point run.
     *
     * <p><b>A full screen close/reopen — which hands the player a genuinely
     * <em>different</em> {@code CheckoutTab} instance, not just a rebuilt
     * one — is out of THIS field's reach</b> (its fresh {@code
     * claimRunInFlight} starts {@code false}, same as {@code
     * ImportTab.importRunInFlight}'s own scope boundary), but is <em>not</em>
     * left unguarded overall: {@link PendingReconcileTracker#isClaimInFlight}
     * is the cross-instance counterpart that closes exactly that gap — see
     * the class javadoc's "Why a full screen close/reopen mid-claim also
     * needed PendingReconcileTracker" section, and {@link #dispatchClaim}'s
     * javadoc, for the full reasoning. This field's own contract is
     * unchanged by that follow-up: it still changes only at {@link
     * #dispatchClaim}'s check-and-set and {@link #finishClaim}'s
     * unconditional clear, and is still the only thing standing between two
     * clicks on the exact same live widget.
     */
    private boolean claimRunInFlight;

    /** The same fact for every instance, for {@link InventoryBusy}. */
    private static boolean claimRunningInAnyTab;

    static boolean anyClaimRunning() {
        return claimRunningInAnyTab;
    }

    static void resetSharedStateForTests() {
        claimRunningInAnyTab = false;
    }

    /**
     * How long to wait before the first read-back check {@link
     * #confirmClaim} makes, and the base of the doubling backoff it applies
     * between subsequent attempts — mirrors {@code
     * InventoryScanner.CONFIRM_INITIAL_DELAY_MS}/{@code CONFIRM_MAX_ATTEMPTS}
     * exactly (250ms, doubling to 8000ms across {@link
     * #CONFIRM_MAX_ATTEMPTS} of 6 attempts), just declared separately here:
     * {@code InventoryScanner}'s constants are package-private to {@code
     * dev.nategriff.mmocpg}, and this class lives in {@code
     * dev.nategriff.mmocpg.gui} — see this class's own javadoc for why the
     * confirmation logic itself is new, purpose-built code rather than a
     * call into {@code InventoryScanner.confirmSlotState}.
     */
    private static final long CONFIRM_INITIAL_DELAY_MS = 250;

    /** See {@link #CONFIRM_INITIAL_DELAY_MS}'s javadoc. */
    private static final int CONFIRM_MAX_ATTEMPTS = InventoryScanner.CONFIRM_MAX_ATTEMPTS;

    private final Executor fetchExecutor;
    private final Executor renderThreadExecutor;

    /**
     * The delay-scheduling capability {@link #confirmClaim} needs — production
     * wires {@link InventoryScanner#PRODUCTION_DELAY_SCHEDULER}, a test passes
     * a fake that runs (or holds) its queued checks on demand instead of
     * waiting on the real clock. Same seam {@code ImportTab.confirmScheduler}
     * takes for its own read-back confirmation.
     */
    private final InventoryScanner.DelayScheduler confirmScheduler;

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
    private int capacity;
    /** Slots in a row: 1 until {@link #build}, so that the window moves one item at a time. */
    private int columns = 1;

    /**
     * Set the moment {@code POST /api/sessions} returns successfully, cleared
     * only by a fresh {@link #layoutSelection}. Separate from the button's own
     * {@code active} flag because {@link #refreshStartButton} recomputes that
     * from the selection on every tick, and this lock has to survive the player
     * carrying on clicking afterwards — those items are checked out now, and a
     * second create against the same ids is at best a guaranteed 400.
     */
    private boolean checkoutStarted;

    /** True from the Start Checkout press until the vault has answered, so a second press does nothing. */
    private boolean startInFlight;

    /** The row checkboxes currently on screen, so a scroll can take them off it again. */
    private final List<SlotButton> rowSlots = new ArrayList<>();
    /** The item whose details are shown: the last one hovered or clicked. */
    private String focusId;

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
        this(BuildFetchExecutor.EXECUTOR, BuildFetchExecutor.RENDER_THREAD, InventoryScanner.PRODUCTION_DELAY_SCHEDULER);
    }

    /**
     * Package-private seam for {@code CheckoutTabTest}: the real fetch
     * executor is a background thread and the real render-thread executor
     * needs a running game, neither of which a unit test can step through.
     * Same testability concession {@code ShopTab}'s two-executor constructor
     * takes, for the same reason. Uses the real {@link
     * InventoryScanner#PRODUCTION_DELAY_SCHEDULER} for {@link #confirmClaim}
     * — fine for every test that does not itself exercise the claim
     * confirmation path (the whole suite before issue #83); the tests that do
     * use the three-argument constructor below instead.
     */
    CheckoutTab(Executor fetchExecutor, Executor renderThreadExecutor) {
        this(fetchExecutor, renderThreadExecutor, InventoryScanner.PRODUCTION_DELAY_SCHEDULER);
    }

    /**
     * Package-private seam for the subset of {@code CheckoutTabTest} that
     * drives {@link #dispatchClaim} and needs to control the confirmation
     * delay directly — a real {@link InventoryScanner.DelayScheduler} waits
     * on the wall clock, which a unit test cannot step through, and the race
     * test (issue #83's "a second claim attempt while the first is still
     * pending must be refused") needs to hold a confirmation open rather than
     * let it answer immediately.
     */
    CheckoutTab(Executor fetchExecutor, Executor renderThreadExecutor, InventoryScanner.DelayScheduler confirmScheduler) {
        this.fetchExecutor = fetchExecutor;
        this.renderThreadExecutor = renderThreadExecutor;
        this.confirmScheduler = confirmScheduler;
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
        rowSlots.clear();
        focusId = null;
        columns = Chest.COLUMNS;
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
     * Reads a session's items and describes what it holds. Used for the session
     * {@link #build} finds and for the one {@link #startCheckout} has just
     * created: a create response carries only the id, game and status, so both
     * have to read the session back before there is anything to claim.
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
            // The grid needs a real screen's size; a test that calls
            // refreshSession directly (screen still null) gets "show
            // everything" instead, the same test-mode fallback ShopTab's own
            // layoutForTests uses in place of a live screen's dimensions.
            int cells = currentScreen != null ? currentScreen.chest().cells() : fetchedRows.size();
            layoutSelection(fetchedRows, cells);
            if (currentScreen != null) {
                buildControls(currentScreen);
                buildRows(currentScreen);
            }
            return;
        }

        showingSelection = false;
        sessionDetail = outcome.sessionDetail();
        scrollOffset = 0;
        if (currentScreen != null) {
            capacity = currentScreen.chest().cells();
            buildSessionSlots(currentScreen);
        }
        if (outcome.claimable() && currentScreen != null) {
            addClaimButton(currentScreen);
        }
    }

    /**
     * Puts up whichever button matches this session's state: the ordinary
     * Claim button; a "Retry closing session" button (issue #60) when
     * {@link PendingReconcileTracker} says this session's items were already
     * given out and only the closing reconcile is still outstanding; or a
     * disabled, honestly-worded button (issue #83's close/reopen follow-up)
     * when {@link PendingReconcileTracker} says a claim for this session is
     * genuinely still in flight, possibly dispatched by a
     * <em>different</em> {@code CheckoutTab} instance than this one (see
     * {@link #claimRunInFlight}'s javadoc and the class javadoc's "close/
     * reopen" section). Both are set while the
     * closing reconcile is under way (see {@link #finishClaim}), and after a
     * game that exited during it; the failure record is checked first because
     * it offers the one action that is safe either way.
     * Folding both checks in here rather
     * than at each call site means every caller (currently just {@link
     * #applyOutcome}) gets the swap for free, and a freshly created session
     * from {@link #onStartPressed} — whose id cannot possibly have either
     * kind of entry yet — pays only two harmless map/set lookups to confirm
     * that.
     */
    private void addClaimButton(VaultScreen screen) {
        String sessionId = sessionDetail != null ? sessionDetail.id() : null;
        if (PendingReconcileTracker.INSTANCE.pendingClaimedStates(sessionId) != null) {
            addRetryReconcileButton(screen);
            return;
        }
        if (PendingReconcileTracker.INSTANCE.isClaimInFlight(sessionId)) {
            addClaimInFlightButton(screen);
            return;
        }
        Button button = Button.builder(Component.literal("Claim"), this::claim)
            .bounds(screen.chest().innerLeft(), screen.chest().controlsY(), BUTTON_WIDTH, Chest.BUTTON_HEIGHT)
            .build();
        // Issue #83: a rebuild while an earlier claim's confirmation is still
        // pending (the session is still Active -- the reconcile that would
        // close it has not run yet, so PendingReconcileTracker's failure map
        // has no entry and neither branch above fires) must not hand the
        // player a fresh, enabled Claim button. claimRunInFlight is what
        // still says no for a rebuild of THIS instance even though this
        // build has no other way to know a run is pending — see its own
        // javadoc. Mirrors ImportTab.refreshSendButton's `!importRunInFlight`
        // term for the same reason. The cross-instance case (a full screen
        // close/reopen, a different instance's claimRunInFlight always false
        // here) is what the isClaimInFlight branch above exists to catch
        // instead — by the time control reaches this line, both guards have
        // already had their say.
        button.active = !claimRunInFlight;
        screen.addRenderableWidget(button);
    }

    /**
     * The issue #60 stand-in for the ordinary Claim button: same bounds, same
     * placement, but wired to {@link #retryReconcile} instead of {@link
     * #claim}, so pressing it can never re-send a {@code /give}.
     */
    private void addRetryReconcileButton(VaultScreen screen) {
        screen.addRenderableWidget(Button.builder(Component.literal(RETRY_LABEL), this::retryReconcile)
            .bounds(screen.chest().innerLeft(), screen.chest().controlsY(), BUTTON_WIDTH, Chest.BUTTON_HEIGHT)
            .build());
    }

    /**
     * Issue #83's close/reopen follow-up: what a fresh {@code CheckoutTab}
     * instance offers in place of the ordinary Claim button when {@link
     * PendingReconcileTracker#isClaimInFlight} says a claim for this session
     * is genuinely still being confirmed by a <em>different</em> instance.
     * Deliberately not wired to {@link #claim} or {@link #retryReconcile} at
     * all — {@code active = false} makes it inert either way (see {@code
     * AbstractWidget.mouseClicked}'s early return, already relied on
     * elsewhere in this class for ineligible checkboxes), but leaving its
     * {@code onPress} a plain no-op keeps that inert-ness true by
     * construction rather than by an active state some future change could
     * accidentally flip. {@link #statusMessage} is overwritten here with the
     * honest explanation — {@link #applyOutcome} already set it to the
     * generic "Active session with N item(s)." a moment before calling this
     * method (see {@link #applyOutcome}'s own ordering), and that generic
     * line would otherwise leave the player looking at a dead button with no
     * indication it is temporary rather than stuck.
     */
    private void addClaimInFlightButton(VaultScreen screen) {
        statusMessage = "A claim for this session is already in progress — please wait a moment and try "
            + "reopening this screen.";
        Button button = Button.builder(Component.literal("Claim in progress..."), b -> { })
            .bounds(screen.chest().innerLeft(), screen.chest().controlsY(), BUTTON_WIDTH, Chest.BUTTON_HEIGHT)
            .build();
        button.active = false;
        screen.addRenderableWidget(button);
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
        this.capacity = Math.max(0, rowCapacity);
        this.scrollOffset = 0;
        this.checkoutStarted = false;
        this.showingSelection = true;
        this.sessionDetail = null;
    }

    private void buildControls(VaultScreen screen) {
        Chest chest = screen.chest();
        startButton = Button.builder(Component.literal(""), this::onStartPressed)
            .bounds(chest.innerLeft(), chest.controlsY(), START_BUTTON_WIDTH, Chest.BUTTON_HEIGHT)
            .build();
        screen.addRenderableWidget(startButton);
        tierHelpButton = TierHelp.button(chest.innerLeft() + START_BUTTON_WIDTH + TIER_HELP_GAP, chest.controlsY());
        screen.addRenderableWidget(tierHelpButton);
        refreshStartButton();
    }

    /** Takes the window's slots off the screen and puts the current ones on. */
    private void buildRows(VaultScreen screen) {
        removeSlots(screen);

        Chest chest = screen.chest();
        int cell = 0;
        for (CheckoutRow row : visibleRows()) {
            String itemId = row.item().id();
            VaultApiClient.CanonicalItem item = row.item();
            SlotButton slot = new SlotButton(chest.cellX(cell), chest.cellY(cell), ItemDisplay.name(item),
                ItemIcons.of(item.nativeItemId(), item.tags()), item.quantity(), true, selectedIds.contains(itemId),
                details(row), pressed -> {
                    focusId = itemId;
                    setSelected(itemId, pressed.selected());
                });
            slot.active = row.eligible();
            rowSlots.add(slot);
            screen.addRenderableWidget(slot);
            cell++;
        }
    }

    /** What is checked out, to look at: the Claim button gives all of it. */
    private void buildSessionSlots(VaultScreen screen) {
        removeSlots(screen);

        Chest chest = screen.chest();
        List<VaultApiClient.SessionItem> items = sessionItems();
        for (int cell = 0; cell < Chest.shown(scrollOffset, items.size(), capacity); cell++) {
            VaultApiClient.SessionItem sessionItem = items.get(scrollOffset + cell);
            VaultApiClient.CanonicalItem item = sessionItem.item();
            if (item == null) {
                continue;
            }
            SlotButton slot = new SlotButton(chest.cellX(cell), chest.cellY(cell), ItemDisplay.name(item),
                ItemIcons.of(sessionItem.nativeItemId(), item.tags()), item.quantity(), false, false,
                List.of("Tier " + item.tier(), "Quantity " + item.quantity()), pressed -> { });
            rowSlots.add(slot);
            screen.addRenderableWidget(slot);
        }
    }

    private void removeSlots(VaultScreen screen) {
        for (SlotButton stale : rowSlots) {
            screen.removeWidget(stale);
        }
        rowSlots.clear();
    }

    /** What a slot's tooltip and the details box say about an item. */
    static List<String> details(CheckoutRow row) {
        List<String> details = new ArrayList<>();
        details.add("Tier " + row.item().tier());
        details.add("Quantity " + row.item().quantity());
        if (!row.eligible()) {
            details.add("Cannot check out: " + row.reason());
        }
        return details;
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
        String idle = startInFlight ? "Starting..." : "Start Checkout (" + selectedIds.size() + ")";
        button.setMessage(Component.literal(checkoutStarted ? STARTED_LABEL : idle));
        button.active = !checkoutStarted && !startInFlight && !selectedIds.isEmpty();
    }

    /** The rows the window currently puts on screen. */
    List<CheckoutRow> visibleRows() {
        return rows.subList(scrollOffset, scrollOffset + Chest.shown(scrollOffset, rows.size(), capacity));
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
     * The wheel moves the grid a line at a time.
     *
     * <p>Only the sign of {@code scrollY} is used: a mouse reports ±1 per notch
     * but a trackpad reports arbitrary fractions.
     */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY == 0) {
            return false;
        }
        int delta = (scrollY > 0 ? -ScrollWindow.ROWS_PER_NOTCH : ScrollWindow.ROWS_PER_NOTCH) * columns;
        int total = showingSelection ? rows.size() : sessionItems().size();
        int target = Chest.clampOffset(scrollOffset + delta, total, capacity, columns);
        if (target == scrollOffset) {
            return false;
        }
        scrollOffset = target;
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            if (showingSelection) {
                buildRows(currentScreen);
            } else {
                buildSessionSlots(currentScreen);
            }
        }
        return true;
    }

    private void onStartPressed(Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            startCheckout(currentScreen.client());
        }
    }

    /**
     * Creates the session from the current selection and reads it back so the
     * claim view can take over in place. The vault calls run on {@link
     * #fetchExecutor}; {@link #applyStart} shows the result.
     *
     * <p>Package-private, taking the client rather than reading it off the
     * screen, so {@code CheckoutTabTest} can drive it against a fake vault.
     */
    void startCheckout(VaultApiClient client) {
        if (ServerGateway.active()) {
            statusMessage = ServerGateway.USE_SERVER;
            return;
        }
        if (startInFlight) {
            return;
        }
        List<String> itemIds = selectedItemIds();
        if (itemIds.isEmpty()) {
            // Not reachable by pressing — the button is disabled at zero — but
            // the call must still be inert rather than falling back to
            // checking out the whole list.
            statusMessage = "Nothing ticked — choose the items you want to check out.";
            return;
        }

        int myGeneration = buildGeneration;
        startInFlight = true;
        statusMessage = "Starting checkout...";
        refreshStartButton();
        fetchExecutor.execute(() -> {
            StartOutcome outcome = createSession(client, itemIds);
            renderThreadExecutor.execute(() -> applyStart(myGeneration, outcome));
        });
    }

    /**
     * What a Start Checkout press led to. {@code created} with no {@code
     * sessionDetail} means the vault took the items out but the session could
     * not be read back.
     */
    private record StartOutcome(
        boolean created, VaultApiClient.SessionResponse sessionDetail, String statusMessage
    ) {}

    private static StartOutcome createSession(VaultApiClient client, List<String> itemIds) {
        VaultApiClient.SessionResponse created;
        try {
            created = client.createSession(GAME_ID, itemIds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new StartOutcome(false, null, "Failed to start checkout (interrupted).");
        } catch (Exception e) {
            return new StartOutcome(false, null, "Failed to start checkout: " + e.getMessage());
        }

        // Gson hands back null for an empty body and leaves any absent field
        // null, so the id is not assumed present just because the call returned.
        if (created == null || created.id() == null || created.id().isEmpty()) {
            return new StartOutcome(true, null,
                "Checkout started, but the vault returned no session id — reopen this tab to claim it.");
        }
        Outcome detail = fetchSessionDetailOutcome(client, created.id());
        if (!detail.claimable()) {
            return new StartOutcome(true, null,
                detail.statusMessage() + " Checkout started — reopen this tab to claim it.");
        }
        return new StartOutcome(true, detail.sessionDetail(), detail.statusMessage());
    }

    /**
     * Runs on the render thread. A failed create leaves the selection and the
     * button as they were, so pressing again is the retry. A create that
     * worked locks the button whether or not the session could be read back:
     * the items are checked out either way.
     *
     * <p>A result for a tab that has been rebuilt since the press is dropped.
     * The rebuild's own lookup is queued behind the create on the same
     * executor, so it finds the session if there is one.
     */
    private void applyStart(int myGeneration, StartOutcome outcome) {
        startInFlight = false;
        if (myGeneration != buildGeneration) {
            return;
        }
        statusMessage = outcome.statusMessage();
        checkoutStarted = outcome.created();
        refreshStartButton();
        if (outcome.sessionDetail() == null) {
            return;
        }
        sessionDetail = outcome.sessionDetail();
        showingSelection = false;
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            clearSelectionWidgets(currentScreen);
            capacity = currentScreen.chest().cells();
            buildSessionSlots(currentScreen);
            addClaimButton(currentScreen);
        }
    }

    /**
     * Takes the selection UI off the screen and forgets it, leaving the tab in
     * the same shape a {@link #build} that found an active session would have
     * left it. Only called after a create the vault accepted, so there is no
     * selection left worth preserving.
     */
    private void clearSelectionWidgets(VaultScreen screen) {
        removeSlots(screen);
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
        capacity = 0;
        scrollOffset = 0;
    }

    // ------------------------------------------------------------------
    // Layout arithmetic, split out so CheckoutTabTest can check the placement
    // without a live screen — the collisions that matter here (the tab bar
    // above, the first row below, the scrollbar gutter to the right on the
    // narrowest window) are only visible while playing.
    // ------------------------------------------------------------------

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

        String sessionId = sessionDetail != null ? sessionDetail.id() : null;
        dispatchClaim(items, enchantmentRegistry, screen.linkManager().useNamespacedCommands(),
            screen.client(),
            claimFirst(screen.client(), sessionId, button, () -> InventoryScanner.isLivingPlayer(player),
                productionClaimDispatcher(player)),
            button);
    }

    /**
     * The dispatches that are certain to fit, allocated in order. {@code /give}
     * drops whatever does not fit on the ground, where the read-back cannot see
     * it and the vault would have to Lock the row. So a row is sent only if all
     * of it fits, and free slots and part-filled stacks are used up row by row.
     * Rows that share a spec stack with each other. The one exception is a row
     * too big for even an empty inventory, which is split.
     */
    static List<GiveDispatch> thatFit(List<GiveDispatch> dispatches, ClaimDispatcher inventory) {
        int freeSlots = inventory.emptySlots();
        Map<ItemSpec, Long> stackRoom = new HashMap<>();
        List<GiveDispatch> fitting = new ArrayList<>();
        for (GiveDispatch row : dispatches) {
            long room = stackRoom.computeIfAbsent(row.spec(), spec -> inventory.mergeRoom(row));
            GiveDispatch dispatch = row;
            // A row bigger than an empty inventory could never be claimed whole,
            // so it alone is split: give what fits and leave the rest stored.
            if (row.count() > (long) Inventory.INVENTORY_SIZE * row.maxStackSize()) {
                long part = Math.min(row.count(), room + (long) freeSlots * row.maxStackSize());
                if (part <= 0) {
                    continue;
                }
                dispatch = row.giving(part);
            }
            long overflow = Math.max(0, dispatch.count() - room);
            long slotsNeeded = (overflow + dispatch.maxStackSize() - 1) / dispatch.maxStackSize();
            if (slotsNeeded > freeSlots) {
                continue;
            }
            freeSlots -= (int) slotsNeeded;
            stackRoom.put(dispatch.spec(), room + slotsNeeded * dispatch.maxStackSize() - dispatch.count());
            fitting.add(dispatch);
        }
        return fitting;
    }

    /** Empty main-inventory slots, the only ones {@code /give} opens a new stack in. */
    private static int emptySlots(Inventory inventory) {
        int empty = 0;
        for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
            if (inventory.getItem(i).isEmpty()) {
                empty++;
            }
        }
        return empty;
    }

    /**
     * Room in stacks already held that {@code dispatch} is certain to merge into:
     * only for a plain item, and only stacks with exactly its default components.
     */
    private static long mergeRoom(Inventory inventory, GiveDispatch dispatch) {
        ItemSpec spec = dispatch.spec();
        if (dispatch.maxStackSize() <= 1 || spec.expectedDamage() != 0 || !spec.enchantmentLevels().isEmpty()) {
            return 0;
        }
        ItemStack plain = referenceStack(spec.nativeItemId());
        if (plain.isEmpty()) {
            return 0;
        }
        long room = 0;
        for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
            ItemStack held = inventory.getItem(i);
            if (!held.isEmpty() && ItemStack.isSameItemSameComponents(held, plain)) {
                room += Math.max(0, dispatch.maxStackSize() - held.getCount());
            }
        }
        return room;
    }

    /** One default stack of an item, or {@link ItemStack#EMPTY} if this game does not have it. */
    private static ItemStack referenceStack(String nativeItemId) {
        Identifier itemId = nativeItemId == null ? null : Identifier.tryParse(nativeItemId);
        if (itemId == null) {
            return ItemStack.EMPTY;
        }
        Optional<Holder.Reference<Item>> itemHolder = BuiltInRegistries.ITEM.get(itemId);
        return itemHolder.isEmpty() ? ItemStack.EMPTY : new ItemStack(itemHolder.get(), 1);
    }

    /**
     * One claimed session item's {@code give} command, bundled with the
     * matching data {@link #finishClaim} needs to decide whether it actually
     * landed. {@code spec} and {@code count} are computed alongside {@code
     * command} — from the exact same resolved item and the exact same {@link
     * #giveCount} — rather than re-derived later, so there is only ever one
     * place that decides "what does this row's give actually put in the
     * world."
     */
    record GiveDispatch(
        VaultApiClient.SessionItem sessionItem, String command, ItemSpec spec, long count, int maxStackSize,
        long remainder
    ) {
        GiveDispatch(
            VaultApiClient.SessionItem sessionItem, String command, ItemSpec spec, long count, int maxStackSize
        ) {
            this(sessionItem, command, spec, count, maxStackSize, 0L);
        }

        /** The same give for only {@code part} of the row; the rest is its {@code remainder}. */
        GiveDispatch giving(long part) {
            // The count is the command's last argument.
            String shortened = command.substring(0, command.lastIndexOf(' ') + 1) + part;
            return new GiveDispatch(
                sessionItem, shortened, spec, part, maxStackSize, remainder + count - part);
        }
    }

    /**
     * A claimed item's full, physical specification — native id plus the
     * exact absolute damage taken and the exact enchantment levels — used to
     * confirm a {@code give} landed. See {@link #dispatchClaim}'s javadoc,
     * "The matching/correlation strategy," for the full reasoning behind
     * matching on this rather than native id alone.
     *
     * <p>{@code expectedDamage} is always {@code 0} for a non-damageable item
     * (durability never applies) and, for a damageable item, is the same
     * "damage taken" integer {@link #damageOverride} computes — {@code 0}
     * when the session carried no {@code durabilityFraction} at all, since
     * that is exactly what an omitted {@code minecraft:damage} override
     * leaves a freshly-given stack holding. Not a separate {@code damageable}
     * flag plus a nullable amount: whether an item is damageable is entirely
     * a property of {@code nativeItemId} (every stack of the same item id
     * agrees), so it can never by itself distinguish two specs that already
     * differ, or fail to distinguish two that are genuinely the same.
     *
     * <p>{@code enchantmentLevels} is a plain {@code id -> level} map, not a
     * formatted SNBT string: two maps compare equal regardless of iteration
     * order, which a live {@link ItemStack}'s {@link ItemEnchantments} makes
     * no promise about, while a formatted string built from the vault's own
     * (arbitrary) tag order could accidentally disagree with a formatted
     * string built from the live stack's own (unrelated) internal order even
     * when the two specs are the same set of enchantments — a false
     * negative. Record equality on a {@code Map} field is exactly {@link
     * Map#equals}, which is defined to be order-independent, so this record
     * is safe to use as a {@code HashMap} key without that risk.
     */
    record ItemSpec(String nativeItemId, int expectedDamage, Map<String, Integer> enchantmentLevels) {}

    /**
     * Confirms a claim's {@code give} commands actually landed, abstracted
     * behind one seam so {@code CheckoutTabTest} can drive {@link
     * #dispatchClaim} without a live {@link LocalPlayer} — the same shape
     * {@code ImportTab.ConfirmingRemover} takes for a single slot's removal,
     * except this bundles <em>every</em> row's {@code give} plus one
     * aggregate confirmation pass behind a single call, since confirming a
     * {@code give} landed is inherently an inventory-wide question (see
     * {@link #dispatchClaim}'s javadoc) rather than a per-row one.
     *
     * <p>{@link #productionClaimDispatcher} is the one production
     * implementation: it snapshots the inventory, sends every {@code
     * dispatches} command, schedules {@link #confirmClaim}, and saves
     * the world once that reports. A test's fake can instead record what it was asked to
     * send and answer {@code onConfirmedDeltas} synchronously (the ordinary
     * case) or hold it open (the race case) — see {@code
     * CheckoutTabTest}'s {@code HoldingClaimDispatcher}.
     */
    interface ClaimDispatcher {
        /**
         * @param onConfirmedDeltas reports, per unique {@link ItemSpec} among
         *                          {@code dispatches}, how many units of that
         *                          spec are confirmed to have actually landed
         *                          in the inventory since the gives were
         *                          sent — always in {@code [0, expected
         *                          total for that spec]}, never more (a
         *                          production implementation clamps; see
         *                          {@link #confirmClaim}). Called exactly
         *                          once per {@link #dispatchAndConfirm} call.
         */
        void dispatchAndConfirm(List<GiveDispatch> dispatches, Consumer<Map<ItemSpec, Long>> onConfirmedDeltas);

        /** Empty main-inventory slots right now. The default is for tests with no inventory to fill. */
        default int emptySlots() {
            return Integer.MAX_VALUE;
        }

        /** Room for {@code dispatch} in stacks the player already holds. */
        default long mergeRoom(GiveDispatch dispatch) {
            return 0;
        }
    }

    /**
     * Issue #83's testable core of {@link #claim}: builds one {@link
     * GiveDispatch} per resolvable session item, hands the whole batch to
     * {@code dispatcher}, and — once it reports back which specs actually
     * landed — finishes the claim via {@link #finishClaim}. Package-private,
     * taking {@code client}/{@code dispatcher} explicitly rather than
     * reading them off {@link #screen}, so {@code CheckoutTabTest} can drive
     * it against a fake vault and a fake dispatcher — same seam {@link
     * #startCheckout} already takes {@code client} for.
     *
     * <h2>Why {@code claim} needed a real in-flight guard for the first time</h2>
     *
     * <p>See {@link #claimRunInFlight}'s own javadoc for the full race
     * reasoning. This method is where that guard is actually checked and
     * set: {@code claimRunInFlight} is checked first and, once there is
     * something that fits to give, set to {@code true} — together with
     * disabling {@code button} — <em>before</em> a single {@code give} is
     * sent. All of that is one synchronous render-thread step. A second call
     * while a run is still pending is refused outright: nothing is sent, nothing about the pending run is
     * touched, and {@code button} (which, being a fresh widget from a
     * rebuild — see {@link #addClaimButton} — is a different instance than
     * the one the pending run is holding) is left exactly as {@link
     * #addClaimButton} built it, mirroring {@code ShopTab}'s own "the button
     * that lost the race is untouched" convention for an analogous refusal.
     *
     * <h2>Why a full screen close/reopen needed a second, cross-instance guard (issue #83 follow-up)</h2>
     *
     * <p>{@code claimRunInFlight} alone only stops a second call on <em>this
     * instance</em>. A full screen close/reopen hands the player a genuinely
     * different {@code CheckoutTab} instance whose {@code claimRunInFlight}
     * starts {@code false} — see the class javadoc's "close/reopen" section.
     * This method also checks {@link PendingReconcileTracker#isClaimInFlight},
     * keyed by this session's id (captured once, at the top of this method,
     * into {@code sessionId} — not re-read later, so a rebuild that nulls out
     * {@link #sessionDetail} mid-run — see {@link #discard} — cannot make the
     * eventual {@link #finishClaim} clear the wrong session's marker or none
     * at all), alongside {@code claimRunInFlight}, and marks it via {@link
     * PendingReconcileTracker#markClaimInFlight} at the exact same instant
     * {@code claimRunInFlight} itself is set — before a single {@code give}
     * is sent, so the marker exists for the entire window a fresh instance
     * could otherwise race into. This is exactly the same "not reachable via
     * a click, here as enforcement anyway" defense-in-depth {@code
     * claimRunInFlight}'s own check already applies to the same-instance
     * case: {@link #addClaimButton} never offers an enabled button while
     * either guard is set, but this method's own check is what makes that an
     * enforced invariant rather than a hope, for a fresh instance exactly as
     * much as for this one. A {@code null} {@code sessionId} (unreachable in
     * production — see {@link #claim}, which never reaches this method with
     * an empty {@code items} list, and {@code sessionDetail} is what {@code
     * items} is derived from) degrades this check to a no-op, leaving {@code
     * claimRunInFlight} as the sole guard, exactly today's behavior.
     *
     * <h2>The matching/correlation strategy</h2>
     *
     * <p>{@code /give} does not target a slot — Minecraft decides where the
     * item lands (an existing compatible stack, or any empty slot, or the
     * ground if none fit) — so confirming "did my claimed item arrive" is an
     * inventory-<em>wide</em> question, not a single-slot read-back the way
     * {@code InventoryScanner.confirmSlotState} answers for Import/Sell's
     * removals. Two claimed rows can also share a native item id while being
     * physically distinct (different durability or enchantments) — matching
     * on native id alone could confirm the wrong row, or double-confirm a
     * row that never landed because a <em>different</em>, coincidentally
     * similar item did.
     *
     * <p>The fix: group the batch's {@link GiveDispatch}es by {@link
     * ItemSpec} — native id plus exact absolute damage taken plus exact
     * enchantment levels, the same full specification {@link
     * #buildGiveCommand} already builds into the command's bracketed
     * component overrides — rather than by native id. Before any {@code
     * give} is sent, {@link #productionClaimDispatcher} snapshots the
     * player's current inventory, once, as a count per {@link ItemSpec}
     * (the <em>baseline</em>) — this is what lets the read-back tell "a
     * claimed item arrived" apart from "the player already had one just like
     * it," which a raw post-give count could not. After the read-back delay,
     * the same per-spec count is taken again and the (baseline-subtracted,
     * floored at zero) <em>delta</em> is compared against each spec's
     * expected total — the sum of {@link #giveCount} across every dispatch
     * that resolved to that spec.
     *
     * <p>Two rows that resolve to the <em>same</em> {@link ItemSpec} really
     * are fungible — once given, nothing distinguishes "row A's copy" from
     * "row B's copy" in the inventory — so this deliberately does not try
     * to. It is the spec's cumulative expected total that is compared
     * against the spec's cumulative confirmed delta; {@link #finishClaim}
     * then walks that spec's dispatches in the order they were sent and
     * greedily allocates the confirmed delta to them one at a time (a row is
     * confirmed only if the <em>remaining</em> delta at its turn covers its
     * own count in full, never a fraction of it). A confirmed row reports
     * {@code quantity: 0}, or what was left unsent if the row was split; any
     * other row that was sent reports {@code unconfirmed}. Two rows that share a native id but differ in
     * durability or enchantments resolve to two <em>different</em> {@link
     * ItemSpec}s and are never pooled together — each is confirmed strictly
     * against its own spec's own delta, so a full inventory dropping one
     * enchanted sword on the ground can never be masked by (or mistakenly
     * blamed on) a different enchanted sword's copy successfully landing.
     *
     * <p>A spec's delta is clamped to at most that spec's own expected total
     * (see {@link #confirmClaim}) — without the clamp, a player picking up
     * an unrelated matching item during the confirmation window (or, in a
     * test, a fake reporting a generous delta) could inflate a spec's count
     * past what was actually claimed and report more rows Consumed than
     * were ever sent.
     */
    void dispatchClaim(
        List<VaultApiClient.SessionItem> items,
        Registry<Enchantment> enchantmentRegistry,
        boolean useNamespacedCommands,
        VaultApiClient client,
        ClaimDispatcher dispatcher,
        Button button
    ) {
        if (ServerGateway.active()) {
            statusMessage = ServerGateway.USE_SERVER;
            return;
        }
        // Captured once, here, rather than re-read from sessionDetail later
        // (e.g. inside finishClaim) — see this method's javadoc for why a
        // stable snapshot matters even though sessionDetail is not expected
        // to change mid-run in the ordinary case.
        String sessionId = sessionDetail != null ? sessionDetail.id() : null;
        if (claimRunInFlight || PendingReconcileTracker.INSTANCE.isClaimInFlight(sessionId)) {
            // claimRunInFlight: not reachable via a click on THIS button —
            // addClaimButton builds it inactive whenever claimRunInFlight is
            // already true. isClaimInFlight(sessionId): not reachable via a
            // click on a FRESH instance's button either — addClaimButton
            // substitutes the disabled addClaimInFlightButton instead of an
            // enabled Claim button whenever the tracker already holds this
            // session's marker. But a rebuild's fresh button (same instance)
            // or a fresh instance's own button (close/reopen) both race the
            // check that disables/substitutes them against this run's own
            // completion, so this is enforcement of the invariant, not
            // merely a hope about it, mirroring ImportTab.importSelected's
            // identical guard.
            statusMessage = "A claim is already in progress for this session — please wait for it to finish.";
            return;
        }
        if (PendingReconcileTracker.INSTANCE.pendingClaimedStates(sessionId) != null) {
            // A Claim button drawn before another tab's claim finished.
            button.active = false;
            statusMessage = "These items were already given to you. Reopen this tab to finish closing the session.";
            return;
        }
        String busy = InventoryBusy.running();
        if (busy != null) {
            statusMessage = InventoryBusy.waitMessage(busy);
            return;
        }
        List<GiveDispatch> resolved = new ArrayList<>();
        int skipped = 0;
        List<String> heldBack = new ArrayList<>();
        for (VaultApiClient.SessionItem sessionItem : items) {
            String command = buildGiveCommand(sessionItem, enchantmentRegistry, useNamespacedCommands);
            if (command == null) {
                String unknownEnchantment = sessionItem == null
                    ? null : unknownEnchantment(sessionItem.item(), enchantmentRegistry);
                if (unknownEnchantment != null) {
                    heldBack.add(ItemDisplay.name(sessionItem.item())
                        + " stayed in the vault (this game does not have the enchantment \""
                        + unknownEnchantment + "\").");
                } else {
                    skipped++;
                }
                continue;
            }
            resolved.add(new GiveDispatch(
                sessionItem, command, specOf(sessionItem, enchantmentRegistry), giveCount(sessionItem.item()),
                referenceStack(sessionItem.nativeItemId()).getMaxStackSize()));
        }
        List<GiveDispatch> dispatches = thatFit(resolved, dispatcher);
        if (dispatches.isEmpty() && !resolved.isEmpty()) {
            statusMessage = "None of these items fit in your inventory, so nothing was claimed. Free some slots "
                + "and try again.";
            return;
        }

        // Marked before the dispatcher runs, so before any give can be sent.
        if (!PendingReconcileTracker.INSTANCE.markClaimInFlight(sessionId)) {
            PendingReconcileTracker.INSTANCE.clearClaimInFlight(sessionId);
            statusMessage = "This game could not save a record of the claim, so nothing was claimed. Check that "
                + "the disk is not full.";
            return;
        }
        claimRunInFlight = true;
        claimRunningInAnyTab = true;
        button.active = false;
        button.setMessage(Component.literal("Claiming..."));

        int totalItems = items.size();
        int skippedFinal = skipped;
        int noRoom = resolved.size() - dispatches.size();
        dispatcher.dispatchAndConfirm(dispatches, confirmedDeltas ->
            finishClaim(dispatches, confirmedDeltas, totalItems, skippedFinal, heldBack, noRoom, client, button, sessionId));
    }

    /**
     * Claims the session in the vault before the first {@code give} is sent. The
     * vault accepts one claim id per session, so a second game window cannot give
     * the same items. Claiming also counts as a heartbeat (issue #119): a crash
     * after it leaves the items Locked instead of returning them to Stored while
     * the player holds them.
     *
     * <p>Unless the vault accepts, nothing is sent and the claim is released. A
     * 404 means the session is no longer Active or the vault has no claim route.
     *
     * <p>Runs as a wrapper around the real dispatcher, so it is covered by the
     * in-flight guard {@link #dispatchClaim} has already set.
     */
    ClaimDispatcher claimFirst(
        VaultApiClient client,
        String sessionId,
        Button button,
        BooleanSupplier playerStillHere,
        ClaimDispatcher delegate
    ) {
        return new ClaimDispatcher() {
            @Override
            public int emptySlots() {
                return delegate.emptySlots();
            }

            @Override
            public long mergeRoom(GiveDispatch dispatch) {
                return delegate.mergeRoom(dispatch);
            }

            @Override
            public void dispatchAndConfirm(
                List<GiveDispatch> dispatches, Consumer<Map<ItemSpec, Long>> onConfirmedDeltas
            ) {
                claimThenDispatch(
                    client, sessionId, button, playerStillHere, delegate, dispatches, onConfirmedDeltas);
            }
        };
    }

    private void claimThenDispatch(
        VaultApiClient client,
        String sessionId,
        Button button,
        BooleanSupplier playerStillHere,
        ClaimDispatcher delegate,
        List<GiveDispatch> dispatches,
        Consumer<Map<ItemSpec, Long>> onConfirmedDeltas
    ) {
        statusMessage = "Contacting the vault...";
        fetchExecutor.execute(() -> {
            // Success is its own flag, never inferred from a message: a
            // refused connection throws with a null message, and treating
            // that as success would send the gives with no claim.
            boolean accepted = false;
            boolean closed = false;
            boolean claimedElsewhere = false;
            String failure = null;
            try {
                client.claimSession(sessionId, PendingReconcileTracker.INSTANCE.claimIdFor(sessionId));
                accepted = true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failure = "interrupted";
            } catch (VaultApiClient.VaultApiException e) {
                closed = e.statusCode == 404;
                claimedElsewhere = e.statusCode == 409;
                failure = e.getMessage();
            } catch (Exception e) {
                failure = e.toString();
            }

            boolean finalAccepted = accepted;
            boolean finalClosed = closed;
            boolean finalClaimedElsewhere = claimedElsewhere;
            String finalFailure = failure;
            renderThreadExecutor.execute(() -> {
                boolean stillHere = playerStillHere.getAsBoolean();
                if (!finalAccepted) {
                    String message;
                    if (finalClosed) {
                        message = "This checkout session has already closed, or the vault is older than this mod, "
                            + "so nothing was given.";
                    } else if (finalClaimedElsewhere) {
                        message = "Another game window has claimed this checkout session, so nothing was given.";
                    } else {
                        message = "The vault did not accept the claim, so nothing was given: " + finalFailure;
                        // The answer may have been lost after the vault
                        // recorded the claim.
                        PendingReconcileTracker.INSTANCE.markClaimUnresolved(sessionId);
                    }
                    abortClaim(sessionId, button, finalClosed, message);
                } else if (!stillHere) {
                    abortClaim(sessionId, button, false, "You left the world or died, so nothing was given.");
                }
                if (!finalAccepted || !stillHere) {
                    // Nothing was given. If the player is gone, the
                    // disconnect hook skipped this session because the claim
                    // was marked in flight, so return its items now. A
                    // claim that timed out may still have been recorded,
                    // and the sweeper would otherwise Lock them.
                    if (!stillHere && !finalClosed && !finalClaimedElsewhere) {
                        fetchExecutor.execute(() -> releaseUnclaimedSession(client, sessionId));
                    }
                    return;
                }
                if (thatFit(dispatches, delegate).size() < dispatches.size()) {
                    // The inventory filled up during the round trip. The
                    // session is claimed, so leaving it open would Lock its
                    // items. Return them instead.
                    abortClaim(sessionId, button, true, "Your inventory filled up, so nothing was given. The items "
                        + "are going back to your vault, so free some slots and check them out again.");
                    fetchExecutor.execute(() -> releaseUnclaimedSession(client, sessionId));
                    return;
                }
                delegate.dispatchAndConfirm(dispatches, onConfirmedDeltas);
            });
        });
    }

    /** Releases the in-flight guards of a claim that sent no {@code give}. */
    private void abortClaim(String sessionId, Button button, boolean sessionClosed, String message) {
        claimRunInFlight = false;
        claimRunningInAnyTab = false;
        PendingReconcileTracker.INSTANCE.clearClaimInFlight(sessionId);
        button.active = !sessionClosed;
        button.setMessage(Component.literal(sessionClosed ? "Session closed" : "Claim"));
        statusMessage = message;
    }

    private static void releaseUnclaimedSession(VaultApiClient client, String sessionId) {
        try {
            client.reconcile(sessionId, List.of(), PendingReconcileTracker.INSTANCE.claimIdFor(sessionId));
            PendingReconcileTracker.INSTANCE.clear(sessionId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            PendingReconcileTracker.INSTANCE.markClaimUnresolved(sessionId);
            MmoCpgMod.LOGGER.warn("could not return the unclaimed checkout session {}", sessionId, e);
        }
    }

    /**
     * The one production {@link ClaimDispatcher}: sends every dispatch's
     * command through the live {@code player}, schedules {@link #confirmClaim},
     * and saves the world once that reports. Built fresh per {@link #claim} call (closes over
     * {@code player}) rather than held as a field, the same "no state to
     * leak between calls" reasoning a plain lambda already gets elsewhere in
     * this class.
     */
    private ClaimDispatcher productionClaimDispatcher(LocalPlayer player) {
        return new ClaimDispatcher() {
            @Override
            public int emptySlots() {
                return CheckoutTab.emptySlots(player.getInventory());
            }

            @Override
            public long mergeRoom(GiveDispatch dispatch) {
                return CheckoutTab.mergeRoom(player.getInventory(), dispatch);
            }

            @Override
            public void dispatchAndConfirm(
                List<GiveDispatch> dispatches, Consumer<Map<ItemSpec, Long>> onConfirmedDeltas
            ) {
                // The baseline snapshot -- taken before a single give is sent --
                // is what lets the eventual read-back tell "a claimed item
                // arrived" apart from "the player already had one just like it."
                Map<ItemSpec, Long> baseline = countBySpec(player.getInventory());
                for (GiveDispatch dispatch : dispatches) {
                    player.connection.sendCommand(dispatch.command());
                }
                // Forces the world to disk before the vault is ever told anything
                // is Consumed — see requestWorldSave's javadoc for why this
                // specific ordering, and for the honest limits of what it does
                // and doesn't fix. Unchanged in spirit from the pre-#83 claim():
                // still runs immediately after every give is sent and before the
                // vault hears anything, just now also before the (new)
                // confirmation wait rather than immediately before closeSession —
                // harmless, since nothing between here and closeSession touches
                // disk.
                Map<ItemSpec, Long> expectedTotals = totalsBySpec(dispatches);
                // The save waits for the read-back: straight after the sends it
                // could run before the server had applied them, and save a
                // world without the items.
                confirmClaim(() -> countBySpec(player.getInventory()), baseline, expectedTotals,
                    confirmScheduler, renderThreadExecutor, deltas -> {
                        if (!dispatches.isEmpty()) {
                            requestWorldSave();
                        }
                        onConfirmedDeltas.accept(deltas);
                    });
            }
        };
    }

    /**
     * Finishes a claim once {@link ClaimDispatcher#dispatchAndConfirm} has
     * reported which specs actually landed: allocates the confirmed delta to
     * individual dispatches (see {@link #dispatchClaim}'s "matching/
     * correlation strategy" section), builds {@code claimedStates} from
     * confirmed dispatches only, closes the session, updates {@link
     * PendingReconcileTracker}, and — last, unconditionally — clears both
     * {@link #claimRunInFlight} and {@link
     * PendingReconcileTracker#clearClaimInFlight}. Apart from {@link
     * #abortClaim}, for a claim that sent no give, this is the only place
     * that clears either. The closing call runs on {@link #fetchExecutor}, and the
     * guards are released only once it has answered: until then the operation
     * this run represents (every give sent, the confirmation settled, {@link
     * #closeSession} attempted) is not finished.
     *
     * <p>{@code sessionId} is the value {@link #dispatchClaim} captured at
     * the top of its own run — <em>not</em> re-read from {@link
     * #sessionDetail} here — so the exact marker this run set gets cleared
     * even if {@link #sessionDetail} has since changed or gone {@code null}
     * on this instance (e.g. {@link #discard}, from a tab switch away to a
     * different tab entirely, while this run was still pending).
     *
     * <p><b>B4:</b> every read below that governs {@link
     * PendingReconcileTracker}'s bookkeeping — {@link #closeSession}'s own
     * guard, and the {@code sent > 0 && ...} guard around {@link
     * PendingReconcileTracker#clear}/{@link PendingReconcileTracker#recordFailure}
     * — now uses this same captured {@code sessionId} too, not {@link
     * #sessionDetail}. Before this fix only {@link
     * PendingReconcileTracker#clearClaimInFlight} (the very last call in this
     * method) actually used the captured id despite this javadoc's own
     * paragraph above claiming otherwise; the two calls that are the actual
     * anti-duplication guard here re-read the live, possibly-since-nulled
     * {@link #sessionDetail} field instead. A tab-switch-triggered {@link
     * #refreshSession} failure landing while this run was still waiting on
     * its own confirmation (see {@link #applyOutcome}, which nulls {@link
     * #sessionDetail} on any {@link #fetchOutcome} failure) made {@link
     * #closeSession} return {@code false} without even attempting a
     * reconcile, and then made the {@code recordFailure} guard false too —
     * so a claim whose {@code give}s had already landed left the session
     * {@code Active}, the tracker completely empty, and no warning shown
     * (since {@link #closeSession} never got far enough to append one)
     * before {@link PendingReconcileTracker#clearClaimInFlight} unconditionally
     * removed the one marker that had been protecting it. Threading the
     * captured {@code sessionId} through both calls closes that gap: {@link
     * #sessionDetail} going {@code null} mid-run can no longer make this
     * method's own reconcile/failure-recording silently no-op.
     */
    private void finishClaim(
        List<GiveDispatch> dispatches,
        Map<ItemSpec, Long> confirmedDeltas,
        int totalItems,
        int skipped,
        List<String> heldBack,
        int noRoom,
        VaultApiClient client,
        Button button,
        String sessionId
    ) {
        // Greedy, send-order allocation within each spec: a dispatch is
        // confirmed only if the spec's still-remaining confirmed delta
        // covers its own giveCount in full, in which case that much is
        // deducted before moving to the next dispatch (of any spec). Two
        // rows sharing a spec are interchangeable, so which one "gets" a
        // partial shortfall is arbitrary — send order is simply a
        // deterministic, easy-to-reason-about choice, not a meaningful one.
        Map<ItemSpec, Long> remaining = new HashMap<>(confirmedDeltas);
        List<VaultApiClient.LiveItemState> claimedStates = new ArrayList<>();
        int confirmedCount = 0;
        for (GiveDispatch dispatch : dispatches) {
            long remainingForSpec = remaining.getOrDefault(dispatch.spec(), 0L);
            if (remainingForSpec < dispatch.count()) {
                // Sent but never seen: the server may still apply it, or the
                // player died or left before it could be read. Returning the row
                // to Stored could duplicate it, so it is reported unconfirmed
                // and the vault Locks it. remainingForSpec is left as-is: a
                // later dispatch in the same spec with a smaller count may
                // still fit even though this one didn't.
                VaultApiClient.SessionItem unseen = dispatch.sessionItem();
                if (unseen.item() != null && unseen.item().id() != null) {
                    claimedStates.add(VaultApiClient.LiveItemState.unconfirmedItem(unseen.item().id()));
                }
                continue;
            }
            remaining.put(dispatch.spec(), remainingForSpec - dispatch.count());
            confirmedCount++;
            // The reported state is keyed by the *canonical* item id, not the
            // native one. A row with no canonical id cannot be reported at all,
            // so it is simply left out and the vault returns it to Stored — the
            // only available outcome, and unreachable in practice since the Go
            // handler always writes an id.
            VaultApiClient.SessionItem sessionItem = dispatch.sessionItem();
            if (sessionItem.item() != null && sessionItem.item().id() != null) {
                claimedStates.add(new VaultApiClient.LiveItemState(
                    sessionItem.item().id(), null, dispatch.remainder()));
            }
        }

        int sent = dispatches.size();
        int notConfirmed = sent - confirmedCount;
        StringBuilder status = new StringBuilder()
            .append("Sent claim command for ").append(sent)
            .append(" of ").append(totalItems).append(" item(s) — ")
            .append(confirmedCount).append(" confirmed in your inventory.");
        if (notConfirmed > 0) {
            // Distinct from the "skipped" wording below on purpose (issue #83):
            // a skip never sent anything, while this is a give that was sent
            // but never showed up — a full inventory (the give drops a real,
            // magnetized ItemEntity on the ground instead — see
            // sdd/command-confirmation-research.md section 2) or a permission
            // gap that changed mid-command are the two live examples, and the
            // player deserves to know this is not the same as "unknown item."
            status.append(' ').append(notConfirmed)
                .append(" sent but could not be confirmed in your inventory, so they are Locked in the vault. "
                    + "Check your inventory and the ground, then ask the vault admin to return or discard them.");
        }
        boolean split = dispatches.stream().anyMatch(dispatch -> dispatch.remainder() > 0);
        if (split) {
            status.append(" A stack too big to carry was split; the rest stayed in the vault.");
        }
        if (noRoom > 0) {
            status.append(' ').append(noRoom)
                .append(" did not fit in your inventory and stayed in the vault.");
        }
        if (skipped > 0) {
            // Silent skips would look like the vault lost the item, so name them.
            status.append(' ').append(skipped)
                .append(" skipped (unknown item id — this game may not have that item).");
        }
        for (String note : heldBack) {
            status.append(' ').append(note);
        }

        // Always attempt to close the session, even when sent == 0 (every item was
        // skipped, or every send failed to confirm): an all-skipped/all-unconfirmed
        // claim still leaves the session Active with the same sweeper-Locks-everything
        // exposure as a normal claim would, and an empty claimedStates list is not a
        // no-op here — the vault's Reconcile handler treats "reported nothing" as
        // "return everything in the session to Stored, then close it," which is
        // exactly the right outcome when nothing was actually confirmed for the player.
        //
        // Issue #60: while the session is open with items already given out, a
        // rebuild must not offer a Claim button that would give them again.
        // What was given goes on record before the vault is called, not after
        // it fails, because the call runs in the background and the game can
        // be closed or disconnected while it is under way. Recorded only when
        // sent > 0: with nothing sent there is nothing a re-claim could
        // duplicate.
        boolean recorded = sent > 0 && sessionId != null;
        if (recorded) {
            PendingReconcileTracker.INSTANCE.recordFailure(sessionId, claimedStates);
        }
        button.active = false;
        button.setMessage(Component.literal(CLOSING_LABEL));
        statusMessage = status + " Closing the vault session...";

        // B4: sessionId is the value dispatchClaim captured, never re-read from
        // sessionDetail, which a tab switch can null while this run is pending.
        fetchExecutor.execute(() -> {
            boolean closed = closeSession(client, sessionId, claimedStates, status).success();
            if (closed && recorded) {
                PendingReconcileTracker.INSTANCE.clear(sessionId);
            } else if (!closed && !recorded) {
                // Nothing was given, but the session is still claimed.
                PendingReconcileTracker.INSTANCE.markClaimUnresolved(sessionId);
            }
            renderThreadExecutor.execute(() -> {
                button.setMessage(Component.literal(closed ? "Claimed — vault session closed" : "Claim sent"));
                statusMessage = status.toString();
                // The run — every give sent, the confirmation settled,
                // closeSession attempted — has genuinely finished. Both guards
                // are released here and not before, so nothing else moves
                // items while the session is still being closed.
                claimRunInFlight = false;
                claimRunningInAnyTab = false;
                PendingReconcileTracker.INSTANCE.clearClaimInFlight(sessionId);
            });
        });
    }

    /**
     * Issue #83's aggregate read-back confirmation: repeatedly re-snapshots
     * the inventory (via {@code currentCounts}) until every spec in {@code
     * expectedTotals} has a confirmed delta covering its own total, or
     * {@link #CONFIRM_MAX_ATTEMPTS} is exhausted, and reports the (per-spec,
     * clamped) outcome to {@code onResult} exactly once. Mirrors {@code
     * InventoryScanner.confirmSlotState}'s retry/backoff/marshalling shape
     * exactly (a doubling delay, {@code delayScheduler.schedule} rather than
     * inline recursion so the stack unwinds between attempts, {@code
     * onResult} always invoked from inside {@code renderThreadExecutor}) —
     * but the predicate is new, purpose-built logic: {@code
     * confirmSlotState}'s predicates check one slot against one expected
     * post-state, which is not the right shape for "did any of several
     * possible slots, in aggregate, receive enough of several different
     * items" (see {@link #dispatchClaim}'s "matching/correlation strategy"
     * section).
     */
    private static void confirmClaim(
        Supplier<Map<ItemSpec, Long>> currentCounts,
        Map<ItemSpec, Long> baseline,
        Map<ItemSpec, Long> expectedTotals,
        InventoryScanner.DelayScheduler delayScheduler,
        Executor renderThreadExecutor,
        Consumer<Map<ItemSpec, Long>> onResult
    ) {
        confirmClaim(currentCounts, baseline, expectedTotals, delayScheduler, renderThreadExecutor,
            CONFIRM_INITIAL_DELAY_MS, CONFIRM_MAX_ATTEMPTS, onResult);
    }

    private static void confirmClaim(
        Supplier<Map<ItemSpec, Long>> currentCounts,
        Map<ItemSpec, Long> baseline,
        Map<ItemSpec, Long> expectedTotals,
        InventoryScanner.DelayScheduler delayScheduler,
        Executor renderThreadExecutor,
        long delayMs,
        int attemptsRemaining,
        Consumer<Map<ItemSpec, Long>> onResult
    ) {
        delayScheduler.schedule(() -> renderThreadExecutor.execute(() -> {
            Map<ItemSpec, Long> deltas = clampedDeltas(currentCounts.get(), baseline, expectedTotals);
            if (attemptsRemaining <= 1 || fullyConfirmed(deltas, expectedTotals)) {
                onResult.accept(deltas);
            } else {
                confirmClaim(currentCounts, baseline, expectedTotals, delayScheduler, renderThreadExecutor,
                    delayMs * 2, attemptsRemaining - 1, onResult);
            }
        }), delayMs);
    }

    /**
     * Per spec in {@code expectedTotals}: how much {@code current}'s count
     * has grown over {@code baseline}'s, floored at zero (a player who
     * dropped or used a matching item during the confirmation window must
     * never read as a <em>negative</em> confirmation) and capped at that
     * spec's own expected total (see {@link #dispatchClaim}'s javadoc for
     * why an inflated delta must never be allowed to over-report).
     */
    private static Map<ItemSpec, Long> clampedDeltas(
        Map<ItemSpec, Long> current, Map<ItemSpec, Long> baseline, Map<ItemSpec, Long> expectedTotals
    ) {
        Map<ItemSpec, Long> deltas = new HashMap<>();
        for (Map.Entry<ItemSpec, Long> entry : expectedTotals.entrySet()) {
            long before = baseline.getOrDefault(entry.getKey(), 0L);
            long after = current.getOrDefault(entry.getKey(), 0L);
            long delta = Math.max(0L, after - before);
            deltas.put(entry.getKey(), Math.min(delta, entry.getValue()));
        }
        return deltas;
    }

    /** Whether every spec in {@code expectedTotals} has a fully-covering confirmed delta. */
    private static boolean fullyConfirmed(Map<ItemSpec, Long> deltas, Map<ItemSpec, Long> expectedTotals) {
        for (Map.Entry<ItemSpec, Long> entry : expectedTotals.entrySet()) {
            if (deltas.getOrDefault(entry.getKey(), 0L) < entry.getValue()) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@link ItemSpec} for one claimed session item — the target this
     * item's confirmation is matched against. Resolves the item and computes
     * the absolute damage taken the same way {@link #buildGiveCommand} does
     * (via {@link #damageOverride}'s own logic), and the enchantment levels
     * the same way {@link #enchantmentsOverride} does, but returns
     * structured, order-independent data instead of the SNBT-formatted
     * strings those two build — see {@link ItemSpec}'s own javadoc for why a
     * formatted string is the wrong shape for this comparison. A deliberate
     * sibling of {@link #buildGiveCommand}'s item resolution rather than a
     * call into it, the same "different purpose, same underlying facts"
     * relationship {@code InventoryScanner.itemArgument} already has with
     * this class's own item-argument construction — see that method's
     * javadoc.
     *
     * <p>Only ever called for a {@code sessionItem} {@link #buildGiveCommand}
     * has already resolved successfully for (see {@link #dispatchClaim}'s
     * loop), so the defensive fallbacks below are unreachable in practice —
     * cheap insurance against future divergence, not a path this class's own
     * tests need to hit.
     */
    private static ItemSpec specOf(VaultApiClient.SessionItem sessionItem, Registry<Enchantment> enchantmentRegistry) {
        Identifier itemId = Identifier.tryParse(sessionItem.nativeItemId());
        Optional<Holder.Reference<Item>> itemHolder = itemId == null ? Optional.empty() : BuiltInRegistries.ITEM.get(itemId);
        if (itemHolder.isEmpty()) {
            return new ItemSpec(sessionItem.nativeItemId(), 0, Map.of());
        }
        ItemStack referenceStack = new ItemStack(itemHolder.get(), 1);

        int expectedDamage = 0;
        Double durabilityFraction = sessionItem.durabilityFraction();
        if (durabilityFraction != null && referenceStack.isDamageableItem()) {
            int maxDamage = referenceStack.getMaxDamage();
            if (maxDamage > 0) {
                double fraction = Math.max(0.0, Math.min(1.0, durabilityFraction));
                int damage = maxDamage - (int) Math.round(fraction * maxDamage);
                expectedDamage = Math.max(0, Math.min(maxDamage, damage));
            }
        }
        return new ItemSpec(sessionItem.nativeItemId(), expectedDamage,
            expectedEnchantments(sessionItem.item(), enchantmentRegistry));
    }

    /**
     * The {@code id -> level} map {@link #specOf} needs, parsed from {@code
     * item.tags()} with exactly {@link #enchantmentsOverride}'s drop rules
     * (malformed tag, unresolvable id, out-of-range level) so an entry ends
     * up in this map if and only if it would have ended up in the actual
     * {@code give} command's {@code minecraft:enchantments} override —
     * anything else would make this spec claim to expect an enchantment the
     * command never actually carried, or vice versa.
     */
    private static Map<String, Integer> expectedEnchantments(
        VaultApiClient.CanonicalItem item, Registry<Enchantment> enchantmentRegistry
    ) {
        Map<String, Integer> levels = new HashMap<>();
        if (item == null || item.tags() == null) {
            return levels;
        }
        for (String tag : item.tags()) {
            if (tag == null || !tag.startsWith(ItemDisplay.ENCHANT_TAG_PREFIX)) {
                continue;
            }
            String[] parts = tag.split(":");
            if (parts.length != ItemDisplay.ENCHANT_TAG_PARTS || parts[1].isEmpty()) {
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
            Identifier enchantmentId = Identifier.tryParse("minecraft:" + parts[1]);
            if (enchantmentId == null || enchantmentRegistry.get(enchantmentId).isEmpty()) {
                continue;
            }
            levels.put(enchantmentId.toString(), level);
        }
        return levels;
    }

    /**
     * {@link ItemSpec} for a live inventory stack — the counterpart {@link
     * #countBySpec} matches read-back state against the specs {@link
     * #specOf} built from the session. Reads the stack's actual damage taken
     * ({@code 0} for a non-damageable item, matching {@link ItemSpec}'s own
     * javadoc) and actual enchantments via {@link EnchantmentHelper}, the
     * same call {@code InventoryScanner.toImportItem} already reads a live
     * stack's enchantments with.
     */
    private static ItemSpec specOfLiveStack(ItemStack stack) {
        String nativeItemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        int damage = stack.isDamageableItem() ? stack.getDamageValue() : 0;

        Map<String, Integer> enchantmentLevels = new HashMap<>();
        ItemEnchantments enchantments = EnchantmentHelper.getEnchantmentsForCrafting(stack);
        for (var entry : enchantments.entrySet()) {
            entry.getKey().unwrapKey().ifPresent(key -> enchantmentLevels.put(key.identifier().toString(), entry.getIntValue()));
        }
        return new ItemSpec(nativeItemId, damage, enchantmentLevels);
    }

    /**
     * Scans {@code inventory} once and totals every non-empty stack's count
     * by its {@link ItemSpec} — the single read {@link
     * #productionClaimDispatcher} takes both for the pre-give baseline and
     * for every confirmation attempt afterward.
     */
    private static Map<ItemSpec, Long> countBySpec(Inventory inventory) {
        Map<ItemSpec, Long> counts = new HashMap<>();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            counts.merge(specOfLiveStack(stack), (long) stack.getCount(), Long::sum);
        }
        return counts;
    }

    /** Sums {@code dispatches}' own {@link GiveDispatch#count()} per {@link ItemSpec}. */
    private static Map<ItemSpec, Long> totalsBySpec(List<GiveDispatch> dispatches) {
        Map<ItemSpec, Long> totals = new HashMap<>();
        for (GiveDispatch dispatch : dispatches) {
            totals.merge(dispatch.spec(), dispatch.count(), Long::sum);
        }
        return totals;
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
     * button locks, mirroring {@link #claim}'s own success path. On an
     * ordinary (transient) failure the button is deliberately left active so
     * the player can retry again — there is no fallback to a plain enabled
     * Claim button here, since that would resend the gives and duplicate the
     * items.
     *
     * <p>Should-fix batch C, #106: a plain transient-failure retry loop is no
     * longer the only other outcome. Task 3's Should-fix #4 made the vault's
     * Reconcile handler answer three cases distinctly instead of folding two
     * of them into the same 404 as a genuine failure: 200 (already
     * Reconciled — idempotent replay, handled by the existing success path
     * above), 409 (swept to Abandoned by the vault's own abandon sweeper, with
     * nothing left that this report could settle; while its items are still
     * Locked the vault accepts the report late and answers 200), and 404 (the
     * session record itself no longer exists at all). Both of the latter are permanently terminal: no number of
     * further presses can ever turn either into a success, so this method
     * now clears the pending entry and locks the button on one clear,
     * specific message for each — instead of the old behaviour, which left a
     * raw {@code vault API error 404}/{@code 409} on the status line with an
     * active button inviting the player to press "Retry" forever.
     *
     * <p>Task 14: the vault's 409 turned out to be overloaded — {@code
     * writeSessionStateError} also answers 409 (an item-state {@code
     * sql.ErrNoRows}, session left {@code Active}) for a wholly different,
     * genuinely transient reason unrelated to Abandoned. {@link
     * #closeSession}/{@link CloseSessionResult#isAbandonedConflict} now
     * check the 409's response body to tell the two apart (see {@link
     * VaultApiClient.VaultApiException#isAbandonedSession}), and only a 409 that genuinely matches the
     * Abandoned shape takes the terminal branch below — any other 409 falls
     * through to the same transient bucket as a plain 500, since the session
     * is still Active and a later retry may succeed.
     */
    private void retryReconcile(Button button) {
        retryReconcile(screen.client(), button);
    }

    /**
     * Package-private twin of {@link #retryReconcile(Button)} taking {@code
     * client} explicitly, same reason {@link #closeSession} and {@link
     * #dispatchClaim} do (issue #83) — it lets {@code CheckoutTabTest} pin
     * that {@link PendingReconcileTracker}'s retry-without-resend contract
     * still holds against the new confirmed-only {@code claimedStates} this
     * class now builds, with no live {@link VaultScreen} required.
     */
    void retryReconcile(VaultApiClient client, Button button) {
        if (sessionDetail == null || sessionDetail.id() == null) {
            statusMessage = "No session to retry.";
            return;
        }
        String sessionId = sessionDetail.id();
        List<VaultApiClient.LiveItemState> claimedStates = PendingReconcileTracker.INSTANCE.pendingClaimedStates(sessionId);
        if (claimedStates == null) {
            // Nothing pending anymore — e.g. CheckoutSessionKeeper delivered the
            // report in the background. Reopening the tab re-derives the right
            // view via the ordinary build() flow.
            statusMessage = "Nothing left to retry — reopen this tab.";
            return;
        }

        if (claimRunningInAnyTab) {
            statusMessage = InventoryBusy.waitMessage("a claim");
            return;
        }

        button.active = false;
        button.setMessage(Component.literal(CLOSING_LABEL));
        String opening = "Retrying vault sync for previously claimed items.";
        statusMessage = opening;
        fetchExecutor.execute(() -> {
            StringBuilder status = new StringBuilder(opening);
            CloseSessionResult result = closeSession(client, sessionId, claimedStates, status);
            // Cleared here rather than on the render thread, so it is on disk
            // even if the game closes before the result is shown.
            if (result.success() || result.isAbandoned() || result.isGone()) {
                PendingReconcileTracker.INSTANCE.clear(sessionId);
            }
            renderThreadExecutor.execute(() -> applyRetry(button, result, status));
        });
    }

    /** Runs on the render thread once {@link #retryReconcile}'s call has answered. */
    private void applyRetry(Button button, CloseSessionResult result, StringBuilder status) {
        if (result.success()) {
            button.setMessage(Component.literal("Claimed — vault session closed"));
        } else if (result.isAbandoned()) {
            // #106: the vault gave this session up and will not take the report
            // any more, so no further retry could ever reconcile it. Task 14:
            // told apart from the vault's other, transient 409 by the body.
            button.setMessage(Component.literal("Nothing to retry — already closed"));
            status.setLength(0);
            status.append("The vault already closed this session (abandoned) — there is nothing left to retry. ")
                .append("Keep what you received; ask the vault's admin about anything missing.");
        } else if (result.isGone()) {
            // #106: the session record itself no longer exists.
            button.setMessage(Component.literal("Session no longer exists"));
            status.setLength(0);
            status.append("This session no longer exists in the vault — it cannot be retried.");
        } else {
            // Any other outcome is transient: the pending entry stays and the
            // button comes back, so the player can press it again.
            button.active = true;
            button.setMessage(Component.literal(RETRY_LABEL));
            if (result.isClaimedElsewhere()) {
                // The record stays: it is what keeps a Claim button from being
                // offered for items this player already has.
                status.setLength(0);
                status.append("Another game window has claimed this checkout session, so only that one can close it.");
            }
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
     * <p>Takes {@code client} explicitly rather than reading {@code
     * screen.client()} itself (issue #83) — the same reason {@link
     * #startCheckout} takes a {@link VaultApiClient} parameter instead of
     * reading it off {@link #screen}: it lets {@code CheckoutTabTest} drive
     * the whole claim flow, including this call, against a fake vault with
     * no live {@link VaultScreen}. Both of this method's production callers
     * ({@link #finishClaim}, {@link #retryReconcile}) still resolve the same
     * {@code screen.client()} value at their own call site, so production
     * behaviour is unchanged.
     *
     * <p>Takes {@code sessionId} explicitly too (B4), rather than reading
     * {@link #sessionDetail}'s own id — the same "captured, not re-read"
     * reasoning {@link #dispatchClaim} and {@link #finishClaim} already give
     * for {@code sessionId} itself: {@link #applyOutcome} can null out
     * {@link #sessionDetail} out from under a run still waiting on {@link
     * #finishClaim} (a tab-switch-triggered refresh whose {@code
     * getActiveSession} call fails lands here), and this guard used to read
     * the live, now-{@code null} field instead of the id the run actually
     * dispatched its {@code give}s against — silently skipping the reconcile
     * entirely rather than attempting (and, on failure, recording) it. Both
     * production callers ({@link #finishClaim}, {@link #retryReconcile})
     * pass a {@code sessionId} that is never actually stale in practice
     * ({@code retryReconcile} reads it fresh from {@link #sessionDetail} a
     * few lines before calling this, with no asynchronous gap in between —
     * see its own javadoc), so this parameter changes nothing for either of
     * them; it only stops this method from silently substituting a
     * different, possibly-null value of its own.
     *
     * <p>Returns a {@link CloseSessionResult} rather than a plain {@code
     * boolean} (Should-fix batch C, #106) so {@link #retryReconcile} can tell
     * <em>why</em> the reconcile failed — specifically, the vault's HTTP
     * status code when it answered with a {@link VaultApiClient.VaultApiException}
     * — apart from merely that it did. {@link #finishClaim} only ever reads
     * {@link CloseSessionResult#success()}, exactly as it read the old
     * {@code boolean}, so this change is behaviourally invisible to it.
     *
     * @return whether the session was successfully closed out, plus the
     *     vault's status code on a distinguishable HTTP failure
     */
    private CloseSessionResult closeSession(
        VaultApiClient client, String sessionId, List<VaultApiClient.LiveItemState> claimedStates, StringBuilder status
    ) {
        if (sessionId == null) {
            return CloseSessionResult.failure(null);
        }
        try {
            client.reconcile(sessionId, claimedStates, PendingReconcileTracker.INSTANCE.claimIdFor(sessionId));
            return CloseSessionResult.SUCCESS;
        } catch (InterruptedException e) {
            // Re-assert rather than swallow, matching build() — whatever owns this
            // thread's interruption policy still needs to see it.
            Thread.currentThread().interrupt();
            status.append(" (warning: failed to close vault session — interrupted)");
            return CloseSessionResult.failure(null);
        } catch (VaultApiClient.VaultApiException e) {
            status.append(" (warning: failed to close vault session — ").append(e.getMessage()).append(')');
            // Only the vault's own 404 says the session is gone. One from
            // something in front of it must not drop what was given out.
            Integer vaultStatusCode = e.statusCode == 404 && !isUnknownSessionBody(e.body) ? null : e.statusCode;
            return new CloseSessionResult(false, vaultStatusCode,
                e.isAbandonedSession(),
                e.statusCode == 409 && isClaimedElsewhereBody(e.body));
        } catch (Exception e) {
            status.append(" (warning: failed to close vault session — ").append(e.getMessage()).append(')');
            return CloseSessionResult.failure(null);
        }
    }

    /** The vault's 404 for a session it has no record of; see {@code Reconcile} in {@code sessions.go}. */
    private static boolean isUnknownSessionBody(String body) {
        return body != null && body.strip().equals("session not found");
    }

    /** The vault's third 409: the session was claimed with a different claim id. */
    private static boolean isClaimedElsewhereBody(String body) {
        return body != null && body.contains("claimed by another game client");
    }

    /**
     * {@link #closeSession}'s outcome. {@code vaultStatusCode} is only ever
     * non-null when the vault answered with a distinguishable HTTP error
     * ({@link VaultApiClient.VaultApiException}) — {@code null} covers both
     * success and a transport-level failure (interrupted, timeout,
     * connection reset) that never got a response to distinguish at all.
     *
     * <p>Introduced for Should-fix batch C, #106: before this, {@link
     * #retryReconcile} only ever saw a plain {@code boolean}, indistinguishable
     * from any other failure — including the two the vault's Reconcile
     * handler now answers distinctly (409 Abandoned, 404 genuinely gone; see
     * Task 3 Should-fix #4) — from a genuinely transient one worth pressing
     * "Retry" again for.
     *
     * <p>Task 14 adds {@code isAbandonedConflict}: a 409 is no longer on its
     * own proof of the genuine Abandoned case, since the vault's {@code
     * writeSessionStateError} also answers 409 for an unrelated, non-terminal
     * item-state conflict (see {@link VaultApiClient.VaultApiException#isAbandonedSession}). This is
     * {@code true} only when the 409's body was actually checked and found
     * to match the Abandoned shape — {@code false} for every other outcome,
     * including success, a non-409 failure, and a transport failure with no
     * body to check at all.
     */
    private record CloseSessionResult(
        boolean success, Integer vaultStatusCode, boolean isAbandonedConflict, boolean isClaimedElsewhere
    ) {
        private static final CloseSessionResult SUCCESS = new CloseSessionResult(true, null, false, false);

        /** The vault's sweeper got there first; {@code isAbandonedConflict} is only ever set on a 409. */
        boolean isAbandoned() {
            return isAbandonedConflict;
        }

        boolean isGone() {
            return vaultStatusCode != null && vaultStatusCode == 404;
        }

        private static CloseSessionResult failure(Integer vaultStatusCode) {
            return new CloseSessionResult(false, vaultStatusCode, false, false);
        }
    }

    /**
     * Builds the {@code give} for one session item, or returns {@code null} to skip
     * it when its native id does not resolve to an item this game actually has, or
     * when it carries an enchantment this game does not have. A skipped item is
     * left out of the closing report, so the vault returns it to Stored.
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
        if (unknownEnchantment(sessionItem.item(), enchantmentRegistry) != null) {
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
     * The id of the first enchantment on {@code item} that this game does not
     * have, or {@code null} if it has them all. Giving the item without it would
     * lose the enchantment for good, so {@link #buildGiveCommand} skips the item
     * instead. Malformed tags name no enchantment and do not count.
     */
    static String unknownEnchantment(
        VaultApiClient.CanonicalItem item,
        Registry<Enchantment> enchantmentRegistry
    ) {
        if (item == null || item.tags() == null) {
            return null;
        }
        for (String tag : item.tags()) {
            if (tag == null || !tag.startsWith(ItemDisplay.ENCHANT_TAG_PREFIX)) {
                continue;
            }
            String[] parts = tag.split(":");
            if (parts.length != ItemDisplay.ENCHANT_TAG_PARTS || parts[1].isEmpty()) {
                continue;
            }
            Identifier enchantmentId = Identifier.tryParse("minecraft:" + parts[1]);
            if (enchantmentId == null || enchantmentRegistry.get(enchantmentId).isEmpty()) {
                return parts[1];
            }
        }
        return null;
    }

    /**
     * Renders the item's {@code enchant:<id>:<level>} tags as the component's bare
     * id-to-level map. Malformed tags are skipped individually rather than
     * aborting the item. An enchantment this game does not have never gets this
     * far in a claim: {@link #buildGiveCommand} skips the item first, see
     * {@link #unknownEnchantment}.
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
            // entire give. buildGiveCommand has already skipped such an item, so this
            // only keeps the string built here valid on its own.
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
    public void renderExtra(GuiGraphicsExtractor graphics) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        Chest chest = currentScreen.chest();
        chest.drawEmptySlots(graphics, rowSlots.size());
        if (!loading && showingSelection) {
            chest.drawScrollbar(graphics, scrollOffset, capacity, rows.size(), columns);
            drawFocus(graphics, currentScreen, chest);
        } else if (!rowSlots.isEmpty()) {
            chest.drawScrollbar(graphics, scrollOffset, capacity, sessionItems().size(), columns);
            chest.drawDetail(graphics, currentScreen.font(), null, "Claim gives you everything shown here.");
        }
        chest.drawStatus(graphics, currentScreen.font(), List.of(new Chest.Status(statusMessage, Chest.TEXT)));
    }

    private void drawFocus(GuiGraphicsExtractor graphics, VaultScreen screen, Chest chest) {
        List<CheckoutRow> visible = visibleRows();
        for (int i = 0; i < rowSlots.size() && i < visible.size(); i++) {
            if (rowSlots.get(i).isHovered()) {
                focusId = visible.get(i).item().id();
            }
        }
        for (CheckoutRow row : rows) {
            if (focusId != null && !focusId.equals(row.item().id())) {
                continue;
            }
            VaultApiClient.CanonicalItem item = row.item();
            int y = chest.drawDetail(graphics, screen.font(),
                ItemIcons.of(item.nativeItemId(), item.tags()), ItemDisplay.name(item));
            for (String line : details(row)) {
                int lines = Chest.drawWrapped(graphics, screen.font(), line, chest.detailX() + 4, y,
                    chest.detailWidth() - 8, (chest.gridBottom() - y) / Chest.LINE, Chest.TEXT);
                y += lines * Chest.LINE;
            }
            return;
        }
        chest.drawDetail(graphics, screen.font(), null, "");
    }

}
