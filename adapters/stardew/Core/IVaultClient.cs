namespace MmoCpg.Stardew.Core;

/// <summary>
/// The vault calls the Stardew adapter makes. No method throws for a failed
/// call, and none may be awaited on the game thread.
/// </summary>
public interface IVaultClient
{
    /// <summary>
    /// Whether the vault at the current address has shown that it honours
    /// request keys. Retry only when it has (CON-8).
    /// </summary>
    bool SupportsRequestKeys { get; }

    Task<VaultResult<LinkCode>> LinkStart(LinkSubject subject, CancellationToken cancel = default);
    Task<VaultResult<LinkGrant>> LinkPoll(string code, CancellationToken cancel = default);
    Task<VaultResult<IReadOnlyList<ShopListing>>> GetShop(CancellationToken cancel = default);

    /// <summary>Which listed mods the vault's administrator has unblocked. Needs no link.</summary>
    Task<VaultResult<ModAnswer>> GetMods(CancellationToken cancel = default);
    Task<VaultResult<IReadOnlyList<VaultItem>>> GetItems(CancellationToken cancel = default);
    Task<VaultResult<Wallet>> GetWallet(CancellationToken cancel = default);

    /// <summary>Sells from the game inventory. Send a retry with the same key and arguments.</summary>
    Task<VaultResult<Wallet>> SellDirect(string nativeItemId, long quantity, string key, CancellationToken cancel = default);

    /// <summary>Buys into the vault. Send a retry with the same key and arguments.</summary>
    Task<VaultResult<Wallet>> Buy(string subcategory, long quantity, string key, CancellationToken cancel = default);

    /// <summary>
    /// Checks items out. On <see cref="VaultOutcome.Conflict"/> the value, when
    /// set, holds the id of the session already open.
    /// </summary>
    Task<VaultResult<VaultSession>> CreateSession(IReadOnlyList<string> itemIds, CancellationToken cancel = default);

    Task<VaultResult<VaultSession>> GetSession(string sessionId, CancellationToken cancel = default);

    /// <summary>The open checkout for this game, or <see cref="VaultOutcome.NotFound"/> when there is none.</summary>
    Task<VaultResult<VaultSession>> GetActiveSession(CancellationToken cancel = default);

    /// <summary>Give nothing unless this answers <see cref="VaultOutcome.Ok"/> (CON-2).</summary>
    Task<VaultResult<VaultAck>> Claim(string sessionId, string claimId, CancellationToken cancel = default);

    Task<VaultResult<VaultAck>> Heartbeat(string sessionId, string claimId, IReadOnlyList<LiveItem> items, CancellationToken cancel = default);
    Task<VaultResult<VaultAck>> Reconcile(string sessionId, string claimId, IReadOnlyList<LiveItem> items, CancellationToken cancel = default);
}
