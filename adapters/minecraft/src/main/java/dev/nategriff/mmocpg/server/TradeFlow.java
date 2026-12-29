package dev.nategriff.mmocpg.server;

import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.net.Protocol;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

/**
 * Buys into the vault and sells out of it. Nothing changes in the game, so
 * nothing is written down there. A trade is saved with its key before it is sent
 * and until the vault answers for good, so that checking again asks about that
 * same trade, and no other trade starts until it is answered, also after a
 * restart.
 */
final class TradeFlow {
    /** A trade the vault has not answered. */
    record Open(String key, String playerId, String subcategory, long quantity, boolean buying) {
        private String what() {
            return (buying ? "buying " : "selling ") + Text.shorten(subcategory) + " x" + quantity;
        }
    }

    private final VaultApiClient client;
    private final String playerId;
    private final UUID subject;
    /** A player's actions run one at a time. */
    private final TradeFile open;

    TradeFlow(VaultApiClient client, String playerId, UUID subject, TradeFile open) {
        this.client = client;
        this.playerId = playerId;
        this.subject = subject;
        this.open = open;
    }

    FlowResult buy(String subcategory, long quantity) throws InterruptedException {
        return start(subcategory, quantity, true);
    }

    FlowResult sell(String subcategory, long quantity) throws InterruptedException {
        return start(subcategory, quantity, false);
    }

    private FlowResult start(String subcategory, long quantity, boolean buying) throws InterruptedException {
        if (subcategory == null || subcategory.isBlank() || quantity < 1) {
            return FlowResult.refused("That request makes no sense to this server.");
        }
        Open earlier = open.get(subject).orElse(null);
        if (earlier != null && earlier.playerId().equals(playerId)) {
            // Unresolved, so that the screen offers to check again.
            return FlowResult.of(Protocol.Result.UNRESOLVED,
                "Nothing new was sent. The vault has not answered for " + earlier.what() + " yet. Check again first.");
        }
        try {
            // Shows that the vault answers and honours keys before anything can be left open.
            client.getWallet();
        } catch (VaultApiClient.VaultApiException e) {
            return FlowResult.refused(e.statusCode == 403 ? Text.LINK_AGAIN : Text.NO_VAULT);
        } catch (IOException | JsonParseException e) {
            return FlowResult.refused(Text.NO_VAULT);
        }
        Open trade = new Open(VaultApiClient.newRequestKey(), playerId, subcategory, quantity, buying);
        try {
            open.put(subject, trade);
        } catch (IOException e) {
            Log.LOGGER.error("could not save a trade", e);
            return FlowResult.refused("This server cannot save trades right now.");
        }
        return send(trade);
    }

    /** Asks again, under the same key, about the trade left open. Empty if there is none. */
    Optional<FlowResult> settle() throws InterruptedException {
        Open earlier = open.get(subject).orElse(null);
        if (earlier == null) {
            return Optional.empty();
        }
        if (!earlier.playerId().equals(playerId)) {
            // Sending it now would trade on another account.
            open.remove(subject);
            return Optional.of(FlowResult.refused("This server is linked to another vault account now. Check the "
                + "balance of the first one to see what became of " + earlier.what() + "."));
        }
        return Optional.of(send(earlier));
    }

    boolean isOpen() {
        return open.get(subject).isPresent();
    }

    private FlowResult send(Open trade) throws InterruptedException {
        String what = Text.shorten(trade.subcategory()) + " x" + trade.quantity();
        try {
            if (trade.buying()) {
                client.buyShopItem(PendingSender.GAME_ID, trade.subcategory(), trade.quantity(), trade.key());
            } else {
                client.sellShopItem(PendingSender.GAME_ID, trade.subcategory(), trade.quantity(), trade.key());
            }
            open.remove(subject);
            return FlowResult.of(Protocol.Result.OK, (trade.buying() ? "Bought " : "Sold ") + what + ".");
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 403) {
                open.remove(subject);
                return FlowResult.refused(Text.LINK_AGAIN);
            }
            // "Too many requests" says nothing about what an earlier try did.
            if (e.statusCode >= 400 && e.statusCode < 500 && e.statusCode != 429) {
                open.remove(subject);
                return FlowResult.refused("The vault refused " + what + " (" + Text.shorten(e.body) + ").");
            }
        } catch (IOException | JsonParseException e) {
            // Falls through: it may have happened.
        }
        // Still saved, as it was before it was sent.
        return FlowResult.of(Protocol.Result.UNRESOLVED,
            "The vault has not answered for " + what + ". Check again before you trade.");
    }
}
