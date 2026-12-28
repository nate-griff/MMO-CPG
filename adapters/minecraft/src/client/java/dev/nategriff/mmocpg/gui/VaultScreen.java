package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.LinkManager;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.WalletHud;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * The tabbed container every later vault screen task adds a tab to.
 *
 * <p>MC 26.2's screen API differs substantially from the pre-1.21 shape this
 * plan was written against, so a few notes for the tabs that follow:
 * <ul>
 *   <li>There is no {@code render(DrawContext, ...)} to override. {@code Screen}
 *       exposes {@link #extractRenderState} instead, whose base implementation
 *       walks the screen's renderables — so widgets added via
 *       {@code addRenderableWidget} draw themselves with no override at all,
 *       and an override only needs {@code super.extractRenderState(...)} first
 *       plus whatever it draws by hand.</li>
 *   <li>Backgrounds are a separate {@code extractBackground} hook whose default
 *       already does the right thing (transparent over the world, blurred
 *       panorama/menu background otherwise). Nothing here overrides it, and
 *       there is no manual {@code renderBackground(...)} call to make.</li>
 *   <li>Colors passed to {@code GuiGraphicsExtractor} are ARGB, so opaque white
 *       is {@code 0xFFFFFFFF} — a bare {@code 0xFFFFFF} is fully transparent.</li>
 * </ul>
 */
public class VaultScreen extends Screen {
    private static final int TAB_BUTTON_WIDTH = 56;
    private static final int TAB_BUTTON_SPACING = 60;
    private static final int TAB_BUTTON_HEIGHT = 20;
    private static final int TAB_BUTTON_Y = 20;
    private static final int TITLE_Y = 8;
    private static final int OPAQUE_WHITE = 0xFFFFFFFF;
    private static final int CLOSE_BUTTON_WIDTH = 120;
    private static final int CLOSE_BUTTON_HEIGHT = 20;
    private static final int CLOSE_BUTTON_BOTTOM_MARGIN = 26;
    /**
     * Same gold {@code WalletHud} uses for the corner balance, duplicated as a
     * plain value rather than by widening {@code WalletHud.COLOR_COINS}: unlike
     * {@link WalletHud#label}, {@link WalletHud#lastKnownBalance()} and the two
     * layout helpers below, this is a rendering constant with nothing to drift
     * out of sync — the two readouts only need to agree on the number, not
     * share a field for its color. ARGB.
     */
    private static final int COLOR_COINS = 0xFFFFD700;

    private final LinkManager linkManager;
    private final WalletHud walletHud;
    private final List<VaultTab> tabs;
    private VaultTab activeTab;
    /** The server that does the vault work, or null on one that does not and in singleplayer. */
    private final ServerGateway server;
    private int seenVersion;

    /**
     * Built at most once per screen, by {@link #client()}. Every
     * {@link VaultApiClient} owns its own {@link java.net.http.HttpClient} and
     * therefore its own (initially empty) connection pool, so the old
     * build-a-new-one-per-call shape meant every tab load and every Shop trade
     * paid full TCP connection setup with nothing ever reused. One instance per
     * screen lets the keep-alive connection from the tab's first request serve
     * every later one.
     *
     * <p>Caching is safe because the bearer token cannot change underneath a
     * screen that is using it. {@link LinkManager#buildClient} reads
     * {@code currentToken}, which only changes in {@code saveToken} (the link
     * flow completing) or {@code unlink} — and nothing in the mod calls
     * {@code unlink}. As for the link flow: the tab list above is fixed at
     * construction time, so a screen built while {@code LINKED} has a token
     * already, and a screen built while not linked gets only {@link LinkTab},
     * which never calls this method. {@code LinkTab} tells the player to reopen
     * the screen after linking precisely because its own screen instance has no
     * vault tabs to serve — and the reopened screen is a new {@code
     * VaultScreen}, hence a new client built against the new token.
     */
    private VaultApiClient client;

    public VaultScreen(LinkManager linkManager, WalletHud walletHud) {
        super(Component.literal("MMO CPG Vault"));
        this.linkManager = linkManager;
        this.walletHud = walletHud;
        this.server = ServerGateway.active() ? ServerGateway.get() : null;
        if (server != null) {
            this.tabs = List.of(new MyVaultTab(), new ServerImportTab(server), new ServerCheckoutTab(server),
                new ServerShopTab(server), new ServerLinkTab(server));
            boolean unlinked = server.status() != null && !server.status().linked();
            this.activeTab = tabs.get(unlinked ? tabs.size() - 1 : 0);
            this.seenVersion = server.version();
            return;
        }
        boolean linked = linkManager.getState() == LinkManager.State.LINKED;
        this.tabs = linked
            ? List.of(new MyVaultTab(), new ImportTab(), new CheckoutTab(), new ShopTab(), new LinkTab())
            : List.of(new LinkTab());
        this.activeTab = tabs.get(0);
    }

    /** Follows what the server says, and changes over if the server's offer arrived after this screen opened. */
    @Override
    public void tick() {
        super.tick();
        if ((server != null) != ServerGateway.active()) {
            activeTab.discard();
            this.minecraft.gui.setScreen(new VaultScreen(linkManager, walletHud));
        } else if (server != null && server.version() != seenVersion) {
            rebuild();
        }
    }

    /** Builds the active tab again, as after a resize. */
    void rebuild() {
        if (server != null) {
            seenVersion = server.version();
        }
        this.rebuildWidgets();
    }

    public LinkManager linkManager() {
        return linkManager;
    }

    /**
     * The vault client for this screen's lifetime.
     *
     * <p>Not synchronized and not {@code volatile}: this is only ever called
     * from the render thread. {@code ShopTab} is the one tab that makes a vault
     * call off-thread, and it resolves the client here, on the render thread,
     * before handing the work to its background executor — see
     * {@code ShopTab.dispatchTrade}.
     */
    public VaultApiClient client() {
        if (client == null) {
            client = linkManager.buildClient();
        }
        return client;
    }

    /**
     * {@code Screen.font} is {@code protected} and {@code Screen} lives in a
     * different package, so a {@link VaultTab} cannot read it off this screen
     * directly no matter what package the tab is in — protected access reaches
     * an inherited member only from inside a subclass, on itself. Hence the
     * getter (and the widened {@link #addRenderableWidget} below).
     */
    public Font font() {
        return this.font;
    }

    /**
     * Widened to {@code public} so {@link VaultTab} implementations can add
     * their widgets. {@code Screen.addRenderableWidget} is {@code protected},
     * and protected access reaches a subclass member only from inside that
     * subclass — being in the same package as {@code VaultScreen} is not
     * enough, because {@code Screen} itself lives in a different package. An
     * override that only widens access is legal and keeps the call site
     * spelled exactly as it is on any other {@code Screen}.
     */
    @Override
    public <T extends GuiEventListener & Renderable & NarratableEntry> T addRenderableWidget(T widget) {
        return super.addRenderableWidget(widget);
    }

    /**
     * Widened for the same reason as {@link #addRenderableWidget}, and used by
     * {@code ShopTab} to take scrolled-away rows back off the screen without
     * going through {@link #rebuildWidgets} — which would re-run {@code init()}
     * and, with it, the tab's blocking vault fetch, once per wheel notch.
     */
    @Override
    public void removeWidget(GuiEventListener widget) {
        super.removeWidget(widget);
    }

    @Override
    protected void init() {
        int tabX = this.width / 2 - (tabs.size() * TAB_BUTTON_SPACING) / 2;
        for (VaultTab tab : tabs) {
            Button tabButton = Button.builder(Component.literal(tab.label()), b -> switchTo(tab))
                .bounds(tabX, TAB_BUTTON_Y, TAB_BUTTON_WIDTH, TAB_BUTTON_HEIGHT)
                .build();
            this.addRenderableWidget(tabButton);
            tabX += TAB_BUTTON_SPACING;
        }
        activeTab.build(this);

        // ESC already closes this screen via Screen's default onClose() ->
        // shouldCloseOnEsc() (true by default) -> minecraft.gui.setScreen(null).
        // This button is the same call, just discoverable without knowing that.
        this.addRenderableWidget(Button.builder(Component.literal("Back to Game"), b -> this.onClose())
            .bounds(this.width / 2 - CLOSE_BUTTON_WIDTH / 2, this.height - CLOSE_BUTTON_BOTTOM_MARGIN,
                CLOSE_BUTTON_WIDTH, CLOSE_BUTTON_HEIGHT)
            .build());
    }

    private void switchTo(VaultTab tab) {
        // Invalidates any build()-time fetch the tab being left still has
        // outstanding, so a late answer cannot add widgets to whichever tab
        // ends up active by the time it lands — see VaultTab.discard()'s
        // javadoc for the report this fixes. Must run before activeTab is
        // reassigned, since discard() has no other way to know which tab it
        // is being called on is the one being left.
        this.activeTab.discard();
        this.activeTab = tab;
        // rebuildWidgets() is the framework's own re-layout entry point:
        // clearWidgets() + clearFocus() + init() + setInitialFocus(). The
        // plan's original clearWidgets() + init() skips the focus half.
        //
        // Running it from inside a tab button's own onPress is safe, but not
        // because the focus reset covers everything:
        // ContainerEventHandler.mouseClicked resolves the clicked child up
        // front via getChildAt() and only then dispatches, so clearing
        // `children` inside the handler cannot provoke a
        // ConcurrentModificationException. It does still call
        // setFocused(clickedWidget) after this returns, which re-points
        // `focused` at the tab button that was just discarded. That leftover
        // is inert: the widget is no longer in `renderables` so nothing draws
        // it, Tab navigation falls back to the first child because
        // indexOf(focused) returns -1, and re-activating it with Enter just
        // calls switchTo() for the already-active tab, which is idempotent.
        this.rebuildWidgets();
    }

    /**
     * Offers the wheel to the active tab once the screen's own widgets have
     * declined it.
     *
     * <p>{@code super} first, not last: {@code ContainerEventHandler}'s default
     * hands the event to the widget under the cursor and reports whether that
     * widget consumed it. No tab adds a scroll-aware widget today — a
     * {@code Button} declines — so this always falls through, but a tab that
     * later adds a real {@code AbstractScrollArea} should get the wheel while the
     * cursor is over it rather than have the tab-level handler swallow it first.
     */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)) {
            return true;
        }
        return activeTab.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        graphics.centeredText(this.font, this.getTitle(), this.width / 2, TITLE_Y, OPAQUE_WHITE);
        activeTab.renderExtra(graphics, mouseX, mouseY, delta);
        renderCoinBalance(graphics);
    }

    /**
     * Issue #82: the coin balance vanishes along with the rest of the in-world
     * HUD the instant this screen opens (see {@code WalletHud}'s class javadoc —
     * that is deliberate for the HUD layer), so this draws {@code WalletHud}'s
     * own already-polled number a second time, here, instead of building a
     * second poller. Drawn once per frame regardless of {@link #activeTab} —
     * not from inside any tab's {@code renderExtra} — so it stays visible across
     * every tab rather than only the one that happened to add it.
     *
     * <p>Reuses {@code WalletHud}'s exact bottom-right corner spot (same
     * {@code label}/{@code labelLeft}/{@code labelTop} helpers it uses for the
     * HUD layer) rather than inventing a new position: every tab that draws rows
     * ({@code MyVaultTab}, {@code ImportTab}, {@code CheckoutTab}, {@code
     * ShopTab}) keeps its own content out of the bottom {@code BOTTOM_RESERVED}
     * (34px) band for the "Back to Game" button, and each tab's right-edge
     * scrollbar ({@code ScrollWindow}) stops at the bottom of its row list —
     * above that band, not inside it. The only thing occupying that band is this
     * screen's own {@code CLOSE_BUTTON_WIDTH}-wide "Back to Game" button, which
     * is horizontally centered ({@code width/2 &plusmn; CLOSE_BUTTON_WIDTH/2}),
     * so the bottom-right corner stays clear on every tab for any screen wide
     * enough for the close button itself to render sensibly.
     */
    private void renderCoinBalance(GuiGraphicsExtractor graphics) {
        Long balance = walletHud.lastKnownBalance();
        if (balance == null) {
            // Same "draw nothing until the first successful poll" rule
            // WalletHud.extractRenderState follows — see that method's javadoc
            // for why a placeholder or a zero would both be lying.
            return;
        }
        Component text = Component.literal(WalletHud.label(balance));
        graphics.text(
            this.font,
            text,
            WalletHud.labelLeft(graphics.guiWidth(), this.font.width(text)),
            WalletHud.labelTop(graphics.guiHeight()),
            COLOR_COINS);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
