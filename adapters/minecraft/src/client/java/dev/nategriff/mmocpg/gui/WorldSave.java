package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.MmoCpgMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Saves the singleplayer world between removing a stack and telling the vault
 * to credit it. Without that, a crash restores the stack from the last autosave
 * while the vault keeps its copy.
 *
 * <p>It is the same full, flushed save the claim uses ({@link
 * CheckoutTab#saveIntegratedServer}), not a save of the player alone. A stack
 * taken from a chest since the last autosave is still in that chest on disk, so
 * saving only the player would bring it back too.
 *
 * <p>The wait happens on the caller's background thread. It is bounded, because
 * a server that is shutting down may never run the task.
 *
 * <p>On a remote server there is nothing to save from here: that server saves on
 * its own schedule, and if it crashes first the stack comes back.
 */
final class WorldSave {
    private static final long TIMEOUT_MILLIS = 30_000;

    /** A thread per save, so a save that never returns cannot block a later one. */
    private static final Executor SAVE_THREAD = task -> {
        Thread t = new Thread(task, "mmocpg-world-save");
        t.setDaemon(true);
        t.start();
    };

    private WorldSave() {
    }

    /** The world this client hosts, or {@code null} on a remote server. */
    static IntegratedServer hostedServer() {
        Minecraft minecraft = Minecraft.getInstance();
        return minecraft.isLocalServer() ? minecraft.getSingleplayerServer() : null;
    }

    /**
     * Saves {@code server} and waits for it. Never call this on the render thread.
     *
     * @return {@code false} if the save failed or did not finish in time.
     *         {@code true} if it finished or there was nothing to save, which
     *         includes a world the player has left: leaving saves it.
     */
    static boolean saveAndWait(IntegratedServer server) {
        if (server == null || Minecraft.getInstance().getSingleplayerServer() != server) {
            return true;
        }
        return runAndWait(() -> CheckoutTab.saveIntegratedServer(server), TIMEOUT_MILLIS);
    }

    static boolean runAndWait(Runnable save, long timeoutMillis) {
        try {
            CompletableFuture.runAsync(save, SAVE_THREAD).get(timeoutMillis, TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            MmoCpgMod.LOGGER.warn("the world could not be saved after removing a stack", e);
            return false;
        }
    }
}
