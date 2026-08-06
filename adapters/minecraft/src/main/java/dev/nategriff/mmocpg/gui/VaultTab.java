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
}
