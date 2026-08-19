package dev.nategriff.mmocpg.gui;

import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;

/**
 * Whether the connected player's own synced permission state clears the
 * gamemaster gate vanilla imposes on the two live-item-mutating commands this
 * mod sends: {@code /give} (used by {@link CheckoutTab#claim}) and {@code
 * /item replace entity ... with ...} (used by {@link
 * dev.nategriff.mmocpg.InventoryScanner#removeImportedStack}/{@link
 * dev.nategriff.mmocpg.InventoryScanner#reduceImportedStack}). Issue #59
 * added the first two call sites — {@link ImportTab#runImport} and {@link
 * CheckoutTab#claim} — and issue #76 added {@link ShopTab}'s two
 * inventory-sell entry points, {@link ShopTab#runInventorySell} and {@link
 * ShopTab#sellRowFromInventory(VaultScreen, String, Button)}, which minted/
 * removed without this same gate despite dispatching the identical {@code
 * /item replace} command.
 *
 * <h2>Why this exists at all</h2>
 *
 * <p>{@code LocalPlayer.connection.sendCommand(String)} — what every call
 * site above eventually uses — is fire-and-forget: it enqueues the command
 * packet and returns immediately, with no reply the client can use to learn
 * whether the server actually ran it. Without a client-side permission check
 * first, a claim on a fresh survival world (cheats off, no server op)
 * silently no-ops the {@code /give} while the vault is told the item was
 * successfully handed over and marks it {@code Consumed} — permanent, silent
 * item loss. An import or a Shop inventory-sell fails the opposite way: the
 * vault call is a plain HTTP request that always succeeds on its own terms
 * regardless of whether the paired {@code /item replace} actually landed, so
 * a rejected removal (pre-issues-#76/#78, immediately; post-fix, only once
 * confirmation is added to the picture — see {@code InventoryScanner}'s own
 * javadoc) leaves the player holding the physical stack <em>and</em> the
 * vault's credit for it — duplication, repeatable at will. Neither failure
 * produces an exception or a return value this mod can see; the only fix
 * available on the client is to not send the command at all when the gate is
 * not going to pass server-side anyway.
 *
 * <h2>The exact permission check, corroborated against the real 26.2 jar</h2>
 *
 * <p>Minecraft 26.2 replaced the old numeric {@code hasPermissions(int
 * level)} model with a {@code PermissionSet}/{@code Permission} system —
 * there is no int-based API left to call. Confirmed directly by
 * disassembling the real classes with {@code javap -p -c} against {@code
 * minecraft-merged-deobf-26.2.jar} (same jar/tool {@link CheckoutTab}'s own
 * javadoc already cites elsewhere in this class):
 *
 * <ul>
 *   <li>{@code ItemCommands.register} and {@code GiveCommand.register} both
 *       gate their top-level literal identically: {@code getstatic
 *       Commands.LEVEL_GAMEMASTERS; invokestatic Commands.hasPermission;
 *       invokevirtual LiteralArgumentBuilder.requires} — the same
 *       permission object gates both {@code /item} and {@code /give}.</li>
 *   <li>{@code Commands}'s static initializer builds {@code
 *       LEVEL_GAMEMASTERS} as {@code new PermissionCheck.Require(
 *       Permissions.COMMANDS_GAMEMASTER)} — read straight from the
 *       initializer's own bytecode ({@code getstatic
 *       Permissions.COMMANDS_GAMEMASTER; invokespecial
 *       PermissionCheck$Require."<init>"}).</li>
 *   <li>{@code Player.permissions()} returns a {@link PermissionSet};
 *       {@code LocalPlayer} overrides it with a real synced field ({@code
 *       private PermissionSet permissions;} plus a real {@code
 *       setPermissions(PermissionSet)}), and {@code setPermissions} is
 *       called five times from inside {@code
 *       LocalPlayer.handleEntityEvent(byte)} — the same entity-event
 *       channel vanilla has always used to push permission-level changes
 *       (op'd, cheats toggled) to the client, just carrying a {@code
 *       LevelBasedPermissionSet} constant instead of a raw int now. So
 *       reading {@code player.permissions()} fresh on every call, never
 *       cached, reflects whatever the player's level currently is, which can
 *       change mid-session.</li>
 *   <li>{@code PermissionSet.hasPermission(Permission)} is the query method
 *       (a single-abstract-method interface — {@code union} is a default),
 *       and {@code Permissions.COMMANDS_GAMEMASTER} is a plain {@code public
 *       static final Permission} field (a {@code
 *       Permission.HasCommandLevel} wrapping {@code
 *       PermissionLevel.GAMEMASTERS}) — the exact same object instance both
 *       commands' {@code requires} predicates check server-side. This is not
 *       an approximation of the server's gate; it is the same constant, read
 *       off the client's own synced copy of its permission state.</li>
 * </ul>
 *
 * <p>Verified separately: {@code LevelBasedPermissionSet}'s default {@code
 * hasPermission} compares {@code PermissionLevel} ordinals via {@code
 * isEqualOrHigherThan}, so {@code LevelBasedPermissionSet.GAMEMASTER}
 * (level {@code GAMEMASTERS}, ordinal 2) answers {@code true} for {@code
 * Permissions.COMMANDS_GAMEMASTER} and {@code LevelBasedPermissionSet.
 * MODERATOR} (ordinal 1) answers {@code false} — exactly the boundary this
 * gate needs to enforce, and real vanilla constants rather than a
 * reimplementation of the comparison, which is what makes {@link
 * PermissionGateTest} able to exercise this against the genuine {@link
 * PermissionSet} type with no live client at all.
 */
final class PermissionGate {
    private PermissionGate() {
    }

    /**
     * Fails closed: a {@code null} {@code permissions} (should never happen
     * off a real, connected {@code LocalPlayer} — its field starts as {@code
     * PermissionSet.NO_PERMISSIONS}, never {@code null} — but this must
     * never be misread as "permission granted" if it somehow did) or any
     * exception the underlying check throws both return {@code false}.
     * Never treat an unreadable answer as permission granted.
     *
     * <p>{@link PermissionSet} is a plain, single-method interface, so this
     * is testable with a hand-built or real static implementation — no live
     * client needed — the same "decide, don't act on a live object" split
     * {@link ImportTab#importSelected} already uses for its own live-player
     * dependency.
     */
    static boolean hasGamemasterPermission(PermissionSet permissions) {
        if (permissions == null) {
            return false;
        }
        try {
            return permissions.hasPermission(Permissions.COMMANDS_GAMEMASTER);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
