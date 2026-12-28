package dev.nategriff.mmocpg;

import dev.nategriff.mmocpg.gui.VaultUrlSettingsScreen;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;

/**
 * Adds a "Vault Settings" button to Minecraft's title screen, and only the
 * title screen — issue #47's design decision is that the vault base URL is
 * changeable from the main menu and nowhere reachable from inside a
 * world/session. That constraint is enforced entirely by this class not
 * having a counterpart anywhere else: there is deliberately no equivalent
 * button wired into {@code VaultScreen} or any of its tabs, so there is
 * nothing further to check at runtime.
 *
 * <h2>Why {@code ScreenEvents.AFTER_INIT} + an {@code instanceof} check is
 * actually correct here, not just convenient</h2>
 *
 * <p>{@code ScreenEvents.AFTER_INIT} is not a per-screen-type hook. Fabric
 * API's {@code fabric-screen-api-v1} mixes its {@code ScreenMixin} into
 * {@code net.minecraft.client.gui.screens.Screen} itself — the common base
 * class — injecting into that base class's own {@code init(int, int)}. So
 * the event fires once for every {@code Screen} subtype's init, on every
 * screen the game ever opens, and the listener's signature reflects that:
 * {@code (Minecraft, Screen, int, int)} hands back a plain {@code Screen},
 * never anything narrower. There is no {@code TitleScreen}-specific variant
 * to opt into instead — checking {@code instanceof TitleScreen} inside the
 * listener, as this class does, is the only way to scope this to one screen.
 *
 * <p>This was confirmed by disassembling this exact project's own dependency
 * jar — {@code fabric-screen-api-v1-5.1.0+48e3c0b09e.jar}, pulled from this
 * machine's Gradle cache at
 * {@code ~/.gradle/caches/modules-2/files-2.1/net.fabricmc.fabric-api/fabric-screen-api-v1/}
 * — via {@code javap} (no sources jar was available for this artifact, so
 * this is bytecode, not a tutorial's word for it):
 * <ul>
 *   <li>{@code net.fabricmc.fabric.mixin.screen.ScreenMixin} has exactly one
 *       {@code afterInitScreen}/{@code afterInit} pair of injected methods,
 *       and they are mixed into {@code Screen}, not {@code TitleScreen} or
 *       any other concrete screen class.</li>
 *   <li>{@code ScreenEvents$AfterInit.afterInit} is declared
 *       {@code (Minecraft, Screen, int, int)} — confirming the event object
 *       handed to every listener is a bare {@code Screen}.</li>
 * </ul>
 *
 * <p>Because {@code init()} re-runs on every resize as well as on the
 * screen's first creation — vanilla's own resize handling clears every
 * widget and calls {@code init()} again, which is how vanilla's own
 * title-screen buttons stay correctly positioned after a resize — this
 * listener re-adds the button on every resize too. That is the correct
 * behaviour, not a leak: the old widget set (this button included) was just
 * discarded along with everything else, so re-adding is what keeps this
 * button present at all after the first resize rather than a stale,
 * mis-positioned extra copy accumulating.
 *
 * <h2>Why {@code Screens.getWidgets}, not a mixin of our own</h2>
 *
 * <p>{@code Screen.addRenderableWidget} is {@code protected}, so nothing
 * outside a {@code Screen} subclass can call it directly on someone else's
 * screen instance — this class is neither a {@code Screen} nor in its
 * package. {@code net.fabricmc.fabric.api.client.screen.v1.Screens.getWidgets}
 * is Fabric API's sanctioned public entry point for exactly this: the same
 * disassembly shows it returns a
 * {@code net.fabricmc.fabric.impl.client.screen.ButtonList} that wraps the
 * screen's real {@code renderables}/{@code narratables}/{@code children}
 * lists directly (obtained through {@code ScreenMixin}'s own accessors) and
 * overrides {@code add(int, AbstractWidget)} to write through to all three —
 * so calling {@code .add(button)} on it has the identical effect to calling
 * {@code addRenderableWidget} from inside the screen itself, without this
 * mod needing a mixin of its own into vanilla's {@code TitleScreen}.
 */
public final class TitleScreenVaultSettingsButton {
    private static final int BUTTON_WIDTH = 100;
    private static final int BUTTON_HEIGHT = 20;
    private static final int EDGE_MARGIN = 4;

    private TitleScreenVaultSettingsButton() {
    }

    public static void register(LinkManager linkManager) {
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (!(screen instanceof TitleScreen titleScreen)) {
                return;
            }
            Button button = Button.builder(Component.literal("Vault Settings"),
                    b -> client.gui.setScreen(new VaultUrlSettingsScreen(titleScreen, linkManager)))
                .bounds(EDGE_MARGIN, scaledHeight - EDGE_MARGIN - BUTTON_HEIGHT, BUTTON_WIDTH, BUTTON_HEIGHT)
                .build();
            Screens.getWidgets(titleScreen).add(button);
        });
    }
}
