package dev.nategriff.mmocpg.gui;

/**
 * What an import or sell run asks about the live game between stacks. The
 * defaults are for tests, which have no game.
 */
interface RemovalContext {
    String PLAYER_LEFT = "you left the world or died, so the rest was left alone";

    String NOT_SAVED = "the world could not be saved, so the rest was left alone";

    /**
     * Whether the player the run started with is still in the world and alive.
     * A dead player can still hold items when the world keeps inventories, but
     * a removal can't be confirmed for them, so no further stack may be tried.
     * Render thread only.
     */
    default boolean playerStillHere() {
        return true;
    }

    /**
     * What to tell the player about the last unconfirmed removal if the item may
     * be gone, or {@code null} if it is still in the inventory. Render thread only.
     */
    default String unconfirmedNote() {
        return null;
    }

    /**
     * Saves the world after a confirmed removal and before the vault call that
     * credits it, and waits for it. Background thread only. If it answers
     * {@code false}, the run still credits this stack, because it is already
     * gone, and then stops.
     */
    default boolean saveWorld() {
        return true;
    }

    /**
     * Whether {@link #saveWorld} really saves the world the item left. Only then
     * may an unanswered request be kept for later: on someone else's server a
     * rollback could bring the item back, and sending later would duplicate it.
     */
    default boolean savesWorld() {
        return false;
    }
}
