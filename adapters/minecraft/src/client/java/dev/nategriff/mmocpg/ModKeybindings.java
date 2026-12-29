package dev.nategriff.mmocpg;

import com.mojang.blaze3d.platform.InputConstants;
import dev.nategriff.mmocpg.gui.VaultScreen;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

/**
 * Registers the mod's keybind (default {@code V}) and the client tick hook that
 * acts on it.
 *
 * <p>MC 26.2 API notes, since these differ from most Fabric material online:
 * <ul>
 *   <li>The Fabric helper is {@code KeyMappingHelper.registerKeyMapping} and the
 *       vanilla type is {@link KeyMapping} — there is no {@code KeyBindingHelper}
 *       or {@code KeyBinding} in this version.</li>
 *   <li>{@link KeyMapping.Category} is a {@code record Category(Identifier id)},
 *       not a raw string. Custom categories go through
 *       {@code KeyMapping.Category.register(Identifier)}, which throws if the
 *       same id is registered twice — hence the {@code static final} field
 *       rather than an inline call at each use site.</li>
 *   <li>The pressed-check is {@link KeyMapping#consumeClick()}; {@code wasPressed()}
 *       does not exist here.</li>
 *   <li>Screen state lives on {@code Minecraft.gui}: {@code client.gui.screen()}
 *       reads it (nullable) and {@code client.gui.setScreen(Screen)} sets it.
 *       There is no {@code Minecraft.currentScreen} field.</li>
 * </ul>
 */
public class ModKeybindings {
    /**
     * Registered exactly once, at class-init. The lang key for its label is
     * {@code key.category.mmocpg.general} — {@code KeyMapping.Category.label()}
     * calls {@code Component.translatable(id.toLanguageKey("key.category"))},
     * and {@code Identifier.toLanguageKey(prefix)} yields
     * {@code prefix + "." + namespace + "." + path}.
     */
    private static final KeyMapping.Category CATEGORY =
        KeyMapping.Category.register(Identifier.fromNamespaceAndPath("mmocpg", "general"));

    private static KeyMapping openVaultKey;

    private ModKeybindings() {
    }

    /** What the player would press to open the vault screen, for the help page. */
    public static String openKeyName() {
        return openVaultKey == null ? "V" : openVaultKey.getTranslatedKeyMessage().getString();
    }

    public static void register(LinkManager linkManager, WalletHud walletHud) {
        // The raw name string is *also* the lang key: KeyMapping.createNameSupplier
        // calls Component.translatable(name) on it verbatim.
        openVaultKey = KeyMappingHelper.registerKeyMapping(
            new KeyMapping("key.mmocpg.open_vault", InputConstants.KEY_V, CATEGORY));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openVaultKey.consumeClick()) {
                // Only open when nothing else owns the screen, so pressing V with
                // the inventory/chat/another mod's GUI already up doesn't steal it.
                if (client.gui.screen() == null) {
                    client.gui.setScreen(new VaultScreen(linkManager, walletHud));
                }
            }
        });
    }
}
