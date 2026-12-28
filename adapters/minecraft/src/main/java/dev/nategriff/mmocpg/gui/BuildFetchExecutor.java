package dev.nategriff.mmocpg.gui;

import net.minecraft.client.Minecraft;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * The background thread {@link MyVaultTab}, {@link CheckoutTab} and
 * {@link ShopTab}'s listing fetch dispatch their {@code build()}-time vault
 * calls to, plus the render-thread marshalling executor their completions
 * post back through — issue #46's second pass, extending the async pattern
 * {@link ShopTab#TRADE_EXECUTOR} established for Buy/Sell/inventory-sell to
 * the three {@code build()}-time fetches that pattern's own class javadoc
 * originally called out as an "accepted Phase 1 tradeoff": all three used to
 * make a synchronous HTTP call directly from {@code build()}, which runs on
 * the render thread from inside a tab button's own click handler
 * ({@code VaultScreen.switchTo} — see its javadoc), so a slow-to-answer vault
 * froze the whole game, not just the vault screen, for up to
 * {@code VaultApiClient}'s connect-plus-request timeout on every tab open or
 * switch.
 *
 * <h2>Why these three tabs share one executor</h2>
 *
 * <p>All three calls are plain, idempotent {@code GET}s (or, for
 * {@link CheckoutTab}, a short read-only sequence of them) with no mutating
 * side effect — nothing here spends coin, moves an item, or opens/closes a
 * session the way {@code ShopTab}'s trades and {@code CheckoutTab}'s Claim
 * flow do. (Claim also borrows this thread for its pre-claim heartbeat and,
 * if it gave nothing, for releasing the session.) So unlike {@link ShopTab#inFlight}/{@link ShopTab#tradeButtons},
 * there is no cross-tab or cross-instance state a second, concurrent fetch
 * could corrupt: the worst outcome of two of these queueing behind each
 * other on one thread is that one tab's data shows up a little later than it
 * otherwise would have, which is exactly the kind of contention {@code
 * ShopTab}'s own class javadoc already accepts for its single {@code
 * TRADE_EXECUTOR} thread. One daemon thread, created lazily and never shut
 * down, costs nothing when idle — the same reasoning {@code
 * ShopTab#TRADE_EXECUTOR}'s javadoc gives for not spinning one up per tab or
 * per build.
 *
 * <h2>Why this is not {@code ShopTab.TRADE_EXECUTOR}</h2>
 *
 * <p>Reusing that executor was considered and rejected: these fetches can
 * legitimately take up to {@code VaultApiClient}'s full connect-plus-request
 * budget (that is the entire bug being fixed here), and {@code
 * TRADE_EXECUTOR} is single-threaded, so a slow tab-open fetch queued ahead
 * of a Buy/Sell click would make that click wait behind it — not on the
 * render thread, but for a length of time a player watching a trade button
 * for its result would still read as the game being stuck. That would
 * reintroduce a milder version of the exact freeze this fix removes, just
 * moved from the render thread to a background queue instead of eliminated.
 * Keeping the two executors separate means a hung vault can only ever delay
 * a tab's own data, never a trade the player is actively watching resolve.
 *
 * <p>The render-thread marshalling executor here is functionally identical
 * to {@code ShopTab}'s own private {@code RENDER_THREAD} constant — both are
 * nothing more than {@code Minecraft.getInstance().execute(...)}, resolved
 * per task rather than at class-load time so referencing it does not assume
 * a running game. It is defined again here, rather than shared from {@code
 * ShopTab}, for the same locality reason {@code ShopTab} does not import one
 * from {@code LinkManager} or {@code CheckoutSessionKeeper} either: it is a
 * one-line, stateless wrapper, and importing it across classes would only
 * couple them to save one line.
 */
final class BuildFetchExecutor {
    private BuildFetchExecutor() {
    }

    static final Executor EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mmocpg-vault-tab-fetch");
        t.setDaemon(true);
        return t;
    });

    static final Executor RENDER_THREAD = task -> Minecraft.getInstance().execute(task);
}
