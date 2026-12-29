package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.LinkManager;
import dev.nategriff.mmocpg.VaultAddress;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.network.chat.Component;

/**
 * The device-code link flow's tab: one button that kicks off
 * {@link LinkManager#startLinking}, plus a status line that carries the code
 * the player has to type into the dashboard.
 *
 * <h2>Issue #77 — copy/open buttons</h2>
 *
 * <p>Once {@link #code} shows up (see {@link #build}'s {@code onCodeReady}
 * callback), two more buttons appear beside the status line: one that puts
 * the code straight on the system clipboard, and one that opens the vault's
 * dashboard in the player's default browser — sparing them re-typing a code
 * they can't select with the mouse inside a Minecraft screen, and remembering
 * a URL by hand.
 *
 * <p>Both read {@link #code}/call {@link LinkManager#baseUrl()} from a
 * button's {@code onPress}, which always runs on the render thread (Minecraft
 * dispatches mouse clicks there), so — unlike {@link #statusMessage}'s
 * cross-thread write from the poll loop — neither needs any synchronization
 * of its own beyond what {@link #code} already has.
 *
 * <p>The two buttons are built once, in {@link #build}, rather than added
 * lazily the moment a code arrives: {@code onCodeReady} fires on {@link
 * LinkManager}'s poll thread (see its threading contract), and mutating a
 * {@code Screen}'s widget list from any thread but the render thread is not
 * safe. So both buttons exist from the start, {@code active = false} until a
 * code exists — the same disabled-but-visible treatment {@code CheckoutTab}
 * gives an ineligible row — and {@link #renderExtra} flips them active the
 * moment {@link #code} is set, the same per-frame poll of a volatile field
 * {@link #statusMessage} already relies on for its own display.
 *
 * <h2>Why "Open in browser" goes through vanilla's {@code ConfirmLinkScreen}</h2>
 *
 * <p>Nothing in this mod opens an external link anywhere else — there was no
 * existing convention here to match. Vanilla's own is {@link
 * ConfirmLinkScreen}: every vanilla flow that hands a URL to the system
 * browser (the realms invite screen, any chat link) routes it through a short
 * confirmation screen rather than calling {@code Util.getPlatform().openUri}
 * directly, because that call shells out a real OS process. {@link
 * ConfirmLinkScreen#confirmLink(net.minecraft.client.gui.screens.Screen,
 * String, boolean)} — read out of 26.2's decompiled source, not guessed — is
 * exactly a {@code Button.OnPress} already, so wiring it in costs nothing
 * more than an extra argument to {@code Button.builder}.
 *
 * <p>The {@code trusted} flag is passed {@code true}: the URL is {@link
 * LinkManager#baseUrl()}, the same vault host this screen already sends its
 * bearer token to for every other call, not a link the vault handed back
 * inside the device-code response body (the poll/start endpoints return no
 * URL at all — {@code VaultApiClient.LinkStartResponse} carries only {@code
 * code}/{@code expiresAt}). {@code trusted = true} keeps vanilla's usual
 * one-click confirmation (its milder "confirmTrusted" wording, no red warning
 * banner) rather than skipping confirmation altogether — matching vanilla's
 * own convention for a case it would also consider low-risk, rather than
 * inventing a third, mod-specific treatment. It also comes with a "Copy to
 * clipboard" button of vanilla's own for free, which is what a player who
 * says No there actually gets instead of nothing.
 */
public class LinkTab implements VaultTab {
    private static final int STATUS_MAX_WIDTH = 280;
    private static final int STATUS_SIDE_MARGIN = 20;
    private static final int WARNING_COLOR = 0xFF8A4B00;
    /** Above the link button, leaving room for the warning to wrap once. */
    private static final int WARNING_Y_OFFSET = 36;

    /** Matches the existing "Link this game to your vault" button's own height. */
    private static final int CODE_BUTTON_HEIGHT = 20;
    private static final int COPY_BUTTON_WIDTH = 90;
    private static final int BROWSER_BUTTON_WIDTH = 140;
    /** Same gap {@code CheckoutTab.TIER_HELP_GAP} uses between two control-line buttons. */
    private static final int CODE_BUTTON_GAP = 8;
    /** Below {@link #statusMessage}'s own line, with room for it to wrap once or twice. */
    private static final int CODE_BUTTONS_Y_OFFSET = 50;
    private static final int COPY_FEEDBACK_Y_OFFSET = 76;

    /**
     * Written from {@link LinkManager}'s poll thread (its three callbacks all
     * fire there, per Task 16's threading contract) and read from the render
     * thread in {@link #renderExtra}. {@code volatile} for exactly the reason
     * {@code LinkManager} documents for its own cross-thread fields: without
     * it the JMM gives the render thread no happens-before edge, so it may
     * observe the stale message indefinitely rather than merely a little late
     * — which for this field means the link code never appearing on screen.
     */
    private volatile String statusMessage = "Not linked to a vault yet.";

    /**
     * The code the vault most recently issued, or {@code null} before one
     * exists (or after a failed/expired attempt — see {@link #build}'s {@code
     * onError}). Same cross-thread shape as {@link #statusMessage} and the
     * same reason: {@code onCodeReady} writes it from the poll thread, {@link
     * #renderExtra} and the Copy button's {@code onPress} both read it from
     * the render thread. Kept separate from {@link #statusMessage} — which
     * already embeds the code in its text — because the Copy button's {@code
     * onPress} needs the bare code, not a sentence containing it, and because
     * both new buttons' {@code active} state has to track "does a code exist"
     * independently of whatever {@link #statusMessage} currently says (e.g.
     * after a failure, {@link #statusMessage} moves on to an error string but
     * the buttons still need to know there is no longer a live code to act on).
     */
    private volatile String code;

    /**
     * What the Copy button's {@code onPress} sets to acknowledge the click —
     * the feedback pattern {@code CheckoutTab}/{@code ImportTab} already use
     * for their own status lines, reused here in miniature rather than
     * invented fresh. Not {@code volatile}: unlike {@link #code} and {@link
     * #statusMessage}, this is only ever written from a button's {@code
     * onPress} and only ever read from {@link #renderExtra} — both the render
     * thread, so there is no second thread to establish an edge with, the
     * same reasoning {@link #screen} already relies on below.
     */
    private String copyFeedback = "";

    /**
     * The screen this tab was last built against. {@link #renderExtra} is not
     * handed the screen, but it needs its font and dimensions to draw the
     * status line, so {@link #build} stashes it here. Null only in the window
     * before the first {@code build()}, which {@code Screen.init(w, h)}
     * guarantees runs before the first frame — {@link #renderExtra} still
     * null-checks it rather than trusting that ordering.
     */
    private VaultScreen screen;

    /**
     * Held so {@link #renderExtra} can flip {@code active} on once {@link
     * #code} arrives — see the class javadoc's "issue #77" section for why
     * that has to happen from the render thread rather than from {@code
     * onCodeReady} itself. Null before the first {@link #build} call and,
     * per {@link #build}, whenever the tab is already linked (that branch
     * returns before either button is created).
     */
    private Button copyCodeButton;

    /** See {@link #copyCodeButton}. */
    private Button openBrowserButton;

    /** True while a code is being asked for, which keeps a second press from asking again. */
    private volatile boolean requesting;

    private Button linkButton;

    @Override
    public String label() {
        return "Link";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        // Dropped before the LINKED check below, not after: that branch
        // returns without rebuilding either button, so a rebuild (e.g. a
        // window resize re-running build() on this same instance) that lands
        // on a now-linked screen must not leave renderExtra still poking
        // Button instances that are no longer on screen.
        copyCodeButton = null;
        openBrowserButton = null;
        linkButton = null;

        LinkManager linkManager = screen.linkManager();
        if (linkManager.getState() == LinkManager.State.LINKED) {
            statusMessage = "Linked! Reopen this screen to see your vault.";
            return;
        }
        if (linkManager.linkRejected() && code == null && !requesting) {
            statusMessage = "Your vault no longer accepts this link. Link again.";
        }
        Button startButton = Button.builder(Component.literal("Link this game to your vault"), b -> {
            requesting = true;
            b.active = false;
            statusMessage = "Requesting a code...";
            code = null;
            copyFeedback = "";
            User account = Minecraft.getInstance().getUser();
            linkManager.startLinking(
                account.getProfileId(),
                account.getName(),
                c -> {
                    requesting = false;
                    code = c;
                    statusMessage = "Enter this code on the dashboard: " + c;
                },
                () -> statusMessage = "Linked! Reopen this screen.",
                err -> {
                    // Clears the code along with the message: without this, a
                    // code from a since-failed attempt would stay live enough
                    // to still copy/open buttons, even though statusMessage
                    // has already moved on to the failure text.
                    requesting = false;
                    code = null;
                    statusMessage = "Link failed: " + err.getMessage();
                }
            );
        }).bounds(screen.width / 2 - 100, screen.height / 2 - 10, 200, 20).build();
        startButton.active = !requesting;
        screen.addRenderableWidget(startButton);
        linkButton = startButton;

        int codeButtonsY = screen.height / 2 + CODE_BUTTONS_Y_OFFSET;
        int totalWidth = COPY_BUTTON_WIDTH + CODE_BUTTON_GAP + BROWSER_BUTTON_WIDTH;
        int startX = screen.width / 2 - totalWidth / 2;
        boolean codeReady = code != null;

        Button copyButton = Button.builder(Component.literal("Copy code"), b -> {
            String currentCode = this.code;
            if (currentCode == null) {
                // Guards a click that lands between the button going inactive
                // (a failed/expired attempt clearing code) and renderExtra's
                // next frame actually disabling it — active=false blocks a
                // mouse click already, so this is defense in depth rather
                // than a gap that's reachable in practice.
                return;
            }
            Minecraft.getInstance().keyboardHandler.setClipboard(currentCode);
            copyFeedback = "Copied to clipboard!";
        }).bounds(startX, codeButtonsY, COPY_BUTTON_WIDTH, CODE_BUTTON_HEIGHT).build();
        copyButton.active = codeReady;
        screen.addRenderableWidget(copyButton);
        copyCodeButton = copyButton;

        Button browserButton = Button.builder(
                Component.literal("Open in browser"),
                ConfirmLinkScreen.confirmLink(screen, linkManager.baseUrl(), true))
            .bounds(startX + COPY_BUTTON_WIDTH + CODE_BUTTON_GAP, codeButtonsY, BROWSER_BUTTON_WIDTH, CODE_BUTTON_HEIGHT)
            .build();
        browserButton.active = codeReady;
        screen.addRenderableWidget(browserButton);
        openBrowserButton = browserButton;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }

        // Same per-frame poll of a volatile field statusMessage's own draw
        // call below already relies on — see the class javadoc's "issue #77"
        // section for why this can't instead happen once, from onCodeReady.
        boolean codeReady = code != null;
        if (linkButton != null) {
            linkButton.active = !requesting;
        }
        if (copyCodeButton != null) {
            copyCodeButton.active = codeReady;
        }
        if (openBrowserButton != null) {
            openBrowserButton.active = codeReady;
        }

        // Word-wrapped rather than a single centered line: the failure branch
        // puts a whole VaultApiException message ("vault API error 500: <body>")
        // in here, which would otherwise run off both edges of the screen.
        int wrapWidth = Math.min(STATUS_MAX_WIDTH, Math.max(80, currentScreen.width - 2 * STATUS_SIDE_MARGIN));
        if (VaultAddress.sendsUnencrypted(currentScreen.linkManager().baseUrl())) {
            graphics.textWithWordWrap(
                currentScreen.font(),
                Component.literal("Warning: this vault uses http://, so your link is sent unencrypted."),
                currentScreen.width / 2 - wrapWidth / 2,
                currentScreen.height / 2 - WARNING_Y_OFFSET,
                wrapWidth,
                WARNING_COLOR,
                false
            );
        }
        graphics.textWithWordWrap(
            currentScreen.font(),
            Component.literal(statusMessage),
            currentScreen.width / 2 - wrapWidth / 2,
            currentScreen.height / 2 + 16,
            wrapWidth,
            Chest.TEXT,
            false
        );

        String feedback = copyFeedback;
        if (!feedback.isEmpty()) {
            Chest.drawText(graphics, currentScreen.font(), feedback,
                currentScreen.width / 2 - currentScreen.font().width(feedback) / 2,
                currentScreen.height / 2 + COPY_FEEDBACK_Y_OFFSET, Chest.SUCCESS);
        }
    }
}
