package dev.nategriff.mmocpg.server;

import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.VaultApiClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Moves stacks from a player into their vault: taken and saved first, sent after. */
final class ImportFlow {
    private final VaultApiClient client;
    private final String playerId;

    /** @param client acts for {@code playerId} */
    ImportFlow(VaultApiClient client, String playerId) {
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

        VaultApiClient.ImportPreview preview;
        try {
            preview = client.previewImport(picked.stacks().stream().map(StackView::item).toList());
        } catch (VaultApiClient.VaultApiException e) {
            return FlowResult.refused(e.statusCode == 403 ? Text.LINK_AGAIN : Text.NO_VAULT);
        } catch (IOException | JsonParseException e) {
            return FlowResult.refused(Text.NO_VAULT);
        }
        if (!client.honoursRequestKeys()) {
            // Without keys an unanswered import could never be sent again safely.
            return FlowResult.refused("This vault is too old for this server.");
        }

        List<StackView> accepted = new ArrayList<>();
        for (int i = 0; i < picked.stacks().size(); i++) {
            StackView stack = picked.stacks().get(i);
            String refusal = refusal(preview, i);
            if (refusal == null) {
                accepted.add(stack);
            } else {
                lines.add("The vault does not take " + PendingSender.name(stack.nativeItemId(), stack.count())
                    + " (" + Text.shorten(refusal) + ").");
            }
        }
        return PendingSender.takeAndSend(port, client, playerId, PendingEntry.Kind.IMPORT, accepted, picks.size(), lines);
    }

    /** Why the vault would not take the stack at this position, or null if it said that it would. */
    private static String refusal(VaultApiClient.ImportPreview preview, int index) {
        if (preview != null && preview.results() != null) {
            for (VaultApiClient.ImportVerdict verdict : preview.results()) {
                if (verdict != null && verdict.index() == index) {
                    return verdict.accepted() ? null : String.valueOf(verdict.reason());
                }
            }
        }
        return "no answer for it";
    }
}
