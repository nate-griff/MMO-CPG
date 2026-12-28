package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.VaultApiClient;

import java.util.List;

/**
 * Something the vault has still to be told, kept in the player's own data so that
 * it is saved together with the inventory change it describes.
 *
 * @param key       the request key, or for a delivery the claim id
 * @param playerId  the vault player it was made for
 * @param vaultUrl  the only vault it may be sent to
 * @param sessionId a delivery's session, otherwise null
 * @param item      the stack that was taken, or null for a delivery
 * @param states    what a delivery gave, otherwise null
 */
public record PendingEntry(
    String key, Kind kind, String playerId, String vaultUrl, String sessionId,
    VaultApiClient.ImportItem item, List<VaultApiClient.LiveItemState> states
) {
    public enum Kind { IMPORT, SELL, DELIVERY }

    static PendingEntry taken(
        Kind kind, String key, String playerId, String vaultUrl, VaultApiClient.ImportItem item
    ) {
        return new PendingEntry(key, kind, playerId, vaultUrl, null, item, null);
    }

    static PendingEntry delivery(ClaimFile.ClaimRecord claim, List<VaultApiClient.LiveItemState> states) {
        return new PendingEntry(claim.claimId(), Kind.DELIVERY, claim.playerId(), claim.vaultUrl(),
            claim.sessionId(), null, List.copyOf(states));
    }

    /** False for one that was read back damaged. */
    boolean isUsable() {
        return key != null && kind != null && playerId != null && vaultUrl != null
            && (kind == Kind.DELIVERY ? sessionId != null && states != null
                : item != null && item.nativeItemId() != null);
    }
}
