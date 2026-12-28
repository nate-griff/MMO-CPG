package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.PendingRequests;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.StackRules;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Buys and sells the vault's allowlisted resources.
 *
 * <p>Every row's Sell/Buy buttons trade at a quantity chosen once for the
 * whole tab, via the small selector above the rows, rather than a per-row
 * quantity field: a {@code EditBox} per row remains more complexity than
 * issue #28 actually asked for — "increments of 16 and 64" reads as a
 * handful of preset quantities, not a free-form amount per listing — and a
 * single shared choice keeps every row's label an honest description of what
 * a click on it does. See the Quantity selector section below for where the
 * field that holds this choice lives and why.
 *
 * <p>Unlike {@link CheckoutTab}, nothing here touches game state. Both handlers
 * are pure HTTP calls against the vault — buying mints a {@code Stored} item that
 * comes back into the world later through the normal checkout/claim flow, and
 * selling debits an item that is already vault-side. So none of the
 * client-authority problems that shape {@code CheckoutTab} and
 * {@code InventoryScanner} apply, and there is no command to send.
 *
 * <h2>Why the render thread no longer waits on any of this tab's vault calls</h2>
 *
 * <p>The Buy/Sell handlers were the first thing here to move off the render
 * thread (issue #41): a trade the vault legitimately <em>rejects</em> (not
 * enough coin to buy, nothing vault-side to sell) is the common case during
 * play, and blocking the render thread for the round trip means the whole
 * game — not just this screen — stops drawing until it returns. A playtester
 * saw ~10s of that per click and read it, correctly, as the game freezing.
 *
 * <p>The listing fetch in {@link #build} stayed synchronous when #41 shipped
 * — "the accepted Phase 1 tradeoff" at the time, alongside {@link
 * MyVaultTab}'s and {@link LinkTab}'s own vault calls, on the theory that it
 * runs once when a tab is opened rather than on a repeatable in-play action.
 * A later live re-test (issue #46's second pass) found that theory did not
 * hold: {@code VaultScreen.switchTo} runs {@code rebuildWidgets()} — and with
 * it, {@link #build} — synchronously from a tab button's own click handler
 * (see its javadoc), so a vault that was merely slow to answer froze the
 * whole game on every single tab open or switch, not just once. {@link
 * #fetchListing} is what {@link #build} now calls instead of fetching the
 * listing inline; see its own javadoc for the mechanics, and the "Why a
 * rebuild mid-fetch cannot corrupt the row buttons" section below for how it
 * avoids the same stale-widget hazard the trade handlers already had to
 * solve. {@link MyVaultTab} needed the identical conversion in the same pass
 * — {@code LinkTab} did not, since it makes no vault call in {@link
 * VaultTab#build} at all.
 *
 * <p>So the HTTP call for a trade runs on {@link #TRADE_EXECUTOR} and the
 * HTTP call for the listing runs on {@link #fetchExecutor} — deliberately
 * different executors; see {@link BuildFetchExecutor}'s javadoc for why —
 * and only the resulting state change is marshalled back with {@code
 * Minecraft.getInstance().execute}, the same shape {@link
 * dev.nategriff.mmocpg.LinkManager} uses for its poll loop. The
 * sell-from-inventory run added by issue #28 needed the trade-handler
 * treatment for the same reason once it turned out to loop the blocking call
 * rather than make it once (issue #41) — see the Selling from inventory
 * section below for the one respect in which that loop's shape differs from
 * a single trade.
 *
 * <h2>Threading and the stale-widget problem</h2>
 *
 * <p>{@code TRADE_EXECUTOR} is {@code static}. {@link #build} re-runs on every
 * tab switch and every screen re-layout, so an executor created per build (or a
 * thread spawned per click) would accumulate; {@link VaultTab} has no teardown
 * hook to shut one down from. One process-wide pool of daemon threads costs
 * nothing when idle — its threads are created lazily, one per trade actually
 * submitted, up to {@link #TRADE_POOL_SIZE} — and never needs shutting down.
 *
 * <p>It is a small <em>fixed-size</em> pool now, not the single thread issue
 * #41 originally gave it. That single thread was a deliberate choice at the
 * time, not an oversight: the reasoning was that a single-threaded executor
 * "makes rapid clicks across several rows queue rather than fan out into
 * concurrent requests at the vault... that queue is bounded [by the 3s
 * connect timeout], and the render thread is not waiting on it either way."
 * Issue #81's live report is what showed that reasoning does not hold: it
 * only accounted for a request that failed to <em>connect</em> within 3s, not
 * one that connected fine and was merely slow to <em>answer</em> — which
 * {@code VaultApiClient}'s separate, much longer 10s request timeout bounds
 * instead. A single slow-but-connected request could occupy the executor's
 * one thread for up to that full 10s, and every <em>other</em> row's trade —
 * despite sharing no mutable state with it (row trades touch only the vault,
 * never game state; see this class's opening paragraphs) — sat queued behind
 * it for the whole window regardless, which read to a player as the entire
 * Shop screen freezing rather than one row being slow.
 *
 * <p>{@link #TRADE_POOL_SIZE} — see its own javadoc for the exact number and
 * why it was chosen — is what fixes this: a handful of independent trades can
 * now genuinely run at once instead of queuing behind whichever one happened
 * to be slow. Widening the pool does not reopen any race a single thread was
 * incidentally preventing, because nothing here was ever relying on the
 * single thread for correctness in the first place, only for bounding how
 * many requests could be outstanding at once: plain Vault-mode row trades
 * ({@link #dispatchTrade}) never touch game state, so two of them running
 * concurrently share no mutable state to race on; the two Inventory-mode sell
 * paths ({@link #dispatchRowSellStack}, {@link #dispatchInventorySellStack})
 * are each already self-serializing by construction — one stack's request
 * outstanding at a time per chain, regardless of the executor's width — and
 * are additionally coarse-locked against <em>each other</em> by {@link
 * #inventorySellInFlight} (see the "One outstanding Inventory-mode sell at a
 * time" section below), which has nothing to do with how many threads back
 * {@code TRADE_EXECUTOR} and is unaffected by widening it; and every actual
 * field mutation still happens only inside a callback marshalled onto {@link
 * #renderThreadExecutor} (see the next paragraph), which in production is
 * always {@code Minecraft.getInstance().execute(...)} — a single-consumer
 * queue regardless of how many background threads post to it, so completions
 * from a wider pool still cannot run concurrently <em>with each other</em>,
 * only their HTTP calls can.
 *
 * <p>Everything the completion callback touches is per-instance and
 * render-thread-only: {@link #statusMessage}, {@link #inFlight} and
 * {@link #tradeButtons} are read and written from {@link #build}, from a button
 * press, from the callback and from {@link #renderExtra} — all four of which run
 * on the render thread. Hence plain fields and plain collections, for the reason
 * {@link ImportTab} spells out for its own status field: there is no
 * cross-thread read to establish a happens-before edge for. The one hand-off
 * that <em>is</em> cross-thread — the captured locals passed to the executor and
 * back — gets its edge from the executors themselves.
 *
 * <p>That leaves the question of what a callback does when it lands after the
 * thing it was started for is gone. Two cases, and they need different answers:
 *
 * <ul>
 *   <li><b>The screen was closed.</b> Harmless by construction, so there is no
 *       generation counter here of the kind {@code LinkManager} needs.
 *       {@code Minecraft.getInstance()} is a singleton that outlives every
 *       screen, so the marshalling call is always valid. The task it posts only
 *       assigns fields on this {@code ShopTab} and flips a {@code Button}'s
 *       {@code active} flag; it calls nothing on {@code VaultScreen}, touches no
 *       Minecraft global, and adds or removes no widget. A {@code ShopTab} is
 *       created in {@code VaultScreen}'s constructor and never shared between
 *       screens, so once the screen is closed neither it nor its buttons are in
 *       any render or input path — the callback writes to objects that are
 *       reachable only from the callback itself and are collected once it
 *       returns. {@code LinkManager} needs {@code generation} precisely because
 *       its background task writes state that <em>is</em> shared and long-lived
 *       ({@code state}, {@code currentToken}, the token file), where a
 *       superseded flow really can clobber a newer one. Nothing here is shared,
 *       so there is nothing to clobber.</li>
 *   <li><b>The screen is still open but the widgets were rebuilt</b> — a tab
 *       switch away and back, or a window resize. This one is real, because the
 *       {@code ShopTab} instance survives while its {@code Button}s do not, and
 *       it is why the callback re-enables through {@link #tradeButtons} rather
 *       than through the button reference it was handed. Re-enabling the
 *       captured button would leave the row's <em>visible</em> button stuck
 *       disabled forever. It is also why {@link #inFlight} deliberately survives
 *       {@code build()}: a rebuild would otherwise hand back a fresh, enabled
 *       button for a row whose request is still running, re-arming exactly the
 *       double-click the disable exists to prevent. Both orderings are safe
 *       because {@code build()} and the callback both run on the render thread
 *       and so cannot interleave — either the rebuild sees the key still in
 *       {@code inFlight} and builds a disabled button that the pending callback
 *       later re-enables through the refreshed map, or the callback already ran
 *       and the rebuild sees a clean set.</li>
 * </ul>
 *
 * <p>There is a third case the original version of this fix missed: the
 * {@code ShopTab} instance itself does not survive a screen close and
 * reopen. {@code VaultScreen}'s constructor builds a fresh tab list every
 * time the vault screen opens (keybind or {@code /vault}), so pressing
 * Escape mid-trade and reopening hands the player a brand-new
 * {@code ShopTab} whose row for that key would otherwise be freshly built
 * and enabled — a click there would dispatch a second, fully independent
 * request for a trade the vault has no idempotency key to deduplicate, i.e.
 * a real double-buy or double-sell. An instance field cannot prevent this,
 * because the request that is still running belongs to an instance that no
 * longer exists as far as the new screen is concerned. {@link #inFlight},
 * {@link #tradeButtons}, {@link #statusMessage} and {@link #statusIsError}
 * are therefore all {@code static} rather than per-instance: since only one
 * {@code VaultScreen} is ever open at a time, "the current row state for
 * this trade key" and "the current status line" are process-wide concepts,
 * not per-{@code ShopTab} ones, and staying static is what lets a request
 * dispatched by one instance still be found and reconciled by whichever
 * instance is live when it completes. This does not change which thread
 * touches them — every read and write is still render-thread-only, exactly
 * as before; only the object that owns the fields changed, not the
 * threading discipline around them.
 *
 * <h2>Why a rebuild mid-fetch cannot corrupt the row buttons</h2>
 *
 * <p>{@link #fetchListing} has a stale-widget problem of its own, distinct
 * from the trade handlers' one above and not solved by the same mechanism.
 * {@link #build} calls {@link #fetchListing} again on every tab switch and
 * screen re-layout, on the <em>same</em> instance — a fresh {@code ShopTab}
 * only appears after the whole screen is closed and reopened, exactly as for
 * the trade handlers. So a player who switches away and back to Shop before
 * an earlier listing fetch has landed leaves two requests outstanding
 * against one instance, and unlike a trade there is a concrete corruption a
 * late arrival could cause: {@link #applyListing} calls {@link #buildRows},
 * which would either apply a listing set the player has already navigated
 * away from, or — worse — add a second set of row buttons on top of
 * whatever the current (later) build already put on screen, since {@link
 * #buildRows}' own removal loop only clears {@link #rowButtons} as of
 * <em>its own</em> call, not as of some other, unrelated call that happens
 * to run later.
 *
 * <p>{@link #buildGeneration} is what rules that out: {@link #fetchListing}
 * bumps it and captures the new value into the background task's closure,
 * and {@link #applyListing} discards its answer if that value no longer
 * matches the field by the time it lands — the same generation-counter shape
 * {@link dev.nategriff.mmocpg.LinkManager} uses for its own poll loop, and
 * for an analogous reason: like a poll task that already has its HTTP
 * response in hand, a fetch here cannot be reliably cancelled once
 * dispatched, so the guard has to be "don't apply a stale answer" rather
 * than "never let a stale request finish".
 *
 * <p>Unlike {@link #inFlight}/{@link #tradeButtons} above, {@link
 * #buildGeneration} does not need to be {@code static} or survive a screen
 * close/reopen. Those are static because a trade has a real side effect a
 * duplicate request could repeat, so a fresh instance has to inherit
 * "what's still outstanding" from the one it replaced. The listing fetch is
 * a plain, idempotent {@code GET}: a fresh {@code ShopTab} handed to the
 * player by a screen close/reopen has nothing to inherit, and simply
 * dispatching its own independent fetch is exactly the right behaviour. So
 * {@link #buildGeneration} only ever has to answer "is this instance's own
 * most recent fetch," which a plain, per-instance {@code int} already does —
 * and there is no screen-closed case to special-case separately either:
 * {@link #applyListing} only ever touches this instance's own fields and,
 * once the generation check passes, {@link #screen} — the same screen
 * {@link #build} was called with, since this instance is never handed a
 * different one. If that screen has since closed, adding widgets to it is
 * inert for exactly the reason case 1 above is: nothing in any render or
 * input path still points at it.
 *
 * <h2>Scrolling</h2>
 *
 * <p>Only {@link #rowCapacity} rows fit above the close button, and a shop with
 * more listings than that used to end in "...and N more (resize to see them)" —
 * useless advice in a fullscreen game. {@link #scrollOffset} is the index of the
 * listing drawn on the first row, so the rows are a moving window
 * ({@link #visibleListings}) over the listing set rather than its head, and the
 * wheel moves it via {@link #mouseScrolled}. The clamping and the scrollbar
 * geometry live in {@link ScrollWindow}, shared with {@link ImportTab}, which
 * grew the same kind of list for issue #33; the static seams below stay here so
 * {@code ShopTabTest} can keep asserting what <em>this</em> tab's window does.
 *
 * <p>Unlike everything above, {@code scrollOffset} is a plain instance field.
 * The static fields are static because a trade dispatched by one {@code ShopTab}
 * must still be reconciled by whichever instance is live when it lands; a scroll
 * position has no such obligation, and starting back at the top of the shop
 * after closing and reopening the screen is ordinary GUI behaviour rather than a
 * bug. It does survive {@link #build}, so a tab switch or a window resize keeps
 * the player's place — {@code build} re-clamps it, which is what stops a resize
 * that shrinks the window from leaving the view scrolled past the end.
 *
 * <p>Moving the window rebuilds the row buttons rather than relabelling them,
 * because a button <em>is</em> its listing here: the subcategory is baked into
 * its press handler and into the {@link #inFlight} / {@link #tradeButtons} key
 * it was registered under. Reusing a button for a different row would silently
 * re-point both. {@link #buildRows} is therefore the single place rows are
 * created, called from {@code build} and again from every scroll that changes
 * the offset, and it re-establishes exactly the invariant {@code build} always
 * did: {@code tradeButtons} maps each visible key to the button now showing it,
 * and a row whose request is still outstanding comes back disabled. A row that
 * scrolls out of view has its button removed from the screen, which is the case
 * {@link #finishTrade}'s fallback already covers — the widget it re-enables is
 * no longer in any render or input path.
 *
 * <h2>Quantity selector</h2>
 *
 * <p>{@link #selectedQuantity} is a plain instance field, for the same reason
 * {@link #scrollOffset} is: it is "the current state of this player's shop
 * screen", not "the current state of an outstanding request", so nothing
 * about it needs to survive a screen close and reopen the way {@link
 * #inFlight} and {@link #tradeButtons} do. A fresh {@code ShopTab} — and
 * therefore a fresh {@link #build} — starts back at the default quantity,
 * which is ordinary GUI behaviour here: there is no in-flight trade whose key
 * a reset could orphan, because the quantity is read once, at the moment
 * {@link #sell} or {@link #buy} dispatches, and never consulted again while
 * that trade is outstanding.
 *
 * <p>{@link #selectQuantity} is the single place the choice changes, and like
 * a scroll it never touches the vault: it only updates the field and rebuilds
 * the quantity buttons (for the new selection state) and the row buttons (for
 * their now-stale "Sell 1"/"Buy 1" labels), reusing {@link #buildRows} exactly
 * as {@link #mouseScrolled} does rather than re-fetching {@link #listings}.
 * The active quantity's button is disabled rather than relabelled — the same
 * "not a click that does anything right now" language the row buttons already
 * use for an in-flight trade — so the other two stay the only ones a player
 * can press.
 *
 * <h2>Selling from inventory</h2>
 *
 * <p>Everything above trades vault contents. The "Sell inventory" button next
 * to the quantity toggles does not: it walks the player's actual inventory and
 * sells each stack outright, which is what issue #28 asked for — before it,
 * selling something you were carrying meant importing it first and then
 * selling the vault row it became. {@link #sellFromInventory} carries the
 * reasoning for the loop itself (one request per stack, remove only what the
 * vault confirmed, 400 means skip and anything else means stop) and for why it
 * runs the same off-render-thread way the row trades above it do — see its own
 * javadoc for both. Three things about it belong here, because they are about
 * this class rather than that method:
 *
 * <ul>
 *   <li><b>It is one button, not a per-row control.</b> The rows are shop
 *       listings; what the player is carrying is not a listing, and a "sell
 *       mine too" button on the Coal row would still only cover the one
 *       subcategory that row names. A single action that sells every stack
 *       the loaded listings buy, worn and enchanted items excepted, is less UI (see
 *       {@link #sellListedFromInventory}).</li>
 *   <li><b>It ignores {@link #selectedQuantity}.</b> That field is the row
 *       buttons' trade size. The inventory run always sells a full stack, the
 *       same all-or-nothing-per-stack shape {@link ImportTab} uses, because
 *       the removal it triggers empties a slot rather than decrementing it —
 *       a partial sale would hand the vault 16 of a 64 stack and then destroy
 *       the other 48.</li>
 *   <li><b>Its status line, its in-flight flag and its current-button
 *       reference are all static</b> — {@link #inventorySellStatus},
 *       {@link #inventorySellIsError}, {@link #inventorySellInFlight} and
 *       {@link #currentInventorySellButton} — the same set of concerns as
 *       {@link #statusMessage}, {@link #inFlight} and {@link #tradeButtons}
 *       above, and for the same reason. Before issue #41 this run was
 *       synchronous: the click handler did not return until the whole
 *       inventory had been walked, so there was no window in which a second
 *       click — from this instance or a later one — could ever reach {@link
 *       #sellFromInventory} while a run was outstanding, and per-instance
 *       fields were enough. Moving the loop off the render thread removed
 *       that incidental protection, so it has to be explicit now: a run can
 *       be genuinely in progress when the screen closes and reopens, and the
 *       fresh {@code ShopTab} that reopen hands the player must still see it
 *       — both to keep its own "Sell inventory" button disabled for the
 *       duration (re-scanning an inventory a still-running earlier request
 *       has not finished reconciling is the same "pay the player twice"
 *       hazard {@link #finishInventorySell}'s "sold something" branch already
 *       guards against after the fact) and so the eventual status line lands
 *       somewhere a player can actually see it. A {@code build()} is still
 *       what re-arms the button after a run that sold something, exactly as
 *       before; what changed is that {@link #buildInventorySellButton} now
 *       also has to check whether a run is genuinely still outstanding,
 *       rather than assuming it never could be.</li>
 * </ul>
 *
 * <p>The button shares the quantity selector's line rather than taking one of
 * its own, so nothing below it had to move: {@link #ROW_START_Y} and
 * {@link #rowCapacity} are untouched by this change. The placement clears the
 * tab bar above it (bottom edge y=40, versus this line's y=42), the first
 * listing row below it ({@link #quantitySelectorBottom} at 58, versus
 * {@link #ROW_START_Y}, then 64) and — the one that is not obvious by eye — the
 * scrollbar gutter to its right, with 14px to spare at the 320px minimum
 * width Minecraft's GUI scaling produces. {@code ShopTabTest} pins all three,
 * since a collision there is only visible while playing.
 *
 * <p>{@link #ROW_START_Y} itself later moved, from 64 to 82 — see the Sell
 * source section below — but that change added a whole new line between this
 * one and the rows rather than touching this button's own placement, so
 * every number in the paragraph above besides {@link #ROW_START_Y}'s is still
 * exactly as it reads.
 *
 * <h2>Sell source</h2>
 *
 * <p>Everything above this section assumes a row Sell click means "sell out
 * of the vault" — true until issue #57: {@link #sellShopItem} only ever
 * trades {@code Stored} vault contents ({@code Sell} in {@code shop.go} reads
 * {@code GetStoredItemByOwnerAndSubcategory}), so a player who never ran
 * "Sell inventory" or an explicit Import first had nothing there for a row
 * click to sell, no matter how much of the item they were carrying — not a
 * timing bug, a hardcoded endpoint. {@link #sellSource} is the fix: a
 * per-instance toggle, read once by {@link #onSellPressed} at click time,
 * that sends the same row's click down one of two completely different
 * paths — {@link #sell} (unchanged, {@link #sellShopItem}) for {@link
 * SellSource#VAULT}, or {@link #sellRowFromInventory(VaultScreen, String,
 * Button)} (new, {@link #sellDirectItem} per matching stack) for {@link
 * SellSource#INVENTORY}. Buy is untouched either way — see {@link #buy}'s
 * own reasoning for why minting into the vault has no analogous ambiguity
 * for the toggle to resolve.
 *
 * <p>{@link #sellSource} is a plain instance field, defaulting to {@link
 * SellSource#VAULT} and reset to that default by every {@link #build} —
 * exactly {@link #selectedQuantity}'s reasoning, not {@link #inFlight}'s:
 * it is "the current state of this player's shop screen", consulted once at
 * the moment a row Sell dispatches and never again while that request is
 * outstanding, so a fresh {@code ShopTab} (tab switch, screen reopen) has
 * nothing to inherit from an earlier instance. Defaulting to Vault rather
 * than Inventory is a deliberate choice to preserve every existing player's
 * observed behaviour today: whatever bugs issue #57 itself is, "Sell" doing
 * exactly what it did yesterday for someone who has not touched the new
 * toggle is worth more than defaulting to the fix, especially since Vault
 * mode still works correctly for anything actually imported.
 *
 * <p>{@link #buildSellSourceSelector} is {@link #buildQuantitySelector}'s
 * sibling — same two-labelled-buttons-one-disabled shape — but it could not
 * share that method's line: {@link #inventorySellButtonRight} already sits
 * only 14px short of the scrollbar gutter at the 320px minimum width (see
 * the paragraph above), and a third control's minimum readable width does
 * not fit in what is left. So it takes a new line of its own, between the
 * quantity selector and the rows, which is what actually moved {@link
 * #ROW_START_Y} from 64 to 82 — 16px for the new line's buttons plus the same
 * 6px gap {@link #ROW_START_Y} already kept above the old first row. {@link
 * #rowCapacity} shrinks by one row on the narrowest windows as a result,
 * which {@code ShopTabTest}'s row-capacity test now pins at the new numbers.
 *
 * <p>The toggle's buttons are labelled with the bare option name ({@link
 * SellSource#label}: "Vault", "Inventory") rather than "Sell: Vault" / "Sell:
 * Inventory" — the terser pair is what actually fits both buttons plus their
 * gap inside the same 320px budget the line above already had to satisfy,
 * and it matches this tab's existing convention of unlabelled, self-
 * describing button text ({@link #QUANTITY_OPTIONS}'s "x1"/"x16"/"x64" carry
 * no separate "Quantity:" caption either).
 *
 * <p>Selling from Inventory needs one thing Vault mode never did: a native
 * item id to filter the inventory scan against, since a row only knows its
 * vault-side {@code subcategory}. {@link VaultApiClient.ShopListing#nativeItemId}
 * is where that comes from — populated server-side via the same {@code
 * catalog.ReverseLookup} the claim flow already uses (see {@code shop.go}'s
 * {@code List} handler) — and {@link #nativeItemIdFor} is the one place this
 * class reads it back out of {@link #listings}. A listing the vault could not
 * resolve a mapping for comes back with a blank id (the Go side's {@code
 * omitempty} degrade-gracefully contract), which {@link
 * #sellRowFromInventory(VaultScreen, String, Button)} treats as a plain
 * failure to sell from inventory for that row, not a crash — the same
 * "cannot filter, so cannot proceed" answer as finding no matching stacks at
 * all.
 *
 * <p>The dispatch loop itself — {@link #dispatchRowSellStack} — is deliberately
 * not {@link #dispatchInventorySellStack} reused wholesale: it needed a
 * different stopping condition (accumulate matching stacks' quantities until
 * {@link #selectedQuantity} is reached or the matches run out, rather than
 * drain the whole scanned inventory) and a different bookkeeping shape (a
 * running unit total, not a stack/skip count), which would have meant
 * threading an optional target-quantity parameter through every frame of the
 * existing method's recursion for a single caller. What it does <em>not</em>
 * reinvent is the reasoning that makes the shape safe at all — one {@link
 * #sellDirectItem} call per stack on {@link #tradeExecutor}, any failure
 * after a removal aborts the run, and the next stack is dispatched only from
 * inside the render-thread continuation that just reconciled the previous
 * one. See {@link #dispatchInventorySellStack}'s own javadoc for why each of
 * those rules exists; {@link #dispatchRowSellStack} follows all of them
 * without repeating why. It shares {@link #inFlight} and {@link
 * #tradeButtons} with {@link #dispatchTrade} under the same {@code
 * sell:<subcategory>} key — a row's Sell action is one outstanding-request
 * slot regardless of which source it draws from, so a click cannot dispatch a
 * Vault-mode and an Inventory-mode sell for the same row at once, or survive
 * a screen close/reopen mid-run any less safely than a Vault-mode sell
 * already does.
 *
 * <h2>Exact quantity (issue #58)</h2>
 *
 * <p>The first version of this feature sold and removed whole matching
 * stacks only — "up to" {@link #selectedQuantity}, not exactly it — because
 * the only removal primitive available, {@link
 * InventoryScanner#removeImportedStack}, can only ever clear an entire
 * inventory slot. Selling x1 against a stack of 9 therefore sold, and
 * removed, all 9: not a loop-logic bug ({@link #dispatchRowSellStack}'s
 * stopping condition was already correct) but a physical one, with no way to
 * leave a reduced stack behind. {@link InventoryScanner#reduceImportedStack}
 * closes that gap — see its own javadoc for the command grammar this relies
 * on, verified against 26.2's decompiled bytecode rather than assumed — and
 * {@link #dispatchRowSellStack} now sells (and asks the vault to charge for)
 * only {@code Math.min(stack.item().quantity(), targetQuantity -
 * soldQuantity)} from each stack, replacing it in place with whatever
 * remains rather than always clearing the slot outright. {@link
 * #ConfirmingStackAdjuster} is the seam that carries whichever of the two —
 * clear or reduce — is correct for a given stack from {@link
 * #dispatchRowSellStack} out to {@link InventoryScanner}, decided once, in
 * {@link #sellRowFromInventory(VaultScreen, String, Button)}, per stack.
 *
 * <h2>Confirm before crediting the vault (issues #76/#78)</h2>
 *
 * <p>Both inventory-sell paths above originally sold first and only adjusted
 * the physical stack after a confirmed 200 — so a removal/reduce command
 * that silently failed (no gamemaster permission, or a command a server
 * plugin shadows) left the player holding both the physical item and the
 * vault's payment for it: duplication. Reordering alone does not fix this,
 * because {@code sendCommand} is fire-and-forget and gives no feedback
 * either way; the actual fix is a read-back confirmation between sending the
 * removal and calling the vault. See {@link #sellFromInventory}'s and {@link
 * #sellRowFromInventory(VaultApiClient, String, long, List,
 * ConfirmingStackAdjuster, Button, Consumer)}'s own javadoc for the full mechanics,
 * {@link InventoryScanner#confirmSlotState} for the retry/backoff/marshalling
 * primitive both build on, and {@code sdd/issues-76-78-report.md} for the
 * residual once-confirmed-then-vault-fails loss case this reordering
 * accepts rather than hides. Issue #76 also gated both paths' entry points
 * ({@link #runInventorySell}, {@link #sellRowFromInventory(VaultScreen,
 * String, Button)}) on the same gamemaster permission check {@code
 * ImportTab.runImport} and {@code CheckoutTab.claim} already use, which this
 * class had been missing.
 *
 * <h2>One outstanding Inventory-mode sell at a time (race-fix Finding 2)</h2>
 *
 * <p>Confirming a removal before crediting the vault, as the section above
 * describes, is correct <em>within</em> one dispatch chain but says nothing
 * about two independent chains targeting the same physical slot at once — a
 * follow-up review of the #76/#78 fix (see {@code
 * sdd/issues-76-78-race-fix-brief.md}) found that the bulk "Sell inventory"
 * button and a row's own Inventory-mode Sell shared no common guard at all:
 * {@link #dispatchInventorySellStack} never referenced {@link #inFlight},
 * and {@link #dispatchRowSellStack}/{@link
 * #sellRowFromInventory(VaultApiClient, String, long, List,
 * ConfirmingStackAdjuster, Button, Consumer)} never referenced {@link
 * #inventorySellInFlight}. Since each path's confirmation is purely
 * state-based, two overlapping runs could each independently observe a slot
 * as confirmed and each independently call the vault for it — real
 * duplication from two ordinary clicks. {@link #inventorySellInFlight} is now
 * shared by both paths, coarsely: whichever starts first holds it for its
 * whole run, and the other is refused outright until it clears. See {@link
 * #inventorySellInFlight}'s own javadoc for the field, and {@link
 * #sellRowFromInventory(VaultApiClient, String, long, List,
 * ConfirmingStackAdjuster, Button, Consumer)}'s for why a coarse shared flag
 * was chosen over a finer-grained per-slot lock.
 */
public class ShopTab implements VaultTab {
    /**
     * Rows start below the quantity selector and the sell-source toggle
     * rather than right under the tab bar (whose buttons occupy y=20..40 in
     * {@link VaultScreen}) now that both sit between the two — see {@link
     * #QUANTITY_SELECTOR_Y} and {@link #SELL_SOURCE_SELECTOR_Y}, and the
     * class javadoc's Sell source section for why this moved from 64 to 82.
     */
    private static final int ROW_START_Y = 82;
    private static final int ROW_HEIGHT = 22;
    private static final int SELL_BUTTON_X = 20;
    private static final int BUY_BUTTON_X = 90;
    private static final int TRADE_BUTTON_WIDTH = 60;
    private static final int TRADE_BUTTON_HEIGHT = 18;
    private static final int LABEL_X = 160;

    /**
     * Quantities offered by the toggle row; order fixes the buttons' left-to-
     * right layout. {@code long} to match {@link VaultApiClient#sellShopItem}
     * and {@link VaultApiClient#buyShopItem}'s {@code quantity} parameter, so
     * {@link #selectedQuantity} never needs a narrowing or widening
     * conversion on its way into a trade call.
     */
    private static final long[] QUANTITY_OPTIONS = {1L, 16L, 64L};
    /** Sits in the gap between the tab bar (bottom edge y=40) and {@link #ROW_START_Y}. */
    private static final int QUANTITY_SELECTOR_Y = 42;
    private static final int QUANTITY_BUTTON_WIDTH = 40;
    private static final int QUANTITY_BUTTON_HEIGHT = 16;
    private static final int QUANTITY_BUTTON_GAP = 4;

    /**
     * Gap between the last quantity toggle and the sell-from-inventory button,
     * which shares that line rather than claiming one of its own — see the
     * class javadoc's Selling from inventory section for the pixel budget this
     * placement is checked against.
     */
    private static final int INVENTORY_SELL_BUTTON_GAP = 8;
    private static final int INVENTORY_SELL_BUTTON_WIDTH = 140;

    /**
     * The sell-source toggle (issue #57) sits on its own line below the
     * quantity selector rather than squeezed onto its 42px line — see the
     * class javadoc's Sell source section for why there was no room left
     * there at the narrowest supported width. The 2px gap below the quantity
     * selector's bottom edge matches the gap {@link #QUANTITY_SELECTOR_Y}
     * itself leaves below the tab bar.
     */
    private static final int SELL_SOURCE_SELECTOR_Y = QUANTITY_SELECTOR_Y + QUANTITY_BUTTON_HEIGHT + 2;
    /**
     * Wide enough for {@link SellSource#label}'s longest value ("Inventory")
     * with room to spare, at the same rough px-per-character budget {@link
     * #INVENTORY_SELL_BUTTON_WIDTH} uses for "Sell inventory" — see the class
     * javadoc's Sell source section for why the labels themselves are bare
     * option names rather than "Sell: "-prefixed.
     */
    private static final int SELL_SOURCE_BUTTON_WIDTH = 90;
    private static final int SELL_SOURCE_BUTTON_HEIGHT = 16;
    private static final int SELL_SOURCE_BUTTON_GAP = 4;
    /** Nudges the row label down to sit on the buttons' vertical centre. */
    private static final int LABEL_Y_OFFSET = 5;
    /**
     * Baseline-to-baseline spacing for the stacked status lines under the rows.
     * Minecraft's font is 9px tall, so this is that plus a pixel of leading.
     */
    private static final int STATUS_LINE_HEIGHT = 10;
    /**
     * Vertical space kept clear at the bottom for {@code VaultScreen}'s "Back to
     * Game" button, whose top edge sits at {@code height - 26}. Same budget
     * {@link MyVaultTab} uses, and it matters more here than there: these rows are
     * clickable widgets, so a row drawn past the bottom would not merely look
     * wrong, it would sit on top of the close button and steal its clicks.
     */
    private static final int BOTTOM_RESERVED = 34;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_MUTED = 0xFFAAAAAA;
    private static final int COLOR_SUCCESS = 0xFFAAFFAA;
    private static final int COLOR_ERROR = 0xFFFF5555;

    private static final String GAME_ID = "minecraft";

    private static final String SELL_KEY_PREFIX = "sell:";
    private static final String BUY_KEY_PREFIX = "buy:";

    private static final String LOADING_MESSAGE = "Loading shop listings...";

    /**
     * How many trades {@link #TRADE_EXECUTOR} runs at once — issue #81's fix.
     * Package-private (not {@code private}) so {@code ShopTabTest} can build a
     * pool of the exact same size to test against, rather than a hard-coded
     * number that could silently drift out of sync with production.
     *
     * <p>Four is deliberately modest, not "as many as possible": enough for a
     * couple of independent row clicks, or a row click alongside a bulk "Sell
     * inventory" run (which is already self-serializing — see {@link
     * #dispatchInventorySellStack}/{@link #dispatchRowSellStack} — so it only
     * ever occupies one slot of this pool at a time), to genuinely overlap
     * instead of queuing behind each other the way they did under the old
     * single thread. It is not sized any larger because {@link
     * VaultApiClient}'s own timeouts already cap how much concurrency could
     * ever be useful here — a stuck connect gives up after 3s and a stuck
     * request after 10s (see {@code VaultApiClient.CONNECT_TIMEOUT}/{@code
     * REQUEST_TIMEOUT}) — so a much larger pool would mostly let more requests
     * sit timing out at once rather than make the shop meaningfully more
     * responsive. It also deliberately stays a small, fixed number rather than
     * an unbounded pool: issue #80's fix (raising the vault's own SQLite
     * connection pool past one) is what makes a modest handful of genuinely
     * concurrent requests safe to send in the first place, and an unbounded
     * client-side burst would just shift the queuing this fix removes from
     * the client onto that server-side pool instead of actually fixing
     * anything.
     */
    static final int TRADE_POOL_SIZE = 4;

    /** Names {@link #TRADE_EXECUTOR}'s threads uniquely, for anyone reading a thread dump. */
    private static final AtomicInteger TRADE_THREAD_COUNT = new AtomicInteger();

    /**
     * Shared by every {@code ShopTab} for the life of the process — see the class
     * javadoc for why this is static rather than per-instance or per-build. Its
     * threads are created lazily, one per trade actually submitted, up to
     * {@link #TRADE_POOL_SIZE} (so opening the screen and never trading costs
     * nothing, and light, occasional trading never grows the pool to its full
     * size), and every one is a daemon, so none can hold the JVM open when
     * the player quits.
     */
    private static final Executor TRADE_EXECUTOR = Executors.newFixedThreadPool(TRADE_POOL_SIZE, r -> {
        Thread t = new Thread(r, "mmocpg-shop-trade-" + TRADE_THREAD_COUNT.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    /**
     * Marshals a finished trade back onto the render thread.
     * {@code Minecraft.getInstance()} is resolved when the task is submitted
     * rather than when this field is initialised, so referencing it here does not
     * assume a running game at class-load time.
     */
    private static final Executor RENDER_THREAD = task -> Minecraft.getInstance().execute(task);

    /** Runs one vault trade; separate from {@link Runnable} only so it can throw. */
    @FunctionalInterface
    interface TradeCall {
        void run(VaultApiClient client) throws Exception;
    }

    /**
     * Confirms a slot's removal/reduction actually took effect before
     * reporting so — the seam {@link #dispatchInventorySellStack} dispatches
     * through for the bulk "Sell inventory" button, so its own loop stays
     * drivable from a unit test without a live {@code LocalPlayer}.
     * Production wires this to {@link
     * InventoryScanner#removeImportedStackAndConfirm}; {@code ShopTabTest}
     * wires it to a fake that decides confirmed/not-confirmed synchronously
     * per slot. See issues #76/#78 and {@link #sellFromInventory}'s javadoc
     * for why confirmation, not just a reorder, is the actual fix.
     */
    @FunctionalInterface
    interface ConfirmingRemover extends RemovalContext {
        void removeAndConfirm(int slotIndex, Consumer<Boolean> onConfirmed);
    }

    /**
     * Confirms the physical stack a row Inventory-mode sell is about to take
     * some or all of has actually been cleared or reduced — issue #58's
     * {@code remainingQuantity} split, now wrapped with issues #76/#78's
     * read-back confirmation. {@link ConfirmingRemover}, which {@link
     * #dispatchInventorySellStack} uses, is not enough here: that method
     * always sells (and always removes) a whole stack, so a slot index is the
     * only thing its removal callback ever needed. A row sell can now take
     * less than a whole stack (selling x1 against a stack of 9 must leave 8
     * behind), and reconstructing that reduced stack needs the original
     * stack's full item data — durability, enchantments — not just its slot,
     * hence {@code stack} rather than a bare {@code int}.
     *
     * <p>{@code remainingQuantity} is 0 when the sale would take the whole
     * stack — the implementation is expected to clear the slot outright via
     * {@link InventoryScanner#removeImportedStackAndConfirm} — and positive
     * when it would not, in which case the slot should end up holding exactly
     * that many of the same item, same components, via {@link
     * InventoryScanner#reduceImportedStackAndConfirm}. {@link
     * #dispatchRowSellStack} is the only caller and always computes {@code
     * remainingQuantity} the same way: {@code stack.item().quantity() -
     * amountToSell}, so it is never negative.
     *
     * <p>{@code onConfirmed} reports whether the read-back actually matched
     * the expected post-command state — {@code true} before {@link
     * #dispatchRowSellStack} calls the vault for this stack, {@code false} to
     * skip it (nothing to undo — it was never touched) and move on.
     */
    @FunctionalInterface
    interface ConfirmingStackAdjuster extends RemovalContext {
        void adjustAndConfirm(InventoryScanner.ScannedStack stack, long remainingQuantity, Consumer<Boolean> onConfirmed);
    }

    /**
     * Which side of a row Sell click pulls from — see the class javadoc's
     * Sell source section. Package-private (not {@code private}) so {@code
     * ShopTabTest} can reference it directly, the same visibility {@link
     * InventorySellResult} already uses for the same reason.
     */
    enum SellSource {
        VAULT("Vault"),
        INVENTORY("Inventory");

        /** The toggle button's text for this option — see {@link #SELL_SOURCE_BUTTON_WIDTH}. */
        final String label;

        SellSource(String label) {
            this.label = label;
        }
    }

    private List<VaultApiClient.ShopListing> listings = List.of();

    /**
     * Shared process-wide, not per-instance — see the class javadoc's third
     * stale-widget case (screen close + reopen) for why. Both fields are
     * touched only from the render thread, same as every other field this
     * class exposes, so staticness does not introduce a cross-thread
     * concern; it only changes which object owns them.
     */
    private static String statusMessage = "";
    private static boolean statusIsError;

    /**
     * Keys ({@code sell:<subcategory>} / {@code buy:<subcategory>}) whose vault
     * call has been dispatched and not yet come back. Survives {@link #build}
     * <em>and</em> a screen close/reopen on purpose — see the class javadoc's
     * stale-widget cases, in particular the third one.
     */
    private static final Set<String> inFlight = new HashSet<>();

    /**
     * The <em>current</em> button for each key, replaced wholesale by every
     * {@link #build} — including a fresh {@code ShopTab}'s first {@code build()}
     * after a screen reopen. A completion callback re-enables through this
     * rather than through the button it captured, so that a rebuild (or a
     * reopen) mid-flight does not leave a row's visible button disabled
     * forever.
     */
    private static final Map<String, Button> tradeButtons = new HashMap<>();

    /**
     * Whether either of the two Inventory-mode sell paths — the bulk "Sell
     * inventory" button ({@link #sellFromInventory}) or a row's own
     * Inventory-mode Sell ({@link #sellRowFromInventory(VaultApiClient,
     * String, long, List, ConfirmingStackAdjuster, Button, Consumer)}) — is
     * currently outstanding. Static, not per-instance — see the class
     * javadoc's Selling from inventory section. In short: this run used to be
     * synchronous, so the click handler could not return until it was over
     * and no second click could ever land mid-run; now that the loop spans
     * render-thread turns that protection has to be explicit, and it has to
     * survive a screen close/reopen the same way {@link #inFlight} does, so a
     * fresh instance's freshly built button does not start enabled while an
     * earlier instance's run is still working through the inventory.
     *
     * <p><b>Race-fix Finding 2 (see {@code
     * sdd/issues-76-78-race-fix-brief.md}):</b> this field was originally
     * checked and set only by the bulk path. {@link #inFlight}'s
     * {@code sell:<subcategory>} key stops two attempts at the <em>same
     * row</em> from overlapping, but nothing stopped the bulk run and a row's
     * Inventory-mode sell — which scan and mutate the same live inventory
     * independently, each with its own purely state-based removal/reduce
     * confirmation ("does this slot currently look empty/reduced", not tied
     * to which command produced that state) — from running at once. Both are
     * now gated on this one shared, coarser flag: whichever starts first sets
     * it, and the other is refused for as long as it stays set, regardless of
     * which subcategory or slot either one is touching. This deliberately
     * also blocks pairs that would not actually have collided (a row sell for
     * an item not among the bulk run's remaining stacks) — an accepted
     * trade-off; see {@link #sellRowFromInventory(VaultApiClient, String,
     * long, List, ConfirmingStackAdjuster, Button, Consumer)}'s javadoc for
     * why a finer-grained per-slot lock was considered and rejected.
     */
    private static boolean inventorySellInFlight;

    /**
     * The current "Sell inventory" button, replaced by every {@link
     * #buildInventorySellButton} the same way {@link #tradeButtons} tracks the
     * row buttons — so {@link #finishInventorySell} re-enables (or relabels)
     * whichever button is actually on screen when a run ends, not a stale one
     * a rebuild since the click already took off it. Null until the first
     * {@link #build}, which is why every reader falls back to a captured
     * button reference instead.
     */
    private static Button currentInventorySellButton;

    /**
     * The result of the last sell-from-inventory run, reported on its own line
     * under the rows. Static, like {@link #statusMessage} beside it and for
     * the same reason: the run that sets these now finishes on a
     * render-thread continuation that can land after the {@code ShopTab} that
     * started it is gone (a screen close/reopen mid-run), and the message has
     * to reach whichever instance is live when that happens rather than the
     * one that no longer exists.
     */
    private static String inventorySellStatus = "";
    private static boolean inventorySellIsError;

    private final Executor tradeExecutor;
    private final Executor renderThreadExecutor;

    /**
     * Where {@link #fetchListing} dispatches the listing fetch — {@link
     * BuildFetchExecutor#EXECUTOR} in production, deliberately not {@link
     * #TRADE_EXECUTOR}; see that class's javadoc and the class javadoc's "Why
     * the render thread no longer waits on any of this tab's vault calls"
     * section for why the two are kept separate. The completion still
     * marshals back through {@link #renderThreadExecutor}: posting to the
     * render thread is the same operation regardless of which background
     * executor triggered it, so there is no need for a second render-thread
     * field alongside the one the trade handlers already have.
     */
    private final Executor fetchExecutor;

    /**
     * Where {@link InventoryScanner#removeImportedStackAndConfirm}/{@link
     * InventoryScanner#reduceImportedStackAndConfirm} schedule the delayed
     * read-back check issues #76/#78 added — {@link
     * InventoryScanner#PRODUCTION_DELAY_SCHEDULER} in production, a fake that
     * runs its queued checks on demand in {@code ShopTabTest}. Only
     * {@link #runInventorySell} and {@link #sellRowFromInventory(VaultScreen,
     * String, Button)} — the two production entry points that build a real
     * {@link InventoryScanner.DelayScheduler}-consuming call — ever read this
     * field; the testable dispatch loops below take an already-built {@link
     * ConfirmingRemover}/{@link ConfirmingStackAdjuster} instead, so a test
     * never needs to exercise this field at all.
     */
    private final InventoryScanner.DelayScheduler confirmScheduler;

    /**
     * Set the instant {@link #fetchListing} dispatches and cleared the
     * instant its (non-stale) answer lands — see {@link #applyListing}.
     * Checked first in {@link #renderExtra}, ahead of the rows and the status
     * lines, so a tab switch shows this rather than the previous build's
     * (now-cleared) listing.
     */
    private boolean listingsLoading;

    /**
     * Bumped by every {@link #fetchListing} call and captured into the
     * closure it dispatches; {@link #applyListing} compares its own captured
     * value against the current field to tell a superseded fetch from the
     * live one. See the class javadoc's "Why a rebuild mid-fetch cannot
     * corrupt the row buttons" section for why a plain, per-instance field is
     * enough here, unlike {@link #inFlight}.
     */
    private int buildGeneration;

    /**
     * How many listings {@link #build} actually created buttons for. Stored rather
     * than recomputed in {@link #renderExtra} so the labels can never drift out of
     * step with the buttons they annotate.
     */
    private int visibleCount;

    /**
     * Index into {@link #listings} of the row drawn first. Per-instance on
     * purpose — see the class javadoc's scrolling section for why this one does
     * not join the static fields above.
     */
    private int scrollOffset;

    /**
     * The quantity {@link #sell} and {@link #buy} trade at, read fresh each time
     * either dispatches. Per-instance and reset to {@code QUANTITY_OPTIONS[0]} by
     * {@link #build} — see the class javadoc's Quantity selector section for why
     * this does not join the static fields above.
     */
    private long selectedQuantity = QUANTITY_OPTIONS[0];

    /**
     * Which side of the vault a row Sell click draws from, read fresh by
     * {@link #onSellPressed} each time a row is clicked. Per-instance and
     * reset to {@link SellSource#VAULT} by {@link #build}, for exactly {@link
     * #selectedQuantity}'s reasoning — see the class javadoc's Sell source
     * section for why this does not join the static fields above and why
     * Vault is the default.
     */
    private SellSource sellSource = SellSource.VAULT;

    /**
     * The trade buttons currently on the screen, in row order, so a scroll can
     * take them off it again. {@link #tradeButtons} cannot serve here: it is
     * keyed by trade key, and a row that scrolls out of view has to be removed
     * whether or not something later re-registers its key.
     */
    private final List<Button> rowButtons = new ArrayList<>();

    /** The quantity toggle buttons currently on screen, so {@link #selectQuantity} can rebuild them. */
    private final List<Button> quantityButtons = new ArrayList<>();

    /** The sell-source toggle buttons currently on screen, so {@link #selectSellSource} can rebuild them. */
    private final List<Button> sellSourceButtons = new ArrayList<>();

    /** Stashed in {@link #build} because {@link #renderExtra} needs the font and dimensions. */
    private VaultScreen screen;

    public ShopTab() {
        this(TRADE_EXECUTOR, RENDER_THREAD, BuildFetchExecutor.EXECUTOR, InventoryScanner.PRODUCTION_DELAY_SCHEDULER);
    }

    /**
     * Package-private seam for {@code ShopTabTest}: the real render-thread
     * executor needs a running game, and the real trade executor completes on its
     * own schedule, neither of which a unit test can drive. Same testability
     * concession {@link CheckoutTab#buildGiveCommand} takes, and for the same
     * reason — this is logic whose correctness is otherwise only observable by
     * playing the game.
     *
     * <p>Defaults {@link #fetchExecutor} to {@code tradeExecutor} — i.e. the
     * same fake queue as the trade calls this constructor already existed to
     * test. That collapses, for a test, exactly the isolation production
     * keeps the two executors apart for (see {@link BuildFetchExecutor}'s
     * javadoc), but nothing this constructor's existing callers assert
     * depends on that isolation: {@code ManualExecutor} is a plain FIFO
     * queue, and the ordering/count assertions those tests make hold
     * regardless of whether trades and the listing fetch happen to share one
     * queue or use two. A test that specifically wants the fetch on its own
     * queue can use the three-executor constructor below instead.
     *
     * <p>Defaults {@link #confirmScheduler} to {@link
     * InventoryScanner#PRODUCTION_DELAY_SCHEDULER} — the real one, not a fake
     * — because none of this constructor's existing callers exercise the two
     * production entry points ({@link #runInventorySell}, {@link
     * #sellRowFromInventory(VaultScreen, String, Button)}) that ever read it;
     * every test in {@code ShopTabTest} drives {@link #sellFromInventory}/
     * {@link #sellRowFromInventory(VaultApiClient, String, long, List,
     * ConfirmingStackAdjuster, Button, Consumer)} directly with an
     * already-built fake remover/adjuster instead.
     */
    ShopTab(Executor tradeExecutor, Executor renderThreadExecutor) {
        this(tradeExecutor, renderThreadExecutor, tradeExecutor, InventoryScanner.PRODUCTION_DELAY_SCHEDULER);
    }

    /** Full control over all three executors, for tests that need the listing fetch isolated from trade dispatch. */
    ShopTab(Executor tradeExecutor, Executor renderThreadExecutor, Executor fetchExecutor) {
        this(tradeExecutor, renderThreadExecutor, fetchExecutor, InventoryScanner.PRODUCTION_DELAY_SCHEDULER);
    }

    ShopTab(
        Executor tradeExecutor,
        Executor renderThreadExecutor,
        Executor fetchExecutor,
        InventoryScanner.DelayScheduler confirmScheduler
    ) {
        this.tradeExecutor = tradeExecutor;
        this.renderThreadExecutor = renderThreadExecutor;
        this.fetchExecutor = fetchExecutor;
        this.confirmScheduler = confirmScheduler;
    }

    @Override
    public String label() {
        return "Shop";
    }

    /**
     * Invalidates a listing fetch still outstanding when the player switches
     * to a different tab — see {@code VaultTab.discard()}'s javadoc for the
     * report this fixes. Bumping {@link #buildGeneration} with nothing
     * dispatched against the new value means {@link #applyListing} discards
     * the answer when it lands, exactly as it already does for a same-tab
     * rebuild. Row trades are unaffected: {@link #inFlight}/{@link
     * #tradeButtons} are static and already handle a tab switch mid-trade via
     * the class javadoc's stale-widget cases, which this does not change.
     */
    @Override
    public void discard() {
        ++buildGeneration;
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        // A fresh build (tab switch, screen reopen) starts back at the default
        // quantity — see the class javadoc's Quantity selector section for why
        // this is safe to reset, unlike inFlight/tradeButtons.
        selectedQuantity = QUANTITY_OPTIONS[0];
        // Same reasoning, same default-preserving reset — see the class
        // javadoc's Sell source section for why Vault is the default.
        sellSource = SellSource.VAULT;
        // The listing itself, and everything drawn from it, is stale until
        // fetchListing's answer lands — see applyListing. Reset up front so a
        // rebuild never briefly shows a listing (or a status line) that
        // belongs to whichever fetch was outstanding, or already answered,
        // before this call.
        listings = List.of();
        visibleCount = 0;
        scrollOffset = 0;
        rowButtons.clear();
        tradeButtons.clear();
        statusMessage = "";
        statusIsError = false;
        inventorySellStatus = "";
        inventorySellIsError = false;
        // None of the three depend on the listing, so all are built
        // immediately — the player gets a working quantity toggle, sell-
        // source toggle and "Sell inventory" button the instant the tab
        // opens, rather than waiting on the fetch below for controls that
        // have nothing to do with it.
        buildQuantitySelector(screen);
        buildSellSourceSelector(screen);
        buildInventorySellButton(screen);
        fetchListing(screen.client());
    }

    /**
     * Dispatches the vault call {@link #build} used to make synchronously
     * before issue #46's second pass: fetches the shop's listing on {@link
     * #fetchExecutor} and, once the answer is in, applies it via {@link
     * #applyListing} on {@link #renderThreadExecutor} — the same
     * background-call/render-thread-continuation split {@link #dispatchTrade}
     * uses for the row trades.
     *
     * <p>{@code myGeneration} is what keeps a rebuild mid-fetch from
     * corrupting the row buttons — see the class javadoc's "Why a rebuild
     * mid-fetch cannot corrupt the row buttons" section for the full
     * reasoning, including why this does not need to be {@code static} the
     * way {@link #inFlight}/{@link #tradeButtons} are.
     *
     * <p>Package-private so {@code ShopTabTest} can drive it without a live
     * screen — same seam {@link #sell}/{@link #buy} provide for the trade
     * calls.
     */
    void fetchListing(VaultApiClient client) {
        int myGeneration = ++buildGeneration;
        listingsLoading = true;
        fetchExecutor.execute(() -> {
            List<VaultApiClient.ShopListing> fetched = null;
            String failure = null;
            try {
                fetched = client.getShopListing(GAME_ID);
            } catch (InterruptedException e) {
                // Re-assert rather than swallow, matching dispatchTrade's
                // identical comment — this thread is the shared fetch
                // executor's, so leaving the flag set is what lets it wind
                // down properly.
                Thread.currentThread().interrupt();
                failure = "Failed to load shop (interrupted).";
            } catch (Exception e) {
                failure = "Failed to load shop: " + e.getMessage();
            }
            List<VaultApiClient.ShopListing> finalFetched = fetched;
            String finalFailure = failure;
            renderThreadExecutor.execute(() -> applyListing(myGeneration, finalFetched, finalFailure));
        });
    }

    /**
     * Runs on the render thread. Applies a finished listing fetch — unless
     * {@link #build} (via {@link #fetchListing}) has since run again, in
     * which case {@code myGeneration} no longer matches {@link
     * #buildGeneration} and this answer is discarded as superseded; see the
     * class javadoc's "Why a rebuild mid-fetch cannot corrupt the row
     * buttons" section.
     */
    private void applyListing(int myGeneration, List<VaultApiClient.ShopListing> fetched, String failure) {
        if (myGeneration != buildGeneration) {
            return;
        }
        listingsLoading = false;
        if (failure != null) {
            listings = List.of();
            setStatus(failure, true);
        } else {
            listings = fetched;
            // Cleared on every success: a stale failure from an earlier tab
            // open would otherwise outlive it.
            statusMessage = "";
            statusIsError = false;
        }

        VaultScreen currentScreen = this.screen;
        // rowCapacity needs a real screen's height; a test that calls
        // fetchListing directly (screen still null) gets "show everything"
        // instead, so tests can assert against the fetched listings the same
        // way layoutForTests already lets them.
        int capacity = currentScreen != null ? rowCapacity(currentScreen.height) : listings.size();
        visibleCount = Math.min(listings.size(), capacity);
        // A re-layout that shrank the window (or a shop that came back shorter)
        // must not leave the view parked past the end of the list.
        scrollOffset = clampScroll(scrollOffset, listings.size(), visibleCount);
        if (currentScreen != null) {
            buildRows(currentScreen);
        }
    }

    /**
     * The one control that trades physical inventory rather than vault
     * contents. Rebuilt on every {@link #build} — like the quantity toggles and
     * the rows, and unlike before this fix. Two things can now leave a "Sell
     * inventory" button disabled: {@link #inventorySellInFlight} (a run is
     * genuinely still outstanding) and a run that sold something (waiting on
     * the player to notice, per the class javadoc). A rebuild — whether the
     * same instance's tab switch/resize or a fresh instance after a screen
     * close/reopen — has to reflect whichever of those is currently true
     * rather than assume the button always starts enabled. There is no stale
     * button to explicitly remove first, unlike {@link #buildRows} and
     * {@link #buildQuantitySelector}: {@code VaultScreen.rebuildWidgets}
     * clears the whole widget set before {@code build} runs, so the old one is
     * already gone by the time this is called.
     */
    private void buildInventorySellButton(VaultScreen screen) {
        Button button = Button.builder(
            Component.literal("Sell inventory"),
            // Button.OnPress hands back the button that was pressed, which is
            // how runInventorySell disables it after a run that sold something,
            // the same way ImportTab's does.
            this::startInventorySell
        ).bounds(
            inventorySellButtonLeft(),
            QUANTITY_SELECTOR_Y,
            INVENTORY_SELL_BUTTON_WIDTH,
            QUANTITY_BUTTON_HEIGHT
        ).build();
        // A run dispatched before this rebuild is still outstanding, so the
        // fresh button must come back disabled rather than clickable again —
        // see inventorySellInFlight.
        button.active = !inventorySellInFlight;
        currentInventorySellButton = button;
        screen.addRenderableWidget(button);
    }

    /**
     * Left edge of the sell-from-inventory button: clear of the quantity
     * toggles it shares a line with.
     *
     * <p>This and the four helpers below exist so {@code ShopTabTest} can check
     * the placement arithmetic without a live screen — the collisions that
     * matter here (the scrollbar gutter on the narrowest window, the first
     * listing row) are the kind that only show up when someone is actually
     * playing, which is exactly the kind of thing worth pinning in a test.
     */
    static int inventorySellButtonLeft() {
        return quantitySelectorRight() + INVENTORY_SELL_BUTTON_GAP;
    }

    static int inventorySellButtonRight() {
        return inventorySellButtonLeft() + INVENTORY_SELL_BUTTON_WIDTH;
    }

    /**
     * Multiplies a per-unit price by the selected quantity.
     * Package-private so tests can verify the multiplication without a live screen.
     * Both operands are {@code long} to match the trade API and avoid narrowing.
     */
    static long totalPrice(long unitPrice, long quantity) {
        return unitPrice * quantity;
    }

    /** Right edge of the last quantity toggle. */
    static int quantitySelectorRight() {
        return SELL_BUTTON_X
            + QUANTITY_OPTIONS.length * (QUANTITY_BUTTON_WIDTH + QUANTITY_BUTTON_GAP)
            - QUANTITY_BUTTON_GAP;
    }

    /** Bottom edge of the selector line, which the inventory button shares. */
    static int quantitySelectorBottom() {
        return QUANTITY_SELECTOR_Y + QUANTITY_BUTTON_HEIGHT;
    }

    static int rowStartY() {
        return ROW_START_Y;
    }

    /** Left edge of the scrollbar gutter for a given screen width. */
    static int scrollbarLeft(int screenWidth) {
        return ScrollWindow.left(screenWidth);
    }

    /**
     * Replaces the quantity toggle buttons with ones reflecting
     * {@link #selectedQuantity}. Called from {@link #build} and again from
     * {@link #selectQuantity} — the latter is what makes choosing x16 or x64
     * show up on the buttons immediately without a vault round-trip.
     */
    private void buildQuantitySelector(VaultScreen screen) {
        for (Button stale : quantityButtons) {
            screen.removeWidget(stale);
        }
        quantityButtons.clear();

        int x = SELL_BUTTON_X;
        for (long quantity : QUANTITY_OPTIONS) {
            Button button = Button.builder(Component.literal("x" + quantity), b -> selectQuantity(quantity))
                .bounds(x, QUANTITY_SELECTOR_Y, QUANTITY_BUTTON_WIDTH, QUANTITY_BUTTON_HEIGHT)
                .build();
            // The active quantity's button is disabled rather than relabelled —
            // the same "not a click that does anything right now" language the
            // row buttons use for an in-flight trade — so only the other two
            // remain pressable.
            button.active = quantity != selectedQuantity;
            quantityButtons.add(button);
            screen.addRenderableWidget(button);
            x += QUANTITY_BUTTON_WIDTH + QUANTITY_BUTTON_GAP;
        }
    }

    /**
     * Changes {@link #selectedQuantity} and redraws — the quantity selector for
     * its own new selection state, and the rows for their now-stale "Sell
     * 1"/"Buy 1" labels — without calling the vault. Package-private so
     * {@code ShopTabTest} can drive it without a live screen: when
     * {@link #screen} is {@code null} (a test that never called {@link #build})
     * this only updates the field, which is all {@link #sell} and {@link #buy}
     * read anyway.
     */
    void selectQuantity(long quantity) {
        if (quantity == selectedQuantity) {
            return;
        }
        selectedQuantity = quantity;
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            buildQuantitySelector(currentScreen);
            buildRows(currentScreen);
        }
    }

    /**
     * Replaces the sell-source toggle buttons with ones reflecting {@link
     * #sellSource} — {@link #buildQuantitySelector}'s sibling, same
     * two-buttons-one-disabled shape, on its own line below it. See the
     * class javadoc's Sell source section for why this control could not
     * share the quantity selector's line the way the "Sell inventory" button
     * does.
     */
    private void buildSellSourceSelector(VaultScreen screen) {
        for (Button stale : sellSourceButtons) {
            screen.removeWidget(stale);
        }
        sellSourceButtons.clear();

        int x = SELL_BUTTON_X;
        for (SellSource option : SellSource.values()) {
            Button button = Button.builder(Component.literal(option.label), b -> selectSellSource(option))
                .bounds(x, SELL_SOURCE_SELECTOR_Y, SELL_SOURCE_BUTTON_WIDTH, SELL_SOURCE_BUTTON_HEIGHT)
                .build();
            // Same "not a click that does anything right now" language as the
            // quantity selector: the active option is disabled, the other stays
            // pressable.
            button.active = option != sellSource;
            sellSourceButtons.add(button);
            screen.addRenderableWidget(button);
            x += SELL_SOURCE_BUTTON_WIDTH + SELL_SOURCE_BUTTON_GAP;
        }
    }

    /** Top edge of the sell-source toggle line. Package-private for {@code ShopTabTest}. */
    static int sellSourceSelectorY() {
        return SELL_SOURCE_SELECTOR_Y;
    }

    /** Right edge of the last sell-source toggle button. Package-private for {@code ShopTabTest}. */
    static int sellSourceSelectorRight() {
        return SELL_BUTTON_X
            + SellSource.values().length * (SELL_SOURCE_BUTTON_WIDTH + SELL_SOURCE_BUTTON_GAP)
            - SELL_SOURCE_BUTTON_GAP;
    }

    /** Bottom edge of the sell-source toggle line. Package-private for {@code ShopTabTest}. */
    static int sellSourceSelectorBottom() {
        return SELL_SOURCE_SELECTOR_Y + SELL_SOURCE_BUTTON_HEIGHT;
    }

    /**
     * Changes {@link #sellSource} and redraws just the toggle itself — unlike
     * {@link #selectQuantity}, nothing else on screen depends on which option
     * is selected: a row's "Sell N" label never mentions the source, only the
     * quantity, so there is no analogue of {@link #buildRows} to re-run here.
     * Package-private so {@code ShopTabTest} can drive it without a live
     * screen, the same seam {@link #selectQuantity} provides.
     */
    void selectSellSource(SellSource source) {
        if (source == sellSource) {
            return;
        }
        sellSource = source;
        VaultScreen currentScreen = this.screen;
        if (currentScreen != null) {
            buildSellSourceSelector(currentScreen);
        }
    }

    /**
     * Replaces the row buttons with the ones the current {@link #scrollOffset}
     * calls for. Called from {@link #applyListing} — where the removals are
     * usually no-ops, since the screen cleared its widget set before {@link
     * #build} kicked off the fetch that led here — and from every scroll that
     * moves the window, where they are not.
     */
    private void buildRows(VaultScreen screen) {
        for (Button stale : rowButtons) {
            screen.removeWidget(stale);
        }
        rowButtons.clear();
        // The buttons this map pointed at are no longer on the screen; only
        // inFlight carries over.
        tradeButtons.clear();

        int y = ROW_START_Y;
        for (VaultApiClient.ShopListing listing : visibleListings()) {
            String subcategory = listing.subcategory();
            addTradeButton(screen, SELL_KEY_PREFIX + subcategory, "Sell " + selectedQuantity, SELL_BUTTON_X, y,
                b -> onSellPressed(subcategory, b));
            addTradeButton(screen, BUY_KEY_PREFIX + subcategory, "Buy " + selectedQuantity, BUY_BUTTON_X, y,
                b -> onBuyPressed(subcategory, b));
            y += ROW_HEIGHT;
        }
    }

    private void addTradeButton(VaultScreen screen, String key, String label, int x, int y, Button.OnPress onPress) {
        Button button = Button.builder(Component.literal(label), onPress)
            .bounds(x, y, TRADE_BUTTON_WIDTH, TRADE_BUTTON_HEIGHT)
            .build();
        // A request dispatched before this rebuild is still running, so this row
        // must come back disabled rather than clickable again.
        button.active = !inFlight.contains(key);
        tradeButtons.put(key, button);
        rowButtons.add(button);
        screen.addRenderableWidget(button);
    }

    /**
     * The listings the current scroll position puts on screen. The one place
     * {@link #buildRows} and {@link #renderExtra} agree on which rows those are,
     * so a button and the label beside it can never describe different listings.
     *
     * <p>Package-private for {@code ShopTabTest}.
     */
    List<VaultApiClient.ShopListing> visibleListings() {
        return listings.subList(scrollOffset, scrollOffset + visibleCount);
    }

    /**
     * Rows that fit above the close button, less one kept back for the status
     * line so a full listing cannot push that text into the reserved strip.
     *
     * <p>Takes the height rather than the screen so {@code ShopTabTest} can check
     * the budget without a live game.
     */
    static int rowCapacity(int screenHeight) {
        int fits = (screenHeight - ROW_START_Y - BOTTOM_RESERVED) / ROW_HEIGHT;
        return Math.max(0, fits - 1);
    }

    /** Keeps the window inside the list: never negative, never past the last full page. */
    private static int clampScroll(int offset, int listingCount, int visibleCount) {
        return ScrollWindow.clamp(offset, listingCount, visibleCount);
    }

    /**
     * Moves the window by whole rows on a wheel turn. Returns whether the event
     * was consumed, so a shop that fits on screen leaves the wheel to whatever
     * else might want it.
     *
     * <p>Only the sign of {@code scrollY} is used: a mouse reports ±1 per notch
     * but a trackpad reports arbitrary fractions, and a fractional row has no
     * meaning when a row is a pair of buttons.
     */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY == 0) {
            return false;
        }
        int rows = scrollY > 0 ? -ScrollWindow.ROWS_PER_NOTCH : ScrollWindow.ROWS_PER_NOTCH;
        int target = clampScroll(scrollOffset + rows, listings.size(), visibleCount);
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
     * Height of the scrollbar thumb: the visible fraction of the list, floored so
     * a very long shop still draws something, and capped at the track so the
     * floor cannot push it past the end.
     */
    static int scrollThumbHeight(int trackHeight, int visibleCount, int listingCount) {
        return ScrollWindow.thumbHeight(trackHeight, visibleCount, listingCount);
    }

    /**
     * How far below the top of the track the thumb sits: the scroll position as a
     * fraction of the reachable offsets, over the travel the thumb leaves free.
     */
    static int scrollThumbOffset(int trackHeight, int thumbHeight, int scrollOffset, int visibleCount, int listingCount) {
        return ScrollWindow.thumbOffset(trackHeight, thumbHeight, scrollOffset, visibleCount, listingCount);
    }

    /**
     * Reads {@link #sellSource} once, at the moment of the click, and sends
     * this row's Sell down whichever of the two completely different paths
     * it names — see the class javadoc's Sell source section. Buy has no
     * such branch; {@link #onBuyPressed} beside this method is unchanged.
     */
    private void onSellPressed(String subcategory, Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        if (sellSource == SellSource.INVENTORY) {
            sellRowFromInventory(currentScreen, subcategory, button);
        } else {
            sell(currentScreen.client(), subcategory, button);
        }
    }

    private void onBuyPressed(String subcategory, Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        buy(currentScreen.client(), subcategory, button);
    }

    /**
     * Package-private so {@code ShopTabTest} can drive a trade without a live
     * screen. Reads {@link #selectedQuantity} once, into a local, so the status
     * strings and the trade call agree even though the field could in
     * principle change before the request completes — a rebuild moves the
     * <em>next</em> click's quantity, never a request already dispatched.
     */
    void sell(VaultApiClient client, String subcategory, Button button) {
        long quantity = selectedQuantity;
        dispatchTrade(client, SELL_KEY_PREFIX + subcategory, button,
            "Selling " + quantity + " " + subcategory + "...",
            "Sold " + quantity + " " + subcategory + ".",
            "Sell failed",
            c -> c.sellShopItem(GAME_ID, subcategory, quantity));
    }

    /** Package-private so {@code ShopTabTest} can drive a trade without a live screen. */
    void buy(VaultApiClient client, String subcategory, Button button) {
        long quantity = selectedQuantity;
        dispatchTrade(client, BUY_KEY_PREFIX + subcategory, button,
            "Buying " + quantity + " " + subcategory + "...",
            "Bought " + quantity + " " + subcategory + ". Claim it from the Checkout tab.",
            "Buy failed",
            c -> c.buyShopItem(GAME_ID, subcategory, quantity));
    }

    /**
     * The listing entry for {@code subcategory}, or {@code null} if {@link
     * #listings} has none (or the vault could not resolve a native item id
     * for it — see {@link VaultApiClient.ShopListing#nativeItemId}'s own
     * javadoc). A linear scan, not a map: {@link #listings} is a shop's worth
     * of rows (tens, not thousands), and this only runs once per row Sell
     * click, so there is nothing here worth indexing. Package-private so
     * {@code ShopTabTest} can drive it directly against {@link
     * #layoutForTests}'s listing set.
     */
    String nativeItemIdFor(String subcategory) {
        for (VaultApiClient.ShopListing listing : listings) {
            if (listing.subcategory().equals(subcategory)) {
                return listing.nativeItemId();
            }
        }
        return null;
    }

    /** Whether the loaded listing pays anything, the rule {@link #sellListedFromInventory} applies too. */
    boolean shopPaysFor(String subcategory) {
        for (VaultApiClient.ShopListing listing : listings) {
            if (listing.subcategory().equals(subcategory)) {
                return listing.sellPrice() > 0;
            }
        }
        return false;
    }

    /**
     * Production entry point for a row Sell click while {@link #sellSource}
     * is {@link SellSource#INVENTORY}. Everything that needs a live game —
     * the player, the inventory scan, the removal/reduce-and-confirm command
     * — lives here, so the dispatch loop itself ({@link
     * #sellRowFromInventory(VaultApiClient, String, long, List,
     * ConfirmingStackAdjuster, Button, Consumer)} below) stays drivable from a unit
     * test, the same production/testable split {@link #runInventorySell} and
     * {@link #sellFromInventory} already use for the bulk button.
     *
     * <p>Four ways this can fail before ever reaching the vault, all reported
     * on the row-trade status line rather than the "Sell inventory" line
     * beside it, since this <em>is</em> a row trade as far as the player is
     * concerned: no player in the world (mirrors {@link #runInventorySell}'s
     * own guard), no gamemaster permission (issue #76 — mirrors {@link
     * #runInventorySell}'s own gate, and {@code ImportTab.runImport}'s and
     * {@code CheckoutTab.claim}'s before it), a listing that pays nothing, and
     * a listing whose native item
     * id the vault could not resolve (mirrors {@link #dispatchTrade}'s
     * status-line convention for a rejected trade, just decided locally
     * instead of by the vault).
     *
     * <p>The {@link ConfirmingStackAdjuster} built here is issue #58's fix,
     * wrapped in issues #76/#78's read-back confirmation: a slot whose whole
     * stack would be consumed goes through {@link
     * InventoryScanner#removeImportedStackAndConfirm} exactly as before, but a
     * slot left with a remainder goes through {@link
     * InventoryScanner#reduceImportedStackAndConfirm} instead of losing that
     * remainder to a full clear.
     */
    private void sellRowFromInventory(VaultScreen currentScreen, String subcategory, Button button) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            // Not reachable through the in-game keybind, but VaultScreen makes
            // no hard guarantee it was opened from a world.
            setStatus("No player in world — nothing to sell.", true);
            return;
        }
        // Issue #76: gated the same way ImportTab.runImport and CheckoutTab.claim
        // already are for the same reason — the removal/reduce command this
        // dispatches is gated server-side at Commands.LEVEL_GAMEMASTERS, so a
        // player without it would otherwise get exactly the silent-failure
        // shape issues #76/#78's confirmation exists to detect, for no reason:
        // the answer is already knowable before sending anything.
        if (!PermissionGate.hasGamemasterPermission(player.permissions())) {
            setStatus("Insufficient permission to sell from inventory — this requires cheats enabled "
                + "(singleplayer) or operator status (server).", true);
            return;
        }
        if (!shopPaysFor(subcategory)) {
            setStatus("The shop does not buy " + subcategory + ", so nothing was sold.", true);
            return;
        }
        String nativeItemId = nativeItemIdFor(subcategory);
        if (nativeItemId == null || nativeItemId.isEmpty()) {
            setStatus("Sell failed: " + subcategory + " has no matching in-game item.", true);
            return;
        }
        boolean useNamespacedCommands = currentScreen.linkManager().useNamespacedCommands();
        List<InventoryScanner.ScannedStack> matching = InventoryScanner.scanForImport(player).stream()
            .filter(stack -> nativeItemId.equals(stack.item().nativeItemId()))
            .filter(stack -> !StackRules.isWornSlot(stack.slotIndex()))
            .toList();
        IntegratedServer server = WorldSave.hostedServer();
        HeldRemovals held = new HeldRemovals(currentScreen.client()::holdItem, tradeExecutor, renderThreadExecutor);
        sellPlainStacksFromInventory(currentScreen.client(), subcategory, selectedQuantity, matching,
            new ConfirmingStackAdjuster() {
                @Override
                public String unconfirmedNote() {
                    return held.note();
                }

                @Override
                public boolean playerStillHere() {
                    return InventoryScanner.isLivingPlayer(player);
                }

                @Override
                public boolean saveWorld() {
                    return WorldSave.saveAndWait(server);
                }

                @Override
                public boolean savesWorld() {
                    return server != null;
                }

                @Override
                public void adjustAndConfirm(
                    InventoryScanner.ScannedStack stack, long remainingQuantity, Consumer<Boolean> onConfirmed
                ) {
                    if (!InventoryScanner.slotStillHolds(player, stack.slotIndex(), stack.item())) {
                        held.notRemoved(onConfirmed);
                    } else if (remainingQuantity <= 0) {
                        InventoryScanner.removeImportedStackAndConfirm(
                            player, stack.slotIndex(), useNamespacedCommands, confirmScheduler, renderThreadExecutor,
                            outcome -> held.settle(outcome, stack.item(), onConfirmed));
                    } else {
                        InventoryScanner.reduceImportedStackAndConfirm(
                            player, stack.slotIndex(), stack.item(), remainingQuantity, useNamespacedCommands,
                            confirmScheduler, renderThreadExecutor,
                            outcome -> held.settle(outcome, HeldRemovals.withQuantity(stack.item(),
                                stack.item().quantity() - remainingQuantity), onConfirmed));
                    }
                }
            },
            button, result -> { });
    }

    /**
     * Sells a row from the matching stacks that are neither enchanted nor carry
     * data the vault does not keep. The shop pays the same list price either way,
     * so enchanted stacks are kept and the player is told how many.
     */
    void sellPlainStacksFromInventory(
        VaultApiClient client,
        String subcategory,
        long targetQuantity,
        List<InventoryScanner.ScannedStack> matchingStacks,
        ConfirmingStackAdjuster adjustStack,
        Button button,
        Consumer<RowSellResult> onComplete
    ) {
        List<InventoryScanner.ScannedStack> plain = matchingStacks.stream()
            .filter(stack -> !InventoryScanner.isEnchanted(stack))
            .filter(stack -> stack.dataNotKept() == null)
            .toList();
        long enchanted = matchingStacks.stream().filter(InventoryScanner::isEnchanted).count();
        if (plain.isEmpty() && enchanted > 0) {
            setStatus("Nothing sold. Kept " + enchanted + " enchanted stack(s) of " + subcategory + ".", true);
            onComplete.accept(new RowSellResult(0, false, null));
            return;
        }
        sellRowFromInventory(client, subcategory, targetQuantity, plain, adjustStack, button, result -> {
            if (enchanted > 0) {
                setStatus(statusMessage + " Kept " + enchanted + " enchanted stack(s).", statusIsError);
            }
            onComplete.accept(result);
        });
    }

    /**
     * What one row Inventory-mode sell did. {@code reachedTarget} is {@code
     * true} once {@code soldQuantity} meets or exceeds the quantity that was
     * asked for — it can only fall short of the target when the matching
     * stacks ran out first, since anything else ({@code abortReason} set)
     * stops the run outright rather than leaving it merely short.
     */
    record RowSellResult(long soldQuantity, boolean reachedTarget, String abortReason) {}

    /**
     * Sells matching stacks, one request at a time, until the running total
     * reaches exactly {@code targetQuantity} or the matching stacks run out.
     * Issue #58 fixed this from "up to {@link #selectedQuantity}" (per the
     * original #57 brief) to exactly that quantity: the previous version
     * could only ever sell and remove whole stacks, because {@link
     * InventoryScanner#removeImportedStack} can only clear a whole slot, so
     * selling x1 against a stack of 9 sold and removed all 9. {@link
     * InventoryScanner#reduceImportedStack} closes that gap — see its own
     * javadoc for the command grammar this now relies on — so the stack that
     * reaches the target is sold (and the vault charged) for only the amount
     * still needed, with the remainder replaced in place rather than
     * destroyed. Two whole 32-stacks summing to exactly a x64 request still
     * works exactly as it did before that fix — see {@link
     * #dispatchRowSellStack} for how the per-stack amount is computed, which
     * is what makes both the old whole-stack-spanning case and the
     * partial-final-stack case fall out of the same arithmetic rather than
     * needing separate paths.
     *
     * <h2>The fix (issues #76/#78)</h2>
     *
     * <p>Before this fix, {@link #dispatchRowSellStack} sold first and only
     * adjusted the physical stack after a confirmed 200 — so a removal/reduce
     * command that silently failed left the player holding the physical item
     * <em>and</em> the vault's payment for it. {@code adjustStack} (in
     * production, wrapping {@link InventoryScanner#removeImportedStackAndConfirm}/
     * {@link InventoryScanner#reduceImportedStackAndConfirm}) is now called
     * <em>before</em> the vault, and {@link #dispatchRowSellStack} only calls
     * {@link #sellDirectItem} once that confirms — see {@link
     * #sellFromInventory}'s javadoc for the full reasoning shared with the
     * bulk button, including the residual once-confirmed-then-vault-fails
     * loss case this reordering cannot fully close.
     *
     * <p>One consequence of the reorder: a stack whose removal cannot be
     * confirmed is skipped (nothing was credited, so it is safe to move on to
     * the next matching stack). Any failure of the sale <em>after</em> a
     * confirmed removal/reduce, a 400 included, is reported as a loss for that
     * portion and ends the run: every matching stack is the same item, so the
     * vault would refuse the next one too and that one would be lost as well.
     *
     * <p>Shares {@link #inFlight}/{@link #tradeButtons} with {@link
     * #dispatchTrade} under the row's ordinary {@code sell:<subcategory>}
     * key — this <em>is</em> that row's Sell action, just fulfilled a
     * different way, so it must occupy the same one-outstanding-request slot
     * a Vault-mode sell would, and reports on the same {@link #statusMessage}
     * line rather than {@link #inventorySellStatus}, which is reserved for
     * the separate "Sell inventory" bulk button beside it.
     *
     * <p>An empty {@code matchingStacks} — the player has none of this item —
     * is answered immediately with no vault round trip, {@link #inFlight}
     * left untouched, and the button never disabled: nothing here can change
     * without a fresh inventory scan, so there is nothing to wait on.
     *
     * <h2>Shared guard with the bulk button (race-fix Finding 2)</h2>
     *
     * <p>{@link #inFlight}'s {@code sell:<subcategory>} key only ever stopped
     * two attempts at <em>this row</em> from overlapping; it says nothing
     * about the bulk "Sell inventory" button, which scans and mutates the
     * same live inventory independently and — like this method — only ever
     * calls the vault after its own, purely state-based removal confirmation.
     * A player who clicks bulk sell and then, while it is still working
     * through the inventory, clicks a row's Inventory-mode Sell for an item
     * the bulk run has not reached yet can have both chains target the same
     * physical slot; each can independently observe "confirmed" and each
     * independently call the vault for it. {@link #inventorySellInFlight} —
     * originally only the bulk button's own flag, now shared by both paths —
     * closes that: this method refuses to dispatch anything while it is
     * already set, with a clear status message rather than a silent no-op,
     * and sets it itself (after the {@link #inFlight} check above, so a
     * losing race here never leaves it stuck set) for the duration of its own
     * run, clearing it in {@link #finishRowSell} the same way {@link
     * #finishInventorySell} always has for the bulk path.
     *
     * <p>This is a coarser lock than a per-slot one — it also blocks pairs
     * that would not actually have collided, e.g. a row sell for an item type
     * the bulk run's remaining stacks do not even include. That is a
     * deliberate trade-off, not an oversight: a per-slot lock would need to
     * know, ahead of time, every slot the bulk run's <em>remaining</em>
     * un-scanned inventory might still touch, which is not knowable until
     * each stack's own removal actually confirms — building that correctly is
     * meaningfully harder than this one shared boolean, and getting it wrong
     * would silently reopen exactly the duplication window this fix exists to
     * close. The two Inventory-mode paths are not something a player needs to
     * run concurrently in practice, so the (small, honestly-reported) cost of
     * over-blocking is worth it here.
     */
    void sellRowFromInventory(
        VaultApiClient client,
        String subcategory,
        long targetQuantity,
        List<InventoryScanner.ScannedStack> matchingStacks,
        ConfirmingStackAdjuster adjustStack,
        Button button,
        Consumer<RowSellResult> onComplete
    ) {
        if (ServerGateway.active()) {
            setStatus(ServerGateway.USE_SERVER, true);
            onComplete.accept(new RowSellResult(0, false, ServerGateway.USE_SERVER));
            return;
        }
        if (matchingStacks.isEmpty()) {
            setStatus("You don't have any " + subcategory + " in your inventory to sell.", true);
            onComplete.accept(new RowSellResult(0, false, null));
            return;
        }
        if (inventorySellInFlight) {
            // Race-fix Finding 2: the bulk "Sell inventory" run (or another
            // row's Inventory-mode sell) is still outstanding and may not yet
            // have reached every slot this scan matched — see this method's
            // own javadoc for why one shared, coarser flag is the safe answer
            // here rather than trying to reason per-slot about a run that has
            // not finished scanning yet. Reported plainly rather than as a
            // silent no-op, since a player who clicked expecting something to
            // happen deserves to know why nothing did.
            setStatus("The bulk \"Sell inventory\" run is still in progress — wait for it to finish before "
                + "selling " + subcategory + " from inventory.", true);
            return;
        }
        String key = SELL_KEY_PREFIX + subcategory;
        if (!inFlight.add(key)) {
            // Already running for this row — a Vault-mode sell, an earlier
            // Inventory-mode sell, or a stale one from a since-discarded
            // instance. Not reachable by clicking, mirroring dispatchTrade's
            // identical guard and identical reasoning for why it is here as
            // enforcement rather than a hope.
            return;
        }
        String busy = InventoryBusy.running();
        if (busy != null) {
            inFlight.remove(key);
            setStatus(InventoryBusy.waitMessage(busy), true);
            return;
        }
        inventorySellInFlight = true;
        button.active = false;
        setStatus("Selling up to " + targetQuantity + " " + subcategory + " from inventory...", false);
        dispatchRowSellStack(client, key, subcategory, matchingStacks, 0, targetQuantity, 0, adjustStack, button,
            new ArrayList<>(), onComplete);
    }

    /**
     * Confirms {@code matchingStacks.get(index)}'s removal/reduction for
     * exactly as much as is still needed — {@code Math.min(stack.item().quantity(),
     * targetQuantity - soldQuantity)}, issue #58's fix — and only once that
     * confirms does it call {@link #sellDirectItem} on {@link #tradeExecutor},
     * reconcile on {@link #renderThreadExecutor}, and — if neither stop
     * condition below has been met — dispatch {@code index + 1} from inside
     * that same continuation. Reads as recursion but never grows the call
     * stack in production, the same shape {@link #dispatchInventorySellStack}
     * uses: a real {@link ConfirmingStackAdjuster} always hands its callback
     * to an {@link Executor} rather than invoking it inline.
     *
     * <p>{@code amountToSell} is capped at the stack's own quantity, so a
     * stack smaller than what is still needed still sells (and is removed)
     * in full — the existing multi-stack-spanning behaviour is unchanged.
     * When it is not capped — the stack covers the rest of the target —
     * {@code amountToSell} is strictly less than {@code stack.item().quantity()}
     * and the resulting {@code remainingQuantity} passed to {@code
     * adjustStack} is positive, taking the reduce-in-place path rather than
     * the whole-slot-clear one. The boundary case — the stack's quantity
     * exactly equals what is still needed — lands {@code remainingQuantity}
     * at exactly 0, which {@link #sellRowFromInventory(VaultScreen, String,
     * Button)}'s {@link ConfirmingStackAdjuster} treats identically to "sold
     * the whole stack": a plain {@link InventoryScanner#removeImportedStackAndConfirm}
     * clear, not a reduce-to-zero, since {@code with <item> 0} is not legal
     * grammar (the command's {@code count} argument is {@code integer(1, 99)}
     * — see {@link InventoryScanner#reduceImportedStack}'s javadoc) and would
     * be pointless even if it were.
     *
     * <p>The other thing this checks that the bulk loop does not:
     * {@code soldQuantity >= targetQuantity}, which ends the run as soon as
     * enough has been sold rather than only once the list itself is
     * exhausted. Because {@code amountToSell} is capped at exactly what is
     * still needed, {@code soldQuantity} can only ever reach {@code
     * targetQuantity} precisely, never overshoot it.
     */
    private void dispatchRowSellStack(
        VaultApiClient client,
        String key,
        String subcategory,
        List<InventoryScanner.ScannedStack> matchingStacks,
        int index,
        long targetQuantity,
        long soldQuantity,
        ConfirmingStackAdjuster adjustStack,
        Button button,
        List<String> lossNotes,
        Consumer<RowSellResult> onComplete
    ) {
        if (index >= matchingStacks.size() || soldQuantity >= targetQuantity) {
            finishRowSell(key, button, subcategory, soldQuantity, targetQuantity, lossNotes, null, onComplete);
            return;
        }
        if (!adjustStack.playerStillHere()) {
            finishRowSell(key, button, subcategory, soldQuantity, targetQuantity, lossNotes,
                RemovalContext.PLAYER_LEFT, onComplete);
            return;
        }
        InventoryScanner.ScannedStack stack = matchingStacks.get(index);
        long amountToSell = Math.min(stack.item().quantity(), targetQuantity - soldQuantity);
        long remainingQuantity = stack.item().quantity() - amountToSell;

        adjustStack.adjustAndConfirm(stack, remainingQuantity, confirmed -> {
            if (!confirmed) {
                // The read-back never matched the expected post-command state:
                // nothing was actually removed/reduced, so this stack is safe to
                // skip — the same "leave it exactly where it is" treatment a 400
                // used to get before this fix, just detected a different way.
                // If it may be gone after all, stop: the next stack would be
                // sold on top of it.
                String note = adjustStack.unconfirmedNote();
                if (note != null) {
                    lossNotes.add(note);
                    finishRowSell(key, button, subcategory, soldQuantity, targetQuantity, lossNotes,
                        "a removal could not be confirmed", onComplete);
                    return;
                }
                dispatchRowSellStack(client, key, subcategory, matchingStacks, index + 1, targetQuantity,
                    soldQuantity, adjustStack, button, lossNotes, onComplete);
                return;
            }
            tradeExecutor.execute(() -> {
                boolean sold = false;
                boolean saved = adjustStack.saveWorld();
                String failureReason = null;
                PendingRequests pending = PendingRequests.INSTANCE;
                String requestKey = VaultApiClient.newRequestKey();
                try {
                    if (saved && adjustStack.savesWorld()) {
                        pending.keep(client, PendingRequests.Kind.SELL,
                            saleOf(stack.item().nativeItemId(), amountToSell), requestKey);
                    }
                    client.sellDirectItem(GAME_ID, stack.item().nativeItemId(), amountToSell, requestKey);
                    sold = true;
                } catch (VaultApiClient.VaultApiException e) {
                    if (PendingRequests.isFinalRefusal(e)) {
                        pending.settle(requestKey);
                    }
                    failureReason = String.valueOf(e.getMessage());
                } catch (InterruptedException e) {
                    // Re-assert rather than swallow, matching the rest of this
                    // package: this thread is the shared trade executor's, so
                    // leaving the flag set is what lets it wind down properly.
                    Thread.currentThread().interrupt();
                    failureReason = "interrupted";
                } catch (Exception e) {
                    failureReason = String.valueOf(e.getMessage());
                }
                if (sold) {
                    pending.settle(requestKey);
                }
                // False once settled, here or by the refusal above.
                boolean waiting = pending.release(requestKey);

                boolean finalSold = sold;
                String finalFailureReason = failureReason;
                renderThreadExecutor.execute(() -> {
                    if (waiting) {
                        lossNotes.add("removed " + amountToSell + " " + subcategory
                            + " from your inventory, but the vault did not take the sale yet — it is saved and "
                            + "will be sent again automatically");
                        finishRowSell(key, button, subcategory, soldQuantity, targetQuantity, lossNotes,
                            finalFailureReason, onComplete);
                        return;
                    }
                    if (finalSold && !saved) {
                        finishRowSell(key, button, subcategory, soldQuantity + amountToSell, targetQuantity,
                            lossNotes, RemovalContext.NOT_SAVED, onComplete);
                        return;
                    }
                    if (finalSold) {
                        dispatchRowSellStack(client, key, subcategory, matchingStacks, index + 1, targetQuantity,
                            soldQuantity + amountToSell, adjustStack, button, lossNotes, onComplete);
                        return;
                    }
                    // The removal/reduce was already confirmed — the item (or
                    // this much of it) is physically gone — and the vault still
                    // refused the sale. Unlike the pre-fix world this is now a
                    // real loss, not a safe no-op.
                    String lossNote = "removed " + amountToSell + " " + subcategory
                        + " from your inventory, but the vault did not accept the sale ("
                        + finalFailureReason + ") — that portion may be lost, please report this";
                    // Every matching stack is the same item, so the next one
                    // would be refused, and lost, the same way.
                    lossNotes.add(lossNote);
                    finishRowSell(key, button, subcategory, soldQuantity, targetQuantity, lossNotes,
                        finalFailureReason, onComplete);
                });
            });
        });
    }

    /**
     * Runs on the render thread exactly once per row Inventory-mode sell,
     * whether it reached its target, ran out of matching stacks first, or
     * aborted. Mirrors {@link #finishTrade}'s re-enable rule — {@link
     * #tradeButtons} wins over the captured button, for the identical
     * rebuild-mid-flight reason — rather than {@link #finishInventorySell}'s
     * "stays disabled if anything sold" rule: unlike the bulk button, a row's
     * button is always safe to re-enable once this returns, because {@link
     * #inFlight} (not the button's own {@code active} flag) is what stops a
     * second click on <em>this</em> row from landing while one is still
     * outstanding, exactly as it already does for a Vault-mode sell.
     *
     * @param lossNotes issues #76/#78: what was removed or reduced without the
     *                   vault then accepting the sale
     * @param abortReason non-null when the run stopped early: the vault refused
     *                     or failed, the world could not be saved, or the
     *                     player left
     */
    private void finishRowSell(
        String key,
        Button pressed,
        String subcategory,
        long soldQuantity,
        long targetQuantity,
        List<String> lossNotes,
        String abortReason,
        Consumer<RowSellResult> onComplete
    ) {
        inFlight.remove(key);
        // Race-fix Finding 2: clears the shared guard sellRowFromInventory set
        // before dispatching — see its javadoc and inventorySellInFlight's own.
        // Only one of the two Inventory-mode paths can ever be running at a
        // time (each checks-and-sets this before touching inFlight/dispatching
        // anything), so it is always this run's own flag being cleared here,
        // never another's.
        inventorySellInFlight = false;
        tradeButtons.getOrDefault(key, pressed).active = true;

        boolean reachedTarget = soldQuantity >= targetQuantity;
        String message;
        if (reachedTarget) {
            message = "Sold " + soldQuantity + " " + subcategory + " from your inventory.";
        } else {
            message = "Sold " + soldQuantity + " of " + targetQuantity + " " + subcategory
                + " from your inventory" + (abortReason == null ? " (that's all you had)." : ".");
        }
        if (!lossNotes.isEmpty()) {
            message += " " + String.join(" ", lossNotes);
        }
        boolean isError = abortReason != null || !lossNotes.isEmpty();
        if (abortReason != null) {
            message += " Stopped early: " + abortReason;
        }
        setStatus(message, isError);
        onComplete.accept(new RowSellResult(soldQuantity, reachedTarget, abortReason));
    }

    /**
     * What one sell-from-inventory run did. {@code abortReason} is null when
     * the run reached the end of the inventory, which is the only case where
     * {@code skippedCount} can be read as "and that was everything else".
     *
     * @param skippedCount stacks whose removal could not be confirmed —
     *                      nothing was sent to the vault, so these survive
     * @param lostCount issues #76/#78: stacks whose removal <em>was</em>
     *                  confirmed but the vault then refused an ordinary
     *                  (400) sale — these are genuinely gone, distinct from
     *                  {@code skippedCount}'s survivors
     */
    record InventorySellResult(int soldCount, int skippedCount, int lostCount, String abortReason) {}

    /** What "Sell inventory" does: re-reads the shop, then sells for the same player. */
    private void startInventorySell(Button button) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        LocalPlayer player = Minecraft.getInstance().player;
        withCurrentListings(currentScreen.client(), button, current -> {
            if (Minecraft.getInstance().player != player) {
                setInventorySellStatus("You left the world or died, so nothing was sold.", true);
                return;
            }
            runInventorySell(button, current);
        });
    }

    /**
     * Fetches what the shop buys now and passes it to {@code next} on the render
     * thread. The listings on screen date from when the tab was opened, and a
     * stack is removed before the vault can refuse it. If the fetch fails or the
     * tab has been rebuilt since, {@code next} is not called.
     */
    void withCurrentListings(
        VaultApiClient client, Button button, Consumer<List<VaultApiClient.ShopListing>> next
    ) {
        int myGeneration = buildGeneration;
        button.active = false;
        setInventorySellStatus("Checking what the shop buys...", false);
        fetchExecutor.execute(() -> {
            List<VaultApiClient.ShopListing> fetched = null;
            String failure = null;
            try {
                fetched = client.getShopListing(GAME_ID);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failure = "interrupted";
            } catch (Exception e) {
                failure = String.valueOf(e.getMessage());
            }
            List<VaultApiClient.ShopListing> current = fetched;
            String finalFailure = failure;
            renderThreadExecutor.execute(() -> {
                if (myGeneration != buildGeneration) {
                    return;
                }
                button.active = !inventorySellInFlight;
                String busy = InventoryBusy.running();
                if (busy != null) {
                    setInventorySellStatus(InventoryBusy.waitMessage(busy), true);
                } else if (finalFailure != null) {
                    setInventorySellStatus(
                        "Could not check what the shop buys, so nothing was sold: " + finalFailure, true);
                } else {
                    next.accept(current);
                }
            });
        });
    }

    /**
     * Scans the player's inventory and hands the whole thing to
     * {@link #sellFromInventory}. The production half of the pair: everything
     * that needs a live game — the player, the scan, the removal command —
     * lives here, so the loop itself stays drivable from a unit test.
     *
     * <p>Re-scans rather than reusing anything from {@link #build}, for the
     * reason {@link ImportTab#runImport} spells out: a snapshot taken when the
     * tab was opened may already be stale by the time the player clicks.
     */
    private void runInventorySell(Button button, List<VaultApiClient.ShopListing> current) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            // Not reachable through the in-game keybind, but VaultScreen makes
            // no hard guarantee it was opened from a world.
            setInventorySellStatus("No player in world — nothing to sell.", true);
            return;
        }
        // Issue #76: gated the same way ImportTab.runImport and CheckoutTab.claim
        // already are, and for the identical reason — see sellRowFromInventory's
        // own comment on its matching gate just above.
        if (!PermissionGate.hasGamemasterPermission(player.permissions())) {
            setInventorySellStatus("Insufficient permission to sell from inventory — this requires cheats "
                + "enabled (singleplayer) or operator status (server).", true);
            return;
        }
        boolean useNamespacedCommands = currentScreen.linkManager().useNamespacedCommands();
        List<InventoryScanner.ScannedStack> scanned = InventoryScanner.scanForImport(player);
        Map<Integer, VaultApiClient.ImportItem> expected = new HashMap<>();
        for (InventoryScanner.ScannedStack stack : scanned) {
            expected.put(stack.slotIndex(), stack.item());
        }
        IntegratedServer server = WorldSave.hostedServer();
        HeldRemovals held = new HeldRemovals(currentScreen.client()::holdItem, tradeExecutor, renderThreadExecutor);
        sellListedFromInventory(currentScreen.client(), current, scanned, new ConfirmingRemover() {
            @Override
            public String unconfirmedNote() {
                return held.note();
            }

            @Override
            public boolean playerStillHere() {
                return InventoryScanner.isLivingPlayer(player);
            }

            @Override
            public boolean saveWorld() {
                return WorldSave.saveAndWait(server);
            }

            @Override
            public boolean savesWorld() {
                return server != null;
            }

            @Override
            public void removeAndConfirm(int slotIndex, Consumer<Boolean> onConfirmed) {
                // The run takes a while, and an emptied slot reads as a
                // confirmed removal even if the player moved the stack.
                if (!InventoryScanner.slotStillHolds(player, slotIndex, expected.get(slotIndex))) {
                    held.notRemoved(onConfirmed);
                    return;
                }
                InventoryScanner.removeImportedStackAndConfirm(
                    player, slotIndex, useNamespacedCommands, confirmScheduler, renderThreadExecutor,
                    outcome -> held.settle(outcome, expected.get(slotIndex), onConfirmed));
            }
        }, button, result -> { });
    }

    /** The run below, against the listings this tab has loaded. */
    void sellListedFromInventory(
        VaultApiClient client,
        List<InventoryScanner.ScannedStack> scanned,
        ConfirmingRemover remover,
        Button button,
        Consumer<InventorySellResult> onComplete
    ) {
        sellListedFromInventory(
            client, listingsLoading ? List.of() : listings, scanned, remover, button, onComplete);
    }

    /**
     * Sells only what {@code current} buys. A stack is removed before the
     * vault is asked, so anything the shop would refuse has to be left out here.
     * Worn equipment and enchanted stacks are never sold. With no listings,
     * nothing is.
     */
    void sellListedFromInventory(
        VaultApiClient client,
        List<VaultApiClient.ShopListing> current,
        List<InventoryScanner.ScannedStack> scanned,
        ConfirmingRemover remover,
        Button button,
        Consumer<InventorySellResult> onComplete
    ) {
        if (current.isEmpty()) {
            setInventorySellStatus("The shop's listings are not loaded, so nothing was sold.", true);
            return;
        }
        Set<String> bought = new HashSet<>();
        for (VaultApiClient.ShopListing listing : current) {
            if (listing.nativeItemId() != null && listing.sellPrice() > 0) {
                bought.add(listing.nativeItemId());
            }
        }
        List<InventoryScanner.ScannedStack> sellable = new ArrayList<>();
        int notBought = 0;
        int carriesData = 0;
        int enchantedCount = 0;
        for (InventoryScanner.ScannedStack stack : scanned) {
            if (StackRules.isWornSlot(stack.slotIndex())) {
                continue;
            }
            if (!bought.contains(stack.item().nativeItemId())) {
                notBought++;
            } else if (InventoryScanner.isEnchanted(stack)) {
                enchantedCount++;
            } else if (stack.dataNotKept() != null) {
                carriesData++;
            } else {
                sellable.add(stack);
            }
        }
        int left = notBought;
        int kept = carriesData;
        int enchanted = enchantedCount;
        sellFromInventory(client, sellable, remover, button, result -> {
            if (left > 0) {
                setInventorySellStatus(
                    inventorySellStatus + " Left " + left + " stack(s) the shop does not buy.", inventorySellIsError);
            }
            if (kept > 0) {
                setInventorySellStatus(
                    inventorySellStatus + " Left " + kept + " stack(s) with a name, trim or other data.",
                    inventorySellIsError);
            }
            if (enchanted > 0) {
                setInventorySellStatus(
                    inventorySellStatus + " Kept " + enchanted + " enchanted stack(s).", inventorySellIsError);
            }
            onComplete.accept(result);
        });
    }

    /**
     * Production entry point: fires the run and has nothing further to do with
     * how it finishes. The status line and the button state the player sees
     * are both applied from inside the run itself, on the render thread, by
     * the time a result would be available — see the five-argument overload
     * below, which this delegates to with a no-op completion callback.
     */
    void sellFromInventory(
        VaultApiClient client,
        List<InventoryScanner.ScannedStack> scanned,
        ConfirmingRemover remover,
        Button button
    ) {
        sellFromInventory(client, scanned, remover, button, result -> { });
    }

    /**
     * Sells each scanned stack outright, one request at a time, only ever
     * removing a stack whose removal has itself been confirmed.
     *
     * <h2>Why one request per stack</h2>
     *
     * <p>The same reason {@link ImportTab} sends one item at a time, in its
     * sharper form: the answer to "did this stack sell?" decides whether to
     * destroy a real item the player owns. A batched call would come back
     * saying how many stacks sold without saying <em>which</em> — and an
     * inventory routinely holds several stacks of the same item, so there
     * would be nothing to match a refusal back to a slot. One request per
     * stack makes the answer unambiguous by construction: a 200 refers to the
     * one stack that was sent, and nothing else is ever removed.
     *
     * <h2>The fix (issues #76/#78)</h2>
     *
     * <p>Before this fix, a stack was sold first and removed only after a
     * confirmed 200 — so a removal command that silently failed (a permission
     * gap, or a command a server plugin shadows; see {@code InventoryScanner}'s
     * and {@code PermissionGate}'s own javadoc) left the player holding both
     * the physical item and the vault's payment for it. Reordering alone does
     * not fix this: {@code sendCommand} is fire-and-forget, so removing first
     * and immediately selling next still assumes success blindly, just in the
     * other order. The real fix is confirmation — {@code remover} (in
     * production, {@link InventoryScanner#removeImportedStackAndConfirm})
     * sends the removal and re-reads the same slot back, on a short delay
     * with a couple of retries, before this method decides anything:
     *
     * <ul>
     *   <li><b>Confirmed empty</b> — {@link #sellDirectItem} is called for that
     *       stack, exactly as before.</li>
     *   <li><b>Not confirmed</b> — the vault is never called for that stack.
     *       Nothing was removed, so it is safe to skip and move on to the
     *       next scanned stack — the same "one bad stack does not end the
     *       run" property a 400 used to provide, just detected a different
     *       way.</li>
     * </ul>
     *
     * <p>One residual risk this reordering cannot fully close: once a removal
     * <em>is</em> confirmed, the stack is genuinely gone before the vault has
     * been asked about it. {@link #dispatchInventorySellStack} then treats
     * {@link #sellDirectItem}'s two failure shapes differently on purpose:
     *
     * <ul>
     *   <li><b>An ordinary 400</b> ("not sellable") should be rare, because
     *       {@link #sellListedFromInventory} only passes on stacks the loaded
     *       listings buy, but a listing can change after it was loaded. That
     *       stack is lost, and the run continues without the other stacks of
     *       the same item.</li>
     *   <li><b>Anything else</b> (a network blip, a non-400 error) is a sign
     *       the vault itself may be unhealthy, so the run stops there rather
     *       than risking the same loss again on every remaining stack.</li>
     * </ul>
     *
     * <p>This mirrors {@code ImportTab.importSelected}'s identical trade-off
     * (its own in-band-rejection-vs-thrown-exception split); see its javadoc
     * (and {@code sdd/issues-76-78-report.md}) for the full reasoning:
     * duplication — repeatable, at-will value creation — is the more
     * damaging failure mode for a shared economy than an occasional,
     * non-repeatable loss on an item the vault was never going to buy anyway.
     *
     * <h2>Why this no longer runs on the render thread, and why still one at a time</h2>
     *
     * <p>This used to run synchronously, inline in the button's click handler
     * (issue #41): {@code VaultApiClient}'s connect and total request timeouts
     * (3s / {@code REQUEST_TIMEOUT}, see its javadoc — widened from 15s to 30s
     * by issue #46 once a real, non-localhost deployment showed 15s was tight)
     * were paid, per stack, on the render thread, so an inventory of N stacks
     * and an unreachable vault could freeze the whole game — not just this
     * screen — for up to N times that. Each stack's HTTP call now runs on
     * {@link #tradeExecutor}, the same background thread {@link #dispatchTrade}
     * uses for the row trades above, and only the outcome is marshalled back to
     * {@link #renderThreadExecutor}: the same split, for the same reason. The
     * removal-confirmation wait issues #76/#78 added is itself already
     * off-thread (a background {@link InventoryScanner.DelayScheduler} tick,
     * marshalled back the same way — see {@link InventoryScanner#confirmSlotState}),
     * so it adds no new render-thread blocking of its own.
     *
     * <p>What differs from {@code dispatchTrade} is that this is a
     * <em>loop</em> of such calls rather than one, and the loop has to stay
     * sequential — this is not an optimisation left on the table, it is load-
     * bearing. The next stack's removal is not even <em>attempted</em> until
     * the previous one's render-thread reconciliation — including its own
     * sell call, if the removal confirmed — has already happened. Firing
     * every stack's removal at once would bring back exactly the ambiguity
     * the "one request per stack" section above exists to rule out — several
     * responses racing back in an order that need not match the slots they
     * came from, with nothing left to say which refusal belonged to which
     * stack — for a saving that does not matter here: unlike the frozen render
     * thread this replaces, a background thread quietly working through a
     * queue is not something the player is staring at.
     *
     * <p>The whole stack always sells. {@link #selectedQuantity} is
     * deliberately not consulted: it describes a vault-stored trade, and a
     * partial sale here would leave a remainder that a whole-slot-clearing
     * removal would then destroy for free.
     *
     * <p>The button is now disabled for the run's entire duration, not just
     * after a successful sale, and {@link #inventorySellInFlight} guards
     * against a second run starting — including from a fresh {@code ShopTab}
     * handed to the player by a screen close/reopen mid-run, and (race-fix
     * Finding 2) a row's own Inventory-mode sell starting concurrently — while
     * one is still outstanding. See the class javadoc's "One outstanding
     * Inventory-mode sell at a time" section for the latter, and its Selling
     * from inventory section for why the guard has to be static in the first
     * place, the same way {@link #inFlight} is for the row trades.
     *
     * <p>Package-private, taking already-scanned stacks and a {@link
     * ConfirmingRemover} rather than a {@code LocalPlayer}, so {@code
     * ShopTabTest} can drive it: a {@code ScannedStack} is a record over an
     * int and a DTO, but a player needs a running game. Same testability seam
     * as the two-executor constructor and {@link #layoutForTests}. {@code
     * onComplete} is the seam a synchronous return value used to be, back
     * when this method could finish before returning to its caller:
     * production has nothing to do with the result (see the four-argument
     * overload above), but a test driving the fake executors needs some way
     * to observe what a finished run looked like once it has drained them.
     */
    void sellFromInventory(
        VaultApiClient client,
        List<InventoryScanner.ScannedStack> scanned,
        ConfirmingRemover remover,
        Button button,
        Consumer<InventorySellResult> onComplete
    ) {
        if (ServerGateway.active()) {
            setInventorySellStatus(ServerGateway.USE_SERVER, true);
            onComplete.accept(new InventorySellResult(0, 0, 0, ServerGateway.USE_SERVER));
            return;
        }
        if (inventorySellInFlight) {
            // Not reachable by clicking: buildInventorySellButton leaves the
            // button disabled for as long as this is true, mirroring
            // dispatchTrade's inFlight guard on the row buttons. Here as the
            // enforcement of that invariant rather than a hope about it.
            return;
        }
        if (scanned.isEmpty()) {
            setInventorySellStatus("Nothing in your inventory to sell.", false);
            onComplete.accept(new InventorySellResult(0, 0, 0, null));
            return;
        }
        String busy = InventoryBusy.running();
        if (busy != null) {
            setInventorySellStatus(InventoryBusy.waitMessage(busy), true);
            return;
        }
        inventorySellInFlight = true;
        button.active = false;
        dispatchInventorySellStack(client, scanned, 0, remover, button, 0, 0, 0, new ArrayList<>(), onComplete);
    }

    /**
     * Sends and confirms {@code scanned.get(index)}'s removal via {@code
     * remover}, and only once that confirms does it call {@link
     * #sellDirectItem} on {@link #tradeExecutor}, reconcile the answer on
     * {@link #renderThreadExecutor}, and — if the run is not over — dispatch
     * {@code index + 1} from inside that same continuation. This is what
     * keeps the loop to one outstanding request at a time: there is no path
     * from here that starts a stack's removal before the previous one's
     * render-thread reconciliation, including its own sell call if the
     * removal confirmed, has already happened. See {@link
     * #sellFromInventory}'s javadoc for the full reasoning behind sending and
     * confirming removal before selling, and for the one residual risk it
     * does not close.
     *
     * <p>Reads as recursion but never grows the call stack: each branch ends
     * by handing the next step to an {@link Executor} (or, for the
     * removal-confirmation wait itself, an {@link InventoryScanner.DelayScheduler}),
     * which enqueues rather than running the task inline, so the stack
     * unwinds between stacks regardless of how many the run has to get
     * through.
     */
    private void dispatchInventorySellStack(
        VaultApiClient client,
        List<InventoryScanner.ScannedStack> scanned,
        int index,
        ConfirmingRemover remover,
        Button button,
        int soldCount,
        int skippedCount,
        int lostCount,
        List<String> lossNotes,
        Consumer<InventorySellResult> onComplete
    ) {
        if (index >= scanned.size()) {
            finishInventorySell(button, soldCount, skippedCount, lostCount, lossNotes, null, onComplete);
            return;
        }
        if (!remover.playerStillHere()) {
            finishInventorySell(button, soldCount, skippedCount, lostCount, lossNotes, RemovalContext.PLAYER_LEFT,
                onComplete);
            return;
        }
        InventoryScanner.ScannedStack stack = scanned.get(index);
        remover.removeAndConfirm(stack.slotIndex(), confirmed -> {
            if (!confirmed) {
                // The read-back never matched the expected post-removal state —
                // nothing was actually removed, so this is safe to skip and move
                // on to the next stack, the same "one bad stack does not end the
                // run" property a 400 used to provide before this fix. A stack
                // that may be gone after all is reported on its own instead.
                String note = remover.unconfirmedNote();
                if (note != null) {
                    dispatchInventorySellStack(client, scanned, index + 1, remover, button,
                        soldCount, skippedCount, lostCount, lossNotes, result -> {
                            setInventorySellStatus(inventorySellStatus + " " + note, true);
                            onComplete.accept(result);
                        });
                    return;
                }
                dispatchInventorySellStack(client, scanned, index + 1, remover, button,
                    soldCount, skippedCount + 1, lostCount, lossNotes, onComplete);
                return;
            }
            tradeExecutor.execute(() -> {
                boolean sold = false;
                boolean ordinaryRefusal = false;
                boolean saved = remover.saveWorld();
                String failureReason = null;
                PendingRequests pending = PendingRequests.INSTANCE;
                String requestKey = VaultApiClient.newRequestKey();
                try {
                    if (saved && remover.savesWorld()) {
                        pending.keep(client, PendingRequests.Kind.SELL,
                            saleOf(stack.item().nativeItemId(), stack.item().quantity()), requestKey);
                    }
                    client.sellDirectItem(GAME_ID, stack.item().nativeItemId(), stack.item().quantity(), requestKey);
                    // The vault answered 200 for this one stack and no other, so
                    // the slot it came from is unambiguously the one that was
                    // paid for. Nothing to reconcile.
                    sold = true;
                } catch (VaultApiClient.VaultApiException e) {
                    if (PendingRequests.isFinalRefusal(e)) {
                        pending.settle(requestKey);
                    }
                    failureReason = String.valueOf(e.getMessage());
                    // 400 is the vault's ordinary "not sellable" verdict — a
                    // player carrying a pickaxe is the everyday case a bulk
                    // "Sell inventory" run exists to shrug off, not a sign
                    // anything is broken. Aborting the whole run over the first
                    // unsellable item found would make this button destroy a
                    // player's tools for nothing every time it hit one, so this
                    // must not stop the run even though the item (already
                    // confirmed removed) is now genuinely lost.
                    ordinaryRefusal = e.statusCode == 400;
                } catch (InterruptedException e) {
                    // Re-assert rather than swallow, matching the rest of this
                    // package: whatever owns this thread's interruption policy
                    // still needs the flag. This thread is the shared trade
                    // executor's, so leaving the flag set is what lets it wind
                    // down properly — see dispatchTrade's identical comment.
                    Thread.currentThread().interrupt();
                    failureReason = "interrupted";
                } catch (Exception e) {
                    failureReason = String.valueOf(e.getMessage());
                }
                if (sold) {
                    pending.settle(requestKey);
                }
                // False once settled, here or by the refusal above.
                boolean waiting = pending.release(requestKey);

                boolean finalSold = sold;
                boolean finalOrdinaryRefusal = ordinaryRefusal;
                String finalFailureReason = failureReason;
                renderThreadExecutor.execute(() -> {
                    if (waiting) {
                        finishInventorySell(button, soldCount, skippedCount, lostCount, lossNotes,
                            "the vault did not take the sale of " + stack.item().nativeItemId() + " yet" + SALE_KEPT,
                            onComplete);
                        return;
                    }
                    if (finalSold && !saved) {
                        finishInventorySell(button, soldCount + 1, skippedCount, lostCount, lossNotes,
                            RemovalContext.NOT_SAVED, onComplete);
                        return;
                    }
                    if (finalSold) {
                        dispatchInventorySellStack(client, scanned, index + 1, remover, button,
                            soldCount + 1, skippedCount, lostCount, lossNotes, onComplete);
                        return;
                    }
                    // The removal was already confirmed — the item is physically
                    // gone — and the vault still would not take it. Unlike the
                    // pre-fix world this is now a real loss, not a safe no-op.
                    lossNotes.add(stack.item().nativeItemId() + " (" + finalFailureReason + ")");
                    if (finalOrdinaryRefusal) {
                        // An ordinary per-item refusal: this stack is lost, but
                        // the run continues — see the comment above. Other
                        // stacks of the same item would be refused as well, so
                        // they stay where they are.
                        String refused = stack.item().nativeItemId();
                        List<InventoryScanner.ScannedStack> rest = scanned.subList(index + 1, scanned.size()).stream()
                            .filter(other -> !refused.equals(other.item().nativeItemId()))
                            .toList();
                        dispatchInventorySellStack(client, rest, 0, remover, button,
                            soldCount, skippedCount, lostCount + 1, lossNotes, onComplete);
                    } else {
                        // Anything else means the vault itself may be unhealthy,
                        // so the run stops here rather than risking the same
                        // loss again on every remaining stack.
                        finishInventorySell(button, soldCount, skippedCount, lostCount + 1, lossNotes,
                            finalFailureReason, onComplete);
                    }
                });
            });
        });
    }

    /**
     * Runs on the render thread exactly once per run, after the last stack
     * whether that stack succeeded, was skipped, was lost, or the run
     * aborted — see {@link #dispatchInventorySellStack}. Applies the same
     * status-line and button-state rules the old synchronous version applied
     * inline at the end of its loop; only the fact that this now runs from a
     * posted continuation rather than before the click handler returns has
     * changed, not what it does.
     *
     * @param skippedCount stacks whose removal could not be confirmed and so
     *                      still sit in the player's inventory
     * @param lostCount issues #76/#78: stacks whose removal was confirmed but
     *                   the vault then refused an ordinary sale — genuinely
     *                   gone, not survivors
     * @param abortReason non-null only for a genuine vault failure, the one
     *                     condition that still stops the run early
     */
    private void finishInventorySell(
        Button button,
        int soldCount,
        int skippedCount,
        int lostCount,
        List<String> lossNotes,
        String abortReason,
        Consumer<InventorySellResult> onComplete
    ) {
        inventorySellInFlight = false;

        StringBuilder status = new StringBuilder()
            .append("Sold ").append(soldCount).append(" stack(s) from your inventory");
        if (skippedCount > 0) {
            status.append(", ").append(skippedCount).append(" could not be confirmed removed (left untouched)");
        }
        if (lostCount > 0) {
            status.append(", ").append(lostCount).append(" lost — removed but the vault refused the sale: ")
                .append(String.join("; ", lossNotes));
        }
        status.append('.');
        if (abortReason != null) {
            status.append(" Stopped early: ").append(abortReason);
        }
        boolean isError = abortReason != null || lostCount > 0;
        setInventorySellStatus(status.toString(), isError);

        // currentInventorySellButton wins over the captured button for the
        // reason finishTrade prefers tradeButtons over its own captured
        // reference: a rebuild since the click replaces the widget, and
        // touching the replaced one would leave the visible button stuck. It
        // is only null in a test that never called build(), where the
        // captured button is the only one that exists.
        Button live = currentInventorySellButton != null ? currentInventorySellButton : button;
        // A kept sale removed an item without selling or losing it yet, and it
        // ends the run with an abort reason that says so.
        if (soldCount > 0 || lostCount > 0 || (abortReason != null && abortReason.endsWith(SALE_KEPT))) {
            // At least one stack's removal was actually confirmed this run —
            // sold, or lost to a post-confirmation vault refusal either way the
            // physical inventory this run started with no longer matches reality.
            // A second run now would re-scan and, worst case, act on stale slot
            // data. Staying disabled is the guard; switching tabs away and back
            // calls build(), which hands back a fresh, enabled button — the
            // "you have had time to notice the result" signal that makes
            // another run safe.
            live.active = false;
            live.setMessage(Component.literal("Sold — reopen tab"));
        } else {
            // Nothing was removed (everything either sold zero stacks or was
            // skipped for an unconfirmed removal), so the inventory a retry
            // would scan is exactly what it was before this click. Unlike the
            // branch above, this run pre-emptively disabled the button back in
            // sellFromInventory (see inventorySellInFlight), so it has to be
            // handed back explicitly.
            live.active = true;
        }
        onComplete.accept(new InventorySellResult(soldCount, skippedCount, lostCount, abortReason));
    }

    /** Ends the abort reason of a run that stopped on a sale kept for later. */
    private static final String SALE_KEPT = " — that sale is saved and will be sent again automatically";

    private static VaultApiClient.ImportItem saleOf(String nativeItemId, long quantity) {
        return new VaultApiClient.ImportItem(nativeItemId, quantity, null, null, null);
    }

    private static void setInventorySellStatus(String message, boolean isError) {
        inventorySellStatus = message;
        inventorySellIsError = isError;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    String inventorySellStatus() {
        return inventorySellStatus;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    boolean inventorySellIsError() {
        return inventorySellIsError;
    }

    /**
     * Disables the row now, runs the vault call on {@link #tradeExecutor}, and
     * re-enables it from the render thread once the answer is in — whether that
     * answer is a success, a rejection or a transport failure. The button always
     * ends up back in a clickable state, because unlike {@link ImportTab} and
     * {@link CheckoutTab} a trade has no side effect that a retry could duplicate:
     * nothing is given to or taken from the player's inventory, and a rejected
     * trade changed nothing vault-side either.
     *
     * <p>The client is resolved by the caller, on the render thread, rather than
     * inside the background task — {@code VaultScreen.client()} lazily builds and
     * caches, and doing that from two threads would be a data race.
     *
     * <p>The pending status line is a single shared line, so trading two rows in
     * quick succession shows only the later one. The per-row disable is what
     * actually communicates which requests are outstanding; the status line is
     * for the result.
     */
    private void dispatchTrade(
        VaultApiClient client,
        String key,
        Button button,
        String pendingStatus,
        String successStatus,
        String failurePrefix,
        TradeCall call
    ) {
        if (ServerGateway.active()) {
            setStatus(ServerGateway.USE_SERVER, true);
            return;
        }
        if (!inFlight.add(key)) {
            // Already running for this row and direction. Not reachable by
            // clicking: the disable below plus build()'s inFlight check mean no
            // enabled button ever maps to a key that is in flight. It is here as
            // the enforcement of that invariant rather than as a hope about it —
            // one set lookup to guarantee at most one outstanding request per
            // key, which is what makes the single re-enable in finishTrade
            // correct.
            return;
        }
        button.active = false;
        setStatus(pendingStatus, false);

        tradeExecutor.execute(() -> {
            String message;
            boolean isError;
            try {
                call.run(client);
                message = successStatus;
                isError = false;
            } catch (InterruptedException e) {
                // Re-assert rather than swallow, matching the rest of this
                // package — whatever owns this thread's interruption policy
                // still needs it. This thread is the shared trade executor's,
                // so leaving the flag set is what lets it wind down properly.
                Thread.currentThread().interrupt();
                message = failurePrefix + " (interrupted).";
                isError = true;
            } catch (Exception e) {
                message = failurePrefix + ": " + e.getMessage();
                isError = true;
            }
            String finalMessage = message;
            boolean finalIsError = isError;
            renderThreadExecutor.execute(() -> finishTrade(key, button, finalMessage, finalIsError));
        });
    }

    /**
     * Runs on the render thread. See the class javadoc for why a stale instance is
     * safe here.
     *
     * <p>{@link #tradeButtons} wins over {@code pressed} because a rebuild since
     * the click will have replaced the row's button, and re-enabling the replaced
     * one would leave the visible one disabled forever. The fallback covers the
     * row no longer having a button at all — a resize that shrank
     * {@link #visibleCount} past this row, or a scroll that carried the row out of
     * the window, drops it from the map — where enabling the button that was
     * clicked is both the best available answer and a no-op, since
     * {@link #buildRows} took that widget off the screen on its way out.
     */
    private void finishTrade(String key, Button pressed, String message, boolean isError) {
        inFlight.remove(key);
        tradeButtons.getOrDefault(key, pressed).active = true;
        setStatus(message, isError);
    }

    private static void setStatus(String message, boolean isError) {
        statusMessage = message;
        statusIsError = isError;
    }

    /**
     * Test-only reset of the shared static state described in the class
     * javadoc's third stale-widget case. Production code never needs this —
     * the process only ever runs one {@code ShopTab} lineage — but a test
     * suite that constructs a fresh {@code ShopTab} per method would otherwise
     * see state leak across tests, since the fields it would naturally expect
     * to be reinitialised now belong to the class, not the instance.
     */
    static boolean inventorySellRunning() {
        return inventorySellInFlight;
    }

    static void resetSharedStateForTests() {
        inFlight.clear();
        tradeButtons.clear();
        statusMessage = "";
        statusIsError = false;
        inventorySellInFlight = false;
        currentInventorySellButton = null;
        inventorySellStatus = "";
        inventorySellIsError = false;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    String statusMessage() {
        return statusMessage;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    boolean statusIsError() {
        return statusIsError;
    }

    /** Package-private for {@code ShopTabTest}. */
    int scrollOffset() {
        return scrollOffset;
    }

    /** Package-private for {@code ShopTabTest}. */
    long selectedQuantity() {
        return selectedQuantity;
    }

    /** Package-private for {@code ShopTabTest}. */
    SellSource sellSource() {
        return sellSource;
    }

    /** Package-private for {@code ShopTabTest}; {@link #renderExtra} is the only production reader. */
    boolean listingsLoading() {
        return listingsLoading;
    }

    /**
     * Test-only stand-in for {@link #build}: puts a listing set and a window size
     * on this tab without a {@link VaultScreen}, which a unit test cannot
     * construct — it needs a running game client, and {@code build} would fetch
     * over HTTP and lay out real widgets besides. Everything the scroll behaviour
     * depends on is these two numbers plus {@link #scrollOffset}, so this is
     * enough to drive {@link #mouseScrolled} exactly as the wheel does; the
     * {@code screen} stays null, which is the branch that skips the widget
     * rebuild. Same testability concession as the two-executor constructor and
     * {@link #resetSharedStateForTests}. Also resets {@link #selectedQuantity}
     * and {@link #sellSource}, mirroring the reset {@link #build} does, so a
     * test standing in for "the tab was rebuilt" sees the same resets a real
     * rebuild would cause. Also clears the status fields ({@link
     * #statusMessage}, {@link #statusIsError}, {@link #inventorySellStatus},
     * and {@link #inventorySellIsError}) and {@link #listingsLoading}, since a
     * rebuild clears those on a successful listing fetch just as the real
     * {@link #build}/{@link #applyListing} do.
     */
    void layoutForTests(List<VaultApiClient.ShopListing> listings, int visibleCount) {
        this.listings = listings;
        this.visibleCount = visibleCount;
        this.scrollOffset = 0;
        this.selectedQuantity = QUANTITY_OPTIONS[0];
        this.sellSource = SellSource.VAULT;
        this.listingsLoading = false;
        statusMessage = "";
        statusIsError = false;
        inventorySellStatus = "";
        inventorySellIsError = false;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        if (listingsLoading) {
            // listings/visibleCount are both reset to empty for the duration
            // (see build()), so without this branch the loop and the "no
            // listings" status line below would draw an empty shop rather
            // than a loading one — indistinguishable from a genuinely empty
            // shop, which is exactly the "looks stale/broken" state issue
            // #46's second pass asks build() not to leave the player in.
            graphics.text(currentScreen.font(), Component.literal(LOADING_MESSAGE), SELL_BUTTON_X, ROW_START_Y, COLOR_MUTED);
            return;
        }

        int y = ROW_START_Y;
        for (VaultApiClient.ShopListing listing : visibleListings()) {
            long totalSellPrice = totalPrice(listing.sellPrice(), selectedQuantity);
            long totalBuyPrice = totalPrice(listing.buyPrice(), selectedQuantity);
            String row = listing.subcategory()
                + " — sell " + totalSellPrice
                + " / buy " + totalBuyPrice;
            graphics.text(currentScreen.font(), Component.literal(row), LABEL_X, y + LABEL_Y_OFFSET, COLOR_TEXT);
            y += ROW_HEIGHT;
        }

        drawScrollbar(graphics, currentScreen);

        // Two independent lines rather than one shared one: a row trade and an
        // inventory run report on different things, and the run is long enough
        // that overwriting a trade's result partway through it would read as
        // the trade having been undone.
        int statusY = y + LABEL_Y_OFFSET;
        if (!statusMessage.isEmpty()) {
            graphics.text(currentScreen.font(), Component.literal(statusMessage),
                SELL_BUTTON_X, statusY, statusIsError ? COLOR_ERROR : COLOR_SUCCESS);
            statusY += STATUS_LINE_HEIGHT;
        } else if (listings.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            graphics.text(currentScreen.font(), Component.literal("The shop has no listings."),
                SELL_BUTTON_X, statusY, COLOR_MUTED);
            statusY += STATUS_LINE_HEIGHT;
        }
        if (!inventorySellStatus.isEmpty()) {
            graphics.text(currentScreen.font(), Component.literal(inventorySellStatus),
                SELL_BUTTON_X, statusY, inventorySellIsError ? COLOR_ERROR : COLOR_SUCCESS);
        }
    }

    private void drawScrollbar(GuiGraphicsExtractor graphics, VaultScreen screen) {
        ScrollWindow.draw(graphics, screen.width, ROW_START_Y, visibleCount * ROW_HEIGHT,
            scrollOffset, visibleCount, listings.size());
    }
}
