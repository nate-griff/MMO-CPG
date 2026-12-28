package dev.nategriff.mmocpg.gui;

import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link PermissionGate#hasGamemasterPermission}, the pure predicate
 * behind issue #59's fix. No live game is needed: {@link PermissionSet} is a
 * plain single-method interface, and {@link LevelBasedPermissionSet}'s
 * {@code ALL}/{@code MODERATOR}/{@code GAMEMASTER}/{@code ADMIN}/{@code
 * OWNER} constants and {@link PermissionSet#NO_PERMISSIONS}/{@link
 * PermissionSet#ALL_PERMISSIONS} are ordinary static fields, not registry
 * content — none of them require {@code Bootstrap.bootStrap()} the way
 * {@code CheckoutTabTest}'s item/enchantment fixtures do.
 *
 * <p>{@code LevelBasedPermissionSet}'s level boundary was corroborated by
 * disassembling its default {@code hasPermission}: it compares {@code
 * PermissionLevel} ordinals via {@code isEqualOrHigherThan}, so {@code
 * GAMEMASTER} (ordinal 2) clears {@code Permissions.COMMANDS_GAMEMASTER} and
 * {@code MODERATOR} (ordinal 1) does not — the exact server-side boundary
 * this gate exists to mirror. See {@link PermissionGate}'s class javadoc for
 * the full corroboration.
 */
class PermissionGateTest {

    @Test
    void gamemasterLevelClearsTheGate() {
        assertTrue(PermissionGate.hasGamemasterPermission(LevelBasedPermissionSet.GAMEMASTER));
    }

    /** Admin and owner are strictly higher levels than gamemaster, so they must clear it too. */
    @Test
    void higherThanGamemasterLevelsAlsoClearTheGate() {
        assertTrue(PermissionGate.hasGamemasterPermission(LevelBasedPermissionSet.ADMIN));
        assertTrue(PermissionGate.hasGamemasterPermission(LevelBasedPermissionSet.OWNER));
    }

    /** Moderator (op level 1) is one level below gamemaster (op level 2) and must not pass. */
    @Test
    void moderatorLevelDoesNotClearTheGate() {
        assertFalse(PermissionGate.hasGamemasterPermission(LevelBasedPermissionSet.MODERATOR));
    }

    @Test
    void noPermissionsNeverClearsTheGate() {
        assertFalse(PermissionGate.hasGamemasterPermission(PermissionSet.NO_PERMISSIONS));
    }

    /** A cheats-enabled singleplayer world grants the "all permissions" set, not a level. */
    @Test
    void allPermissionsClearsTheGate() {
        assertTrue(PermissionGate.hasGamemasterPermission(PermissionSet.ALL_PERMISSIONS));
    }

    /**
     * The defensive half of the brief: a {@code null} permission state must
     * never be read as "permission granted." This should never happen off a
     * real, connected {@code LocalPlayer} (its field starts at {@code
     * PermissionSet.NO_PERMISSIONS}), but the fail-closed contract has to
     * hold regardless.
     */
    @Test
    void nullPermissionsFailsClosed() {
        assertFalse(PermissionGate.hasGamemasterPermission(null));
    }

    /**
     * An exception from the underlying check must also fail closed rather
     * than propagate or be mistaken for permission granted — the brief's
     * "never treat ... an exception ... as assume permission granted" rule.
     */
    @Test
    void anExceptionFromTheUnderlyingCheckFailsClosed() {
        PermissionSet throwing = permission -> {
            throw new IllegalStateException("simulated permission read failure");
        };

        assertFalse(PermissionGate.hasGamemasterPermission(throwing));
    }

    /** Sanity check that the gate really is keyed on COMMANDS_GAMEMASTER and not some other constant. */
    @Test
    void gateChecksTheGamemasterPermissionConstant() {
        PermissionSet onlyGamemaster = permission -> permission == Permissions.COMMANDS_GAMEMASTER;

        assertTrue(PermissionGate.hasGamemasterPermission(onlyGamemaster));
    }
}
