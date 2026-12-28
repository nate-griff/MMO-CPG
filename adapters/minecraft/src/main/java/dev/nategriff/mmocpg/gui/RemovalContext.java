package dev.nategriff.mmocpg.gui;

/**
 * What an import or sell run asks about the live game between stacks. The
 * defaults are for tests, which have no game.
 */
interface RemovalContext {
    String PLAYER_LEFT = "you left the world or respawned, so the rest was left alone";

    /** Whether the player the run started with is still the one in the world. Render thread only. */
    default boolean playerStillHere() {
        return true;
    }
}
