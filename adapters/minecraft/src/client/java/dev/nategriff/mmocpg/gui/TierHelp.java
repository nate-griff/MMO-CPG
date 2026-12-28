package dev.nategriff.mmocpg.gui;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;

/**
 * The one element on a vault tab that explains the vault: a small button whose
 * tooltip says what the {@code T<n>} on every row actually means.
 *
 * <p>Issue #24's second half. Tier is the only number on these screens that is
 * not a Minecraft concept — it is the vault's own cross-game power rating — so
 * a player who has never read the dashboard has no way to guess what {@code T10}
 * is telling them, and until now the only place that was written down was
 * outside the game. This puts it one hover away from the rows it describes.
 *
 * <h2>Why a tooltip on a widget rather than a line of text</h2>
 *
 * <p>The explanation is worth two sentences and the rows are worth the space, so
 * it cannot live permanently on screen — {@link MyVaultTab} already has to
 * truncate its list on a default-scaled window. A tooltip is the game's own
 * answer to that trade, and it needs a real widget to hang off: {@code
 * AbstractWidget.extractRenderState} is {@code final}, sets {@code isHovered}
 * from the cursor, and then calls {@code extractTooltipForNextRenderPass}, which
 * hands both {@code isHovered()} and {@code isFocused()} to a {@code
 * WidgetTooltipHolder} whose delay defaults to {@code Duration.ZERO} — verified
 * against 26.2's own bytecode, not carried over from an older version. So the
 * text shows immediately on hover, and also on keyboard focus when the last
 * input was a key, which is the only way a player navigating with Tab would ever
 * see it.
 *
 * <p>{@code Button.Builder.tooltip(Tooltip)} exists in 26.2 (checked with {@code
 * javap} against the Loom-cached jar, alongside {@code Tooltip.create(Component)}
 * — which is a plain constructor call and so is safe to build headless, as
 * {@code MyVaultTabTest} relies on).
 *
 * <h2>Why one per tab, and why it does nothing when pressed</h2>
 *
 * <p>One, not one per row: every row on a tab means the same thing by {@code
 * T<n>}, so N identical tooltips would be N chances to cover the row underneath
 * with the same paragraph. It goes on the tabs that actually print a tier —
 * {@link MyVaultTab} and {@link CheckoutTab} — and nowhere else; {@link ImportTab}
 * lists items that are still in the player's hands and have no vault tier yet.
 *
 * <p>The press is deliberately inert. A button is the widget a player already
 * knows to point at, which is the whole reason this is one, but there is nothing
 * further to open: the tooltip <em>is</em> the content, and the alternatives
 * (pinning the paragraph over the rows, or writing it to chat behind a screen
 * that covers the chat) would both cost more than they explain.
 */
final class TierHelp {
    /**
     * Wide enough for {@link #LABEL} at the standard 9px font (~65px) with the
     * usual button padding, and narrow enough that {@link CheckoutTab} can put
     * it beside the start button without either reaching the scrollbar gutter on
     * the narrowest window Minecraft's GUI scaling produces.
     */
    static final int WIDTH = 80;
    /** Matches the other control-line widgets in {@link ImportTab} and {@link CheckoutTab}. */
    static final int HEIGHT = 16;

    static final String LABEL = "What's a tier?";

    /**
     * Two sentences: what the number is, and why it exists at all. Kept to that
     * because a tooltip wraps at 170px and anything longer would cover the list
     * it is annotating.
     */
    static final String EXPLANATION =
        "T1-T10 is how strong the vault rates an item — material sets the base, "
            + "enchantments raise it, 10 is the cap. The tier travels with the item, so "
            + "another game can place it fairly or turn it down as too strong.";

    private TierHelp() {}

    /** The button, positioned by its top-left corner; see {@link #WIDTH}/{@link #HEIGHT} for its size. */
    static Button button(int x, int y) {
        return Button.builder(Component.literal(LABEL), b -> {})
            .bounds(x, y, WIDTH, HEIGHT)
            .tooltip(Tooltip.create(Component.literal(EXPLANATION)))
            .build();
    }
}
