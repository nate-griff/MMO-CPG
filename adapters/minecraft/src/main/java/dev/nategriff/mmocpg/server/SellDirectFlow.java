package dev.nategriff.mmocpg.server;

import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.VaultApiClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Sells stacks straight from a player's inventory, in the same order as an import. */
final class SellDirectFlow {
    private final VaultApiClient client;
    private final String playerId;

    /** @param client acts for {@code playerId} */
    SellDirectFlow(VaultApiClient client, String playerId) {
        this.client = client;
        this.playerId = playerId;
    }

    FlowResult run(InventoryPort port, List<SlotPick> picks) throws InterruptedException {
        StackPicker.Picked picked = StackPicker.look(port, picks);
        if (picked.problem() != null) {
            return FlowResult.refused(picked.problem());
        }
        List<String> lines = new ArrayList<>(picked.lines());
        if (picked.stacks().isEmpty()) {
            return FlowResult.ofBatch(0, picks.size(), false, lines);
        }

        Set<String> bought;
        try {
            // The shop list is open to all, so the wallet is what shows that the link stands.
            client.getWallet();
            bought = client.getShopListing(PendingSender.GAME_ID).stream()
                .filter(listing -> listing.nativeItemId() != null && listing.sellPrice() > 0)
                .map(VaultApiClient.ShopListing::nativeItemId)
                .collect(Collectors.toSet());
        } catch (VaultApiClient.VaultApiException e) {
            return FlowResult.refused(e.statusCode == 403 ? Text.LINK_AGAIN : Text.NO_VAULT);
        } catch (IOException | JsonParseException e) {
            return FlowResult.refused(Text.NO_VAULT);
        }
        if (!client.honoursRequestKeys()) {
            return FlowResult.refused("This vault is too old for this server.");
        }

        List<StackView> accepted = new ArrayList<>();
        for (StackView stack : picked.stacks()) {
            String name = PendingSender.name(stack.nativeItemId(), stack.count());
            if (!bought.contains(stack.nativeItemId())) {
                lines.add("The shop does not buy " + name + ".");
            } else if (stack.enchanted()) {
                // The price takes no account of enchantments.
                lines.add("Kept " + name + ", because it is enchanted.");
            } else {
                accepted.add(stack);
            }
        }
        return PendingSender.takeAndSend(port, client, playerId, PendingEntry.Kind.SELL, accepted, picks.size(), lines);
    }
}
