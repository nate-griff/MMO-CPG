package dev.nategriff.mmocpg.server;

import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.net.Protocol;

import java.io.IOException;

/**
 * Buys into the vault and sells out of it. Nothing changes in the game, so there
 * is nothing to record here: the client repeats an unanswered call under one key,
 * and after that the player is told that it is open.
 */
final class TradeFlow {
    private final VaultApiClient client;

    TradeFlow(VaultApiClient client) {
        this.client = client;
    }

    FlowResult buy(String subcategory, long quantity) throws InterruptedException {
        return trade(subcategory, quantity, true);
    }

    FlowResult sell(String subcategory, long quantity) throws InterruptedException {
        return trade(subcategory, quantity, false);
    }

    private FlowResult trade(String subcategory, long quantity, boolean buying) throws InterruptedException {
        if (subcategory == null || subcategory.isBlank() || quantity < 1) {
            return FlowResult.refused("That request makes no sense to this server.");
        }
        String what = Text.shorten(subcategory) + " x" + quantity;
        try {
            // Shows that the vault answers and honours keys before anything can be left open.
            client.getWallet();
        } catch (VaultApiClient.VaultApiException e) {
            return FlowResult.refused(e.statusCode == 403 ? Text.LINK_AGAIN : Text.NO_VAULT);
        } catch (IOException | JsonParseException e) {
            return FlowResult.refused(Text.NO_VAULT);
        }
        try {
            if (buying) {
                client.buyShopItem(PendingSender.GAME_ID, subcategory, quantity);
            } else {
                client.sellShopItem(PendingSender.GAME_ID, subcategory, quantity);
            }
            return FlowResult.of(Protocol.Result.OK, (buying ? "Bought " : "Sold ") + what + ".");
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 403) {
                return FlowResult.refused(Text.LINK_AGAIN);
            }
            if (e.statusCode >= 400 && e.statusCode < 500) {
                return FlowResult.refused("The vault refused " + what + " (" + Text.shorten(e.body) + ").");
            }
        } catch (IOException | JsonParseException e) {
            // Falls through: it may have happened.
        }
        return FlowResult.of(Protocol.Result.UNRESOLVED, "The vault has not answered for " + what
            + ". Check your vault and balance before you try again.");
    }
}
