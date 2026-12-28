package dev.nategriff.mmocpg.gui;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * One tab's content within {@link VaultScreen} — link, wallet, my vault,
 * import, checkout, shop.
 *
 * <p>MC 26.2 has no {@code render(DrawContext, ...)} on {@code Screen}: the
 * screen's widgets render themselves out of {@code Screen.extractRenderState},
 * and anything drawn by hand goes through the {@link GuiGraphicsExtractor}
 * handed to that same method. So a tab that only needs buttons/labels can just
 * add them in {@link #build} and never touch {@link #renderExtra} at all.
 */
public interface VaultTab {
    String label();

    /**
     * Called every time this tab becomes the active one (and on every screen
     * re-layout): add widgets via {@code screen.addRenderableWidget(...)}.
     *
     * <p>A tab that also draws by hand in {@link #renderExtra} should stash the
     * {@code screen} it was built against here — {@code renderExtra} needs the
     * screen's {@code font()} and dimensions and is not handed them itself.
     */
    void build(VaultScreen screen);

    /**
     * Called every frame this tab is active, after the screen's widgets and its
     * own chrome have been extracted.
     */
    default void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {}

    /**
     * Called when the wheel turns over {@link VaultScreen} and none of the
     * screen's own widgets consumed the event. Return {@code true} if this tab
     * did — the screen passes that straight back to Minecraft.
     *
     * <p>A tab that draws its content by hand rather than as an
     * {@code AbstractScrollArea} widget has no other way to hear about the
     * wheel: MC 26.2 routes scrolls through
     * {@code ContainerEventHandler.mouseScrolled}, which only offers them to the
     * child widget under the cursor. Defaults to declining, like
     * {@link #renderExtra} defaults to drawing nothing, so only the tabs that
     * need it override it.
     *
     * <p>Parameters mirror
     * {@code GuiEventListener.mouseScrolled(double, double, double, double)} as
     * MC 26.2 spells it: cursor position first, then the horizontal and vertical
     * wheel deltas.
     */
    default boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        return false;
    }

    /**
     * Called on the tab {@link VaultScreen#switchTo} is switching <em>away</em>
     * from, right before it hands the screen to the newly active one.
     *
     * <p>Exists for {@link MyVaultTab}, {@link CheckoutTab} and {@link
     * ShopTab}'s listing fetch (issue #46's second pass): each dispatches its
     * {@link #build}-time vault call to a background executor and applies the
     * answer later, on the render thread, guarded by a per-instance generation
     * counter that discards the answer if {@link #build} has run again since —
     * the "switched away and back to the <em>same</em> tab before the fetch
     * landed" case. What that guard does not cover is switching away to a
     * <em>different</em> tab and never coming back: nothing previously told an
     * inactive tab it had stopped being the one on screen, so its fetch — not
     * stale by its own generation check, since {@link #build} was never called
     * again — would land and add its widgets to {@link VaultScreen} regardless
     * of which tab the player was actually looking at, landing on top of (or
     * underneath) whatever the newly active tab had already built. A live
     * report confirmed exactly this: switch to Checkout while a Shop fetch was
     * still outstanding, switch back to Shop, and Checkout's Claim button (or
     * checkboxes) would appear once its own fetch finally landed, stacked with
     * Shop's rows rather than gone.
     *
     * <p>The fix is this method: {@link VaultScreen#switchTo} calls it on the
     * tab being switched away from, and the three tabs above override it to
     * bump their own generation counter — the exact field their {@code
     * build}-time fetch's completion callback already checks — so a fetch
     * dispatched by a tab that has since been switched away from is treated
     * exactly like one superseded by a same-tab rebuild: discarded when it
     * lands, without ever touching a widget. Default no-op, since most tabs
     * ({@link LinkTab}, {@link ImportTab}) make no {@link #build}-time vault
     * call and have no in-flight fetch a switch-away could ever need to
     * invalidate.
     */
    default void discard() {}
}
