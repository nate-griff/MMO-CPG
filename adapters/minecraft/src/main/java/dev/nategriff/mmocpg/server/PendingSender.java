package dev.nategriff.mmocpg.server;

import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.VaultAddress;
import dev.nategriff.mmocpg.VaultApiClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Tells the vault about stacks that were taken from a player. Every attempt for
 * one stack uses the same key, so the vault acts on it once.
 */
final class PendingSender {
    static final String GAME_ID = "minecraft";
    /** A limit on what one player's data can grow to while the vault is away. */
    static final int MAX_PENDING = 64;

    enum Outcome {
        /** The vault has it. */
        ACCEPTED,
        /** The vault will never take it. */
        REFUSED,
        /** The vault may take it once there is room. */
        VAULT_FULL,
        /** The player has not approved this server, or no longer does. */
        NOT_LINKED,
        /** No final answer. */
        UNANSWERED;

        boolean isFinal() {
            return this == ACCEPTED || this == REFUSED;
        }
    }

    record Answer(Outcome outcome, String reason) {}

    /** What {@link #takeStack} did. */
    enum Taken { TAKEN, PLAYER_GONE, STACK_CHANGED, TOO_MANY_WAITING, NOT_SAVED }

    private final String vaultUrl;
    private final Function<String, VaultApiClient> clientFor;

    /** @param clientFor makes a client that acts for a vault player */
    PendingSender(String vaultUrl, Function<String, VaultApiClient> clientFor) {
        this.vaultUrl = vaultUrl;
        this.clientFor = clientFor;
    }

    /**
     * Takes one stack and records it, in one tick and one write of the player's
     * file. If that write cannot be confirmed the stack goes back, and nothing may
     * be sent.
     */
    static Taken takeStack(InventoryPort port, StackView seen, PendingEntry entry) {
        return port.inTick(() -> {
            if (!port.canAct()) {
                return Taken.PLAYER_GONE;
            }
            if (!port.stackAt(seen.slot()).map(now -> now.isStill(seen)).orElse(false)) {
                return Taken.STACK_CHANGED;
            }
            if (port.pending().size() >= MAX_PENDING) {
                return Taken.TOO_MANY_WAITING;
            }
            port.remove(seen.slot());
            boolean saved = false;
            try {
                port.putPending(entry);
                saved = port.save(entry.key());
            } catch (RuntimeException e) {
                Log.LOGGER.error("could not record a taken stack; returning it", e);
            }
            if (!saved) {
                // The entry first: a stack that is back must not have one.
                port.dropPending(entry.key());
                port.restore(seen);
                // The failed write may have landed all the same. This one takes the entry
                // out of the file again, so that a crash cannot bring it back.
                port.save(entry.key());
                return Taken.NOT_SAVED;
            }
            return Taken.TAKEN;
        });
    }

    /**
     * Takes and sends the stacks one by one, and stops at the first that cannot be
     * finished: the next would only end up waiting too.
     *
     * @param asked how many stacks the player chose
     * @param lines what there is to say already
     */
    static FlowResult takeAndSend(
        InventoryPort port, VaultApiClient client, String playerId, PendingEntry.Kind kind,
        List<StackView> stacks, int asked, List<String> lines
    ) throws InterruptedException {
        int done = 0;
        boolean unresolved = false;
        for (StackView stack : stacks) {
            PendingEntry entry = PendingEntry.taken(kind, VaultApiClient.newRequestKey(), playerId,
                client.baseUrl(), stack.item());
            Taken taken = takeStack(port, stack, entry);
            if (taken != Taken.TAKEN) {
                lines.add(describe(taken, stack));
                if (taken == Taken.STACK_CHANGED) {
                    continue;
                }
                break;
            }
            Answer answer = sendAndSettle(port, client, entry);
            lines.add(describe(answer, entry));
            if (answer.outcome() == Outcome.ACCEPTED) {
                done++;
            } else if (!answer.outcome().isFinal()) {
                unresolved = true;
                break;
            }
        }
        return FlowResult.ofBatch(done, asked, unresolved, lines);
    }

    /** Sends one recorded entry and, on a final answer, drops it. */
    static Answer sendAndSettle(InventoryPort port, VaultApiClient client, PendingEntry entry)
            throws InterruptedException {
        Answer answer = send(client, entry);
        if (answer.outcome().isFinal()) {
            port.inTick(() -> {
                port.dropPending(entry.key());
                return null;
            });
        }
        return answer;
    }

    private static Answer send(VaultApiClient client, PendingEntry entry) throws InterruptedException {
        VaultApiClient.ImportItem item = entry.item();
        try {
            if (entry.kind() == PendingEntry.Kind.SELL) {
                client.sellDirectItem(GAME_ID, item.nativeItemId(), item.quantity(), entry.key());
                return new Answer(Outcome.ACCEPTED, null);
            }
            return importAnswer(client.importItems(List.of(item), entry.key()));
        } catch (VaultApiClient.VaultApiException e) {
            return switch (e.statusCode) {
                case 400, 409 -> new Answer(Outcome.REFUSED, e.body);
                case 403 -> new Answer(Outcome.NOT_LINKED, null);
                // Over the selling limit, for now.
                case 429 -> new Answer(Outcome.UNANSWERED, e.body);
                default -> new Answer(Outcome.UNANSWERED, null);
            };
        } catch (IOException | JsonParseException e) {
            return new Answer(Outcome.UNANSWERED, null);
        }
    }

    private static Answer importAnswer(VaultApiClient.ImportResult result) {
        if (result != null && result.rejected() != null && !result.rejected().isEmpty()) {
            String reason = result.rejected().get(0).reason();
            return new Answer("vault full".equals(reason) ? Outcome.VAULT_FULL : Outcome.REFUSED, reason);
        }
        // An answer that names nothing is no confirmation. Asking again is safe.
        boolean imported = result != null && result.imported() != null && !result.imported().isEmpty();
        return new Answer(imported ? Outcome.ACCEPTED : Outcome.UNANSWERED, null);
    }

    /**
     * Sends again what is still open, to the vault it was made for and as the
     * player it was made for. The caller holds the player's action slot, so no
     * entry seen here belongs to a flow that is still running.
     */
    List<String> resend(InventoryPort port) throws InterruptedException {
        List<PendingEntry> open = port.inTick(() -> port.isPresent() ? port.pending() : List.<PendingEntry>of());
        List<String> lines = new ArrayList<>();
        for (PendingEntry entry : open) {
            if (entry.kind() == PendingEntry.Kind.DELIVERY || !VaultAddress.sameVault(entry.vaultUrl(), vaultUrl)) {
                continue;
            }
            VaultApiClient client = clientFor.apply(entry.playerId());
            Answer answer = honoursKeys(client);
            if (answer == null) {
                answer = sendAndSettle(port, client, entry);
            }
            lines.add(describe(answer, entry));
            // A sale over the selling limit must not hold up what else waits.
            if (answer.outcome() == Outcome.UNANSWERED && answer.reason() == null) {
                break;
            }
        }
        return lines;
    }

    /**
     * Null if the vault just showed that it honours request keys, otherwise why
     * nothing may be sent. Asked afresh because the vault may have been replaced
     * by an older one, which would act a second time.
     */
    private static Answer honoursKeys(VaultApiClient client) throws InterruptedException {
        try {
            client.getWallet();
        } catch (VaultApiClient.VaultApiException e) {
            return new Answer(e.statusCode == 403 ? Outcome.NOT_LINKED : Outcome.UNANSWERED, null);
        } catch (IOException | JsonParseException e) {
            return new Answer(Outcome.UNANSWERED, null);
        }
        return client.honoursRequestKeys() ? null : new Answer(Outcome.UNANSWERED, null);
    }

    static String describe(Answer answer, PendingEntry entry) {
        String stack = name(entry.item().nativeItemId(), entry.item().quantity());
        String verb = entry.kind() == PendingEntry.Kind.SELL ? "Sold" : "Imported";
        return switch (answer.outcome()) {
            case ACCEPTED -> verb + " " + stack + ".";
            case REFUSED -> "The vault refused " + stack + " (" + reason(answer) + ") after it left your inventory.";
            case VAULT_FULL -> "Your vault is full. " + stack + " will be stored when there is room.";
            case NOT_LINKED -> "Link your vault to this server again. " + stack + " is waiting for the account it was sent for.";
            case UNANSWERED -> answer.reason() == null
                ? "The vault has not answered for " + stack + ". It will be asked again."
                : "The vault is not taking " + stack + " yet (" + reason(answer) + "). It will be asked again.";
        };
    }

    static String describe(Taken taken, StackView view) {
        String stack = name(view.nativeItemId(), view.count());
        return switch (taken) {
            case TAKEN -> stack;
            case PLAYER_GONE -> "Stopped: you must be alive and in survival or adventure mode.";
            case STACK_CHANGED -> stack + " moved or changed, so it was left alone.";
            case TOO_MANY_WAITING -> "Too many stacks are still waiting for the vault. Try again later.";
            case NOT_SAVED -> "This server could not save your data, so " + stack + " was left alone.";
        };
    }

    static String reason(Answer answer) {
        return answer.reason() == null || answer.reason().isBlank() ? "no reason given" : Text.shorten(answer.reason());
    }

    static String name(String nativeItemId, long quantity) {
        return Text.itemName(nativeItemId) + " x" + quantity;
    }
}
