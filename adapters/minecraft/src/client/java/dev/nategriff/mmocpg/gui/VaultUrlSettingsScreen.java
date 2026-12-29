package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.LinkManager;
import dev.nategriff.mmocpg.VaultAddress;
import dev.nategriff.mmocpg.VaultConfig;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Path;

/**
 * The issue #47 title-screen settings screen: lets the player change the
 * vault base URL without a game relaunch. Reachable only from
 * {@code TitleScreenVaultSettingsButton}'s button on the title screen — see
 * that class's javadoc for why the "main menu only" design decision needs no
 * runtime enforcement beyond simply not adding a second entry point anywhere
 * else (in particular, not in {@link VaultScreen} or any of its tabs).
 *
 * <h2>Layout</h2>
 *
 * <p>One {@link EditBox}, pre-filled with the current base URL; a Save
 * button; and a Back button that also doubles as "cancel" (and as what
 * {@code Escape} triggers, via {@code Screen}'s default
 * {@code shouldCloseOnEsc()}/{@code onClose()} — left un-overridden here
 * except to point {@code onClose()} back at the title screen instead of
 * {@code null}, the same one-purpose override {@code VaultScreen}'s own
 * "Back to Game" button javadoc describes for its screen).
 *
 * <h2>Why Save does not itself navigate back</h2>
 *
 * <p>The brief this was built from describes Save as "returns to the title
 * screen — probably with a brief on-screen confirmation". Auto-closing on a
 * timer would need this screen to tick and track elapsed time for something
 * that is otherwise stateless, and a toast that survives the screen change
 * would need a {@code SystemToast} id this mod doesn't have one of (vanilla's
 * are a fixed enum). Instead, Save leaves the player on this screen and shows
 * the result inline — success or the specific validation/IO failure — and
 * Back is what actually leaves, whether or not Save was ever pressed. This
 * reads the same whether the player saves-then-leaves or decides not to
 * save at all, and needs no timer.
 *
 * <h2>Testability split</h2>
 *
 * <p>{@link #applyBaseUrlChange} holds every part of "what Save does" that
 * doesn't need a live {@link EditBox} or a live {@link FabricLoader} config
 * dir — URL validation, the {@link VaultConfig#save} call, and the
 * save-then-{@link LinkManager#setBaseUrl} sequencing (which is what
 * actually triggers {@link LinkManager}'s own {@code unlink()}, since issue
 * #47 requires that a URL change clears the old vault's now-meaningless
 * bearer token — see {@code LinkManager.setBaseUrl}'s javadoc for why that
 * call lives there rather than being a second, separate step this screen has
 * to remember to make). {@link #init} and the button's {@code onPress} are
 * the only parts left that actually need a running game, matching the split
 * {@code CheckoutTab}/{@code ShopTab} use between their own package-private
 * testable methods and their widget-building.
 */
public class VaultUrlSettingsScreen extends Screen {
    private static final int FIELD_WIDTH = 300;
    private static final int FIELD_HEIGHT = 20;
    private static final int BUTTON_WIDTH = 100;
    private static final int BUTTON_HEIGHT = 20;
    private static final int BUTTON_GAP = 10;
    private static final int OPAQUE_WHITE = 0xFFFFFFFF;
    private static final int OPAQUE_RED = 0xFFFF5555;
    private static final int STATUS_MAX_WIDTH = 320;

    /** What {@link #applyBaseUrlChange} decided, for {@link #renderExtra} to draw. */
    record SaveResult(boolean success, String message) {
        static SaveResult success(String message) {
            return new SaveResult(true, message);
        }

        static SaveResult failure(String message) {
            return new SaveResult(false, message);
        }
    }

    private final Screen parent;
    private final LinkManager linkManager;
    private EditBox urlField;

    /**
     * Render-thread only, like every other tab/screen status field in this
     * package ({@code LinkTab}'s own is the one exception, and only because
     * it is written from {@code LinkManager}'s poll thread — see its
     * javadoc). Both the write (Save's {@code onPress}) and the read
     * ({@link #renderExtra}) happen on the render thread here, so there is
     * no cross-thread visibility question and no need for {@code volatile}.
     */
    private SaveResult lastResult;

    public VaultUrlSettingsScreen(Screen parent, LinkManager linkManager) {
        super(Component.literal("Vault Settings"));
        this.parent = parent;
        this.linkManager = linkManager;
    }

    @Override
    protected void init() {
        int fieldX = this.width / 2 - FIELD_WIDTH / 2;
        int fieldY = this.height / 2 - FIELD_HEIGHT / 2;

        urlField = new EditBox(this.font, fieldX, fieldY, FIELD_WIDTH, FIELD_HEIGHT,
            Component.literal("Vault base URL"));
        urlField.setMaxLength(256);
        urlField.setValue(linkManager.baseUrl());
        this.addRenderableWidget(urlField);
        this.setInitialFocus(urlField);

        int buttonY = fieldY + FIELD_HEIGHT + BUTTON_GAP;
        this.addRenderableWidget(Button.builder(Component.literal("Save"), b -> onSave())
            .bounds(this.width / 2 - BUTTON_WIDTH - BUTTON_GAP / 2, buttonY, BUTTON_WIDTH, BUTTON_HEIGHT)
            .build());
        this.addRenderableWidget(Button.builder(Component.literal("Back"), b -> this.onClose())
            .bounds(this.width / 2 + BUTTON_GAP / 2, buttonY, BUTTON_WIDTH, BUTTON_HEIGHT)
            .build());
    }

    private void onSave() {
        Path configDir = FabricLoader.getInstance().getConfigDir();
        lastResult = applyBaseUrlChange(configDir, linkManager, urlField.getValue());
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(parent);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        graphics.centeredText(this.font, this.getTitle(), this.width / 2, 8, OPAQUE_WHITE);

        SaveResult result = this.lastResult;
        if (result == null) {
            return;
        }
        int wrapWidth = Math.min(STATUS_MAX_WIDTH, Math.max(80, this.width - 40));
        graphics.textWithWordWrap(
            this.font,
            Component.literal(result.message()),
            this.width / 2 - wrapWidth / 2,
            this.height / 2 + FIELD_HEIGHT + BUTTON_GAP + BUTTON_HEIGHT + BUTTON_GAP,
            wrapWidth,
            result.success() ? OPAQUE_WHITE : OPAQUE_RED
        );
    }

    /**
     * Validates {@code candidateUrl}, persists it via {@link VaultConfig#save}
     * and — only once that succeeds — points {@code linkManager} at it.
     * Package-private and free of any {@code Screen}/{@code EditBox}/
     * {@code FabricLoader} dependency so {@code VaultUrlSettingsScreenTest}
     * can drive it directly: a {@code @TempDir} stands in for the config dir,
     * a real {@link LinkManager} built against it stands in for the live one,
     * and the return value plus the {@code LinkManager}'s post-call state are
     * both directly assertable without a running game.
     *
     * <p>Trims {@code candidateUrl} before validating — an {@link EditBox} a
     * player can paste into is exactly the kind of field that picks up
     * incidental leading/trailing whitespace, and that whitespace would
     * otherwise fail {@link VaultConfig#isValidBaseUrl}'s scheme-prefix check
     * for a URL that is, in every way that matters, valid.
     *
     * <p>Does not clobber {@code useNamespacedCommands}: it reads the current
     * value straight from {@code linkManager} (the same value the running mod
     * is already using this session) and carries it through to the
     * {@link VaultConfig.Settings} this writes, rather than defaulting it —
     * this screen has no UI for that setting, so it is not this screen's to
     * change.
     */
    static SaveResult applyBaseUrlChange(Path configDir, LinkManager linkManager, String candidateUrl) {
        String trimmed = candidateUrl == null ? "" : candidateUrl.trim();
        if (!VaultConfig.isValidBaseUrl(trimmed)) {
            return SaveResult.failure(
                "Not a valid vault URL - must start with http:// or https://, e.g. http://localhost:8080");
        }

        try {
            VaultConfig.save(configDir, new VaultConfig.Settings(trimmed, linkManager.useNamespacedCommands()));
        } catch (IOException e) {
            return SaveResult.failure("Could not save vault-config.json: " + e.getMessage());
        }

        // Computed before setBaseUrl() (which makes the identical comparison
        // internally to decide whether to unlink) purely so this message is
        // accurate about what just happened - see LinkManager.setBaseUrl's
        // javadoc for why an unchanged URL deliberately does not unlink.
        boolean urlChanged = !trimmed.equals(linkManager.baseUrl());
        linkManager.setBaseUrl(trimmed);

        String saved = urlChanged
            ? "Saved. Your previous link (if any) was cleared - open the vault in-game to relink."
            : "Saved.";
        return SaveResult.success(VaultAddress.sendsUnencrypted(trimmed)
            ? saved + " Warning: this address uses http://, so your link is sent unencrypted. Use https:// "
                + "unless you trust the whole network."
            : saved);
    }
}
