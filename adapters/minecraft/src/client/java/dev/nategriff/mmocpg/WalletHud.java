package dev.nategriff.mmocpg;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Draws the player's coin balance in the bottom-right corner of the screen, and
 * keeps it current by polling the vault in the background.
 *
 * <h2>Why a poll rather than per-trade updates</h2>
 *
 * <p>The obvious implementation of "keep the number fresh" is to have every
 * balance-changing action tell the HUD its new total — {@code ShopTab}'s
 * buy/sell completions, {@code CheckoutTab}'s claim. That is both more coupling
 * and less correct. The vault is not the mod's private database: the web
 * dashboard buys, sells and opens checkout sessions against the same wallet, and
 * an event bus wired through this mod's own tabs can by construction never see
 * any of that. A poll asks the only component that actually knows, so a trade
 * made in a browser on the second monitor shows up on the HUD exactly as fast as
 * one made from the Shop tab, and no future balance-changing endpoint has to
 * remember to notify anybody.
 *
 * <h2>Threading</h2>
 *
 * <p>The poll follows {@link LinkManager} and {@link CheckoutSessionKeeper}: a
 * single-threaded, daemon {@code ScheduledExecutorService} started once at mod
 * init and running for the life of the process. Unlike those two, the result has
 * somewhere to go, so {@link #pollTick} hands it to
 * {@code Minecraft.getInstance().execute} — the same marshalling hop
 * {@code ShopTab.dispatchTrade} uses for a finished trade.
 *
 * <p><b>{@link #lastKnownBalance} is deliberately not {@code volatile}.</b>
 * {@code LinkManager}'s fields are, and the reasoning there is worth repeating
 * here to show why it does not carry over. That class writes {@code state} and
 * {@code currentToken} <em>on its poll thread</em> and they are read on the
 * render thread, so without {@code volatile} the JMM gives those two threads no
 * happens-before edge and a render-thread read could observe a stale value
 * indefinitely. This class has no such pair: the poll thread never touches this
 * field. It computes a {@code long}, hands it to the render-thread executor, and
 * that executor's task — running on the render thread — performs the only write
 * there is. The only read is {@link #extractRenderState}, which the game calls
 * on the render thread too. One thread writes, the same thread reads, so there
 * is no cross-thread visibility question to answer; the one hand-off that
 * <em>is</em> cross-thread (the captured {@code long} passed to the executor)
 * gets its edge from the executor itself, exactly as {@code ShopTab} documents
 * for its own plain fields. Marking it {@code volatile} would not be wrong, but
 * it would advertise a cross-thread write that does not exist and invite the
 * next reader to assume one is safe.
 *
 * <h2>What it does when things go wrong</h2>
 *
 * <p>A failed tick publishes nothing at all, which leaves whatever was last
 * fetched on screen. That is the deliberate behaviour: a HUD is the wrong place
 * for error reporting — it has no room for a reason and no way to dismiss one —
 * and during play a slightly stale number is far more useful than a blank corner
 * or the word "unavailable" parked over the hotbar. The tabs in
 * {@code VaultScreen} are where a broken vault gets explained.
 *
 * <p>Before the first successful fetch there is no number, and the element draws
 * nothing — not {@code "Coins: --"}, and specifically not {@code "Coins: 0"},
 * which is a real balance the vault might one day report and so must never be
 * shown for "don't know yet".
 */
public class WalletHud {
    /**
     * How often the vault is asked.
     *
     * <p>Sits between this mod's two existing loops, because it is between them
     * in kind. {@code LinkManager} polls every 3s while the player is staring at
     * a code waiting for something to happen; {@code CheckoutSessionKeeper}
     * heartbeats every 60s, a background keepalive nobody watches, against a
     * 5-minute deadline. This one is a background loop whose output is on screen
     * the whole time, so it has to feel live without being a hot loop: five
     * seconds is short enough that a Shop purchase updates the corner while the
     * player is still looking at the result, and 12 requests a minute against an
     * indexed single-row read on a localhost Go process is nothing. Going to 1s
     * would quintuple that for a difference nobody can act on; going to 30s
     * would make the number read as broken right after a trade.
     */
    static final long POLL_INTERVAL_SECONDS = 5;

    /**
     * Gap from the right and bottom edges. Small on purpose: this is a corner
     * ornament, and vanilla's own corner text (the F3 overlay) sits at a similar
     * couple of pixels in.
     */
    static final int EDGE_MARGIN = 4;

    /**
     * Minecraft's font is 9px tall. Read from {@code Font.lineHeight} at draw
     * time would be marginally more honest, but the layout helpers below are
     * static so they can be pinned by a test without a live game, and a font
     * whose line height changed would break far more than this corner.
     */
    static final int LINE_HEIGHT = 9;

    /** Gold, so the balance reads as currency rather than as another status line. ARGB. */
    private static final int COLOR_COINS = 0xFFFFD700;

    /**
     * Marshals a finished poll onto the render thread.
     * {@code Minecraft.getInstance()} is resolved when the task is submitted
     * rather than when this field is initialised, so referencing it here does not
     * assume a running game at class-load time. Same shape {@code ShopTab} uses.
     */
    private static final Executor RENDER_THREAD = task -> Minecraft.getInstance().execute(task);

    private final LinkManager linkManager;
    private final Executor renderThreadExecutor;

    /**
     * The last balance the vault confirmed, or {@code null} if it has never
     * answered. Render-thread only — see the class javadoc for why that means no
     * {@code volatile}. Boxed rather than a {@code long} plus a {@code boolean}
     * so "no balance yet" is one unambiguous state instead of two fields that can
     * disagree.
     */
    private Long lastKnownBalance;

    public WalletHud(LinkManager linkManager) {
        this(linkManager, RENDER_THREAD);
    }

    /**
     * Package-private seam for {@code WalletHudTest}: the real render-thread
     * executor needs a running game. Same testability concession
     * {@code ShopTab}'s two-executor constructor takes, and for the same reason —
     * this is logic whose correctness is otherwise only observable by playing.
     */
    WalletHud(LinkManager linkManager, Executor renderThreadExecutor) {
        this.linkManager = linkManager;
        this.renderThreadExecutor = renderThreadExecutor;
    }

    /**
     * Starts the poll loop and puts the element on the HUD. Called once, from
     * {@code MmoCpgMod.onInitializeClient}.
     *
     * <p>The executor is created here rather than in the constructor so that
     * simply constructing a {@code WalletHud} — which is what the tests do —
     * spawns no thread and registers nothing with Fabric. Same split
     * {@code CheckoutSessionKeeper.start} makes.
     *
     * <p>Daemon thread, and no shutdown path, for {@code CheckoutSessionKeeper}'s
     * reason: this is a start-once, run-forever service whose only terminal event
     * is the process ending.
     *
     * <p>{@code HudElementRegistry.addLast} is Fabric's registration point in
     * this version — there is no {@code HudRenderCallback} in
     * {@code fabric-rendering-v1} any more, and a {@code HudElement} is handed the
     * same {@link GuiGraphicsExtractor} {@code VaultScreen} already draws through
     * rather than an immediate-mode graphics object. {@code addLast} puts this
     * after every vanilla element, which is what keeps the balance on top of
     * anything that happens to be drawn under it.
     */
    public void start() {
        ScheduledExecutorService pollExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mmocpg-wallet-poll");
            t.setDaemon(true);
            return t;
        });
        // scheduleWithFixedDelay, not scheduleAtFixedRate: the latter measures
        // the next tick from a fixed clock schedule, so a single tick that
        // blocks for its full request timeout (VaultApiClient.REQUEST_TIMEOUT,
        // an unreachable vault)
        // leaves two more ticks already "due" the moment it returns, and they
        // fire back-to-back — a burst against a vault that just demonstrated
        // it's unhealthy, right when backoff is what you'd want instead.
        // scheduleWithFixedDelay starts the next tick's delay from when the
        // previous one actually finished, so a slow tick simply pushes the
        // next one out rather than queuing a catch-up burst. Steady-state
        // behaviour (a poll roughly every POLL_INTERVAL_SECONDS while the
        // vault answers quickly) is unchanged.
        pollExecutor.scheduleWithFixedDelay(
            this::pollTick,
            POLL_INTERVAL_SECONDS,
            POLL_INTERVAL_SECONDS,
            TimeUnit.SECONDS);

        HudElementRegistry.addLast(
            Identifier.fromNamespaceAndPath(MmoCpgMod.MOD_ID, "coin_balance"),
            this::extractRenderState);
    }

    /**
     * One poll: asks the vault for the balance and, if it answers, publishes it.
     *
     * <p><b>This method must not throw.</b> {@code scheduleWithFixedDelay}, like
     * {@code scheduleAtFixedRate}, silently cancels all future executions of a
     * task that throws, so a single transient
     * failure would freeze the HUD at whatever it last showed for the rest of the
     * session — the exact staleness this class exists to fix, reintroduced by its
     * own error handling. Hence the catch-all, and hence {@code debug} rather
     * than a louder level: an unreachable vault produces one of these every five
     * seconds, and at any higher level that is log spam about a condition every
     * other part of the mod is already complaining about.
     *
     * <p>Package-private so {@code WalletHudTest} can drive a tick directly
     * instead of waiting on a real scheduler, the same seam
     * {@code CheckoutSessionKeeper.heartbeatTick} offers.
     */
    void pollTick() {
        // The server sends the balance.
        if (ServerGateway.active()) {
            return;
        }
        if (linkManager.getState() != LinkManager.State.LINKED) {
            // No token to authenticate with, so there is nothing this could ask.
            // Note this returns without publishing rather than clearing: an
            // unlink is "stop asking", not "forget what you knew".
            return;
        }
        // Built fresh per tick rather than cached, for CheckoutSessionKeeper's
        // reason: the token can change underneath us, and an unlink/relink
        // between ticks would leave a cached client authenticating as nobody.
        VaultApiClient client = linkManager.buildClient();
        try {
            VaultApiClient.WalletResponse wallet = client.getWallet();
            if (wallet == null) {
                // A 2xx with an unusable body — Gson hands back null for an empty
                // one. Same guard CheckoutSessionKeeper applies to its own
                // response rather than assuming a non-throwing call means data.
                return;
            }
            long balance = wallet.balance();
            renderThreadExecutor.execute(() -> lastKnownBalance = balance);
        } catch (InterruptedException e) {
            // Re-assert rather than swallow, matching the rest of this package —
            // whatever owns this thread's interruption policy still needs it.
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            MmoCpgMod.LOGGER.debug("wallet balance poll failed", e);
        }
    }

    /**
     * Draws the balance, if there is one.
     *
     * <p>Runs on the render thread, once per frame. Minecraft extracts the HUD
     * whenever the game has finished loading and a level is present — checked in
     * {@code GameRenderer.extract} before it calls {@code Gui.extractRenderState},
     * with no reference to whether a screen is open — so this fires during
     * ordinary play and equally while the inventory or the pause menu is up. The
     * two cases it does not fire are the two where nothing should draw anyway:
     * no level loaded (title screen, world loading) and the player having hidden
     * the HUD with F1.
     *
     * <p>There is deliberately no "hide while {@code VaultScreen} is open" check.
     * Minecraft already draws the whole HUD before the active screen and lets
     * that screen's background cover it, so this element behaves exactly like the
     * hotbar and the status bars do when a menu opens — and with the Wallet tab
     * gone there is no second "Coins:" anywhere for it to double up with.
     * Suppressing it by hand would be machinery guarding a case that cannot
     * arise.
     *
     * <p>Package-private: {@link #start} is the only production caller, via a
     * method reference.
     */
    void extractRenderState(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        Long balance = lastKnownBalance();
        if (balance == null) {
            // Nothing has come back yet. Drawing a placeholder would be claiming
            // to know something; drawing a zero would be claiming to know
            // something false.
            return;
        }
        Font font = Minecraft.getInstance().font;
        Component text = Component.literal(label(balance));
        graphics.text(
            font,
            text,
            labelLeft(graphics.guiWidth(), font.width(text)),
            labelTop(graphics.guiHeight()),
            COLOR_COINS);
    }

    /**
     * What the HUD would draw right now, or {@code null} if the vault has never
     * answered. {@code extractRenderState} is the in-package production reader;
     * issue #82 adds a second one, {@code VaultScreen} (package
     * {@code dev.nategriff.mmocpg.gui}), which reads this same instance's
     * already-fetched value rather than running a poll of its own — see that
     * class's javadoc. Public (rather than package-private, as it was before
     * that reader existed) for exactly that cross-package call; {@code
     * WalletHudTest} needed no more than package-private and still gets that
     * for free.
     */
    public Long lastKnownBalance() {
        return ServerGateway.active() ? ServerGateway.get().balance() : lastKnownBalance;
    }

    /**
     * The wording issue #22 asked for, verbatim.
     *
     * <p>Public, like the two layout helpers below, so both {@code
     * WalletHudTest} and {@code VaultScreen} (issue #82 — see its javadoc) can
     * reuse it without a live game or a reimplementation to drift out of sync
     * with this one.
     */
    public static String label(long balance) {
        return "Coins: " + balance;
    }

    /**
     * Left edge of the text: right-aligned to the screen, clamped at 0 so a
     * balance too wide for the window is cut off on the right (where the extra
     * digits are) rather than drawn at a negative x, which would cut off the word
     * "Coins" and leave a number with no label.
     */
    public static int labelLeft(int guiWidth, int textWidth) {
        return Math.max(0, guiWidth - textWidth - EDGE_MARGIN);
    }

    /** Top edge of the text: one line up off the bottom of the screen. */
    public static int labelTop(int guiHeight) {
        return guiHeight - LINE_HEIGHT - EDGE_MARGIN;
    }
}
