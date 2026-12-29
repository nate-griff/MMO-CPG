package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.MmoCpgMod;
import dev.nategriff.mmocpg.RemovalCheck;
import dev.nategriff.mmocpg.VaultApiClient;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Settles the removals of one import or sale run. An item that may or may not
 * have left the game is neither credited nor forgotten: the vault holds it as
 * Locked until an admin returns or discards it, and nothing is paid for it.
 *
 * <p>Render thread only, apart from the vault call itself.
 */
final class HeldRemovals {
    /** {@link VaultApiClient#holdItem}; separate so a test needs no vault. */
    @FunctionalInterface
    interface HoldCall {
        VaultApiClient.HoldResult hold(VaultApiClient.ImportItem item) throws Exception;
    }

    /**
     * Notes for the next time the vault screen is opened. A death or disconnect
     * closes the screen, so the run's own status line may never be seen.
     */
    private static final List<String> UNSEEN = new ArrayList<>();

    private final HoldCall holdCall;
    private final Executor background;
    private final Executor renderThread;
    private String note;

    HeldRemovals(HoldCall holdCall, Executor background, Executor renderThread) {
        this.holdCall = holdCall;
        this.background = background;
        this.renderThread = renderThread;
    }

    /** What became of the last removal, if the item may be gone and was not credited. Otherwise null. */
    String note() {
        return note;
    }

    /** All notes since the last call, or null if there are none. */
    static String takeUnseen() {
        if (UNSEEN.isEmpty()) {
            return null;
        }
        String all = String.join(" ", UNSEEN);
        UNSEEN.clear();
        return all;
    }

    /** For a stack that was never sent a removal command. */
    void notRemoved(Consumer<Boolean> onConfirmed) {
        note = null;
        onConfirmed.accept(false);
    }

    /**
     * Passes a clear outcome on, and asks the vault to hold {@code item} for an
     * unclear one. {@code onConfirmed} receives true only if the item may be
     * credited.
     */
    void settle(RemovalCheck.Outcome outcome, VaultApiClient.ImportItem item, Consumer<Boolean> onConfirmed) {
        note = null;
        if (outcome == RemovalCheck.Outcome.REMOVED || outcome == RemovalCheck.Outcome.NOT_REMOVED) {
            onConfirmed.accept(outcome == RemovalCheck.Outcome.REMOVED);
            return;
        }
        background.execute(() -> {
            VaultApiClient.HoldResult result = null;
            Exception failure = null;
            try {
                result = holdCall.hold(item);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failure = e;
            } catch (Exception e) {
                failure = e;
            }
            VaultApiClient.HoldResult finalResult = result;
            Exception finalFailure = failure;
            renderThread.execute(() -> finish(outcome, item, finalResult, finalFailure, onConfirmed));
        });
    }

    private void finish(
        RemovalCheck.Outcome outcome,
        VaultApiClient.ImportItem item,
        VaultApiClient.HoldResult result,
        Exception failure,
        Consumer<Boolean> onConfirmed
    ) {
        String what = item.quantity() + " x " + item.nativeItemId();
        boolean tooOld = failure instanceof VaultApiClient.VaultApiException e && e.statusCode == 404;
        if (tooOld && outcome == RemovalCheck.Outcome.SLOT_ONLY) {
            remember("Could not be sure that " + what + " left your inventory, and this vault is too old to hold it, "
                + "so it was sent as usual. Update the vault to have such items held.");
            onConfirmed.accept(true);
            return;
        }
        if (result != null && result.held() != null && result.held().size() == 1) {
            note = "Could not be sure that " + what + " left your inventory, so the vault is holding it as Locked "
                + "and paid nothing for it. Ask the vault's admin to return or discard it.";
        } else {
            note = what + " may have left your inventory, but " + reason(result, failure, tooOld)
                + ". If it is gone, it may be lost; please tell the vault's admin.";
        }
        remember(note);
        onConfirmed.accept(false);
    }

    private static String reason(VaultApiClient.HoldResult result, Exception failure, boolean tooOld) {
        if (tooOld) {
            return "this vault is too old to hold it";
        }
        if (failure != null) {
            return "the vault did not confirm holding it (" + failure.getMessage() + ")";
        }
        if (result != null && result.rejected() != null && !result.rejected().isEmpty()) {
            return "the vault would not hold it (" + result.rejected().get(0).reason() + ")";
        }
        return "the vault gave an unexpected answer";
    }

    /** Keeps {@code message} for the next time the Import tab is opened, and logs it. */
    static void remember(String message) {
        MmoCpgMod.LOGGER.warn("{}", message);
        UNSEEN.add(message);
    }

    /** The same item with another count, for a removal that took only part of a stack. */
    static VaultApiClient.ImportItem withQuantity(VaultApiClient.ImportItem item, long quantity) {
        return new VaultApiClient.ImportItem(
            item.nativeItemId(), quantity, item.currentDurability(), item.maxDurability(), item.enchantments());
    }
}
