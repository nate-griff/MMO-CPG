namespace MmoCpg.Stardew.Core.Tests;

internal sealed partial class StatefulVault
{
    public Task<VaultResult<IReadOnlyList<VaultItem>>> GetItems(CancellationToken cancel = default) => throw new NotSupportedException();

    public Task<VaultResult<Wallet>> Buy(string subcategory, long quantity, string key, CancellationToken cancel = default) => throw new NotSupportedException();

    public Task<VaultResult<VaultSession>> CreateSession(IReadOnlyList<string> itemIds, CancellationToken cancel = default) => throw new NotSupportedException();

    public Task<VaultResult<VaultSession>> GetSession(string sessionId, CancellationToken cancel = default) => throw new NotSupportedException();

    public Task<VaultResult<VaultAck>> Claim(string sessionId, string claimId, CancellationToken cancel = default) => throw new NotSupportedException();

    public Task<VaultResult<VaultAck>> Heartbeat(string sessionId, string claimId, IReadOnlyList<LiveItem> items, CancellationToken cancel = default) => throw new NotSupportedException();

    public Task<VaultResult<VaultAck>> Reconcile(string sessionId, string claimId, IReadOnlyList<LiveItem> items, CancellationToken cancel = default) => throw new NotSupportedException();
}
