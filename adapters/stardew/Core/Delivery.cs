using System.Collections.Concurrent;

namespace MmoCpg.Stardew.Core;

public record ParcelItem(string ItemId, string NativeItemId, long Quantity);

/// <summary>
/// Goods held in the save. While <see cref="Sealed"/> the vault may still count
/// them as its own, so they cannot be opened.
/// </summary>
public record ParcelData(string SessionId, bool Sealed, IReadOnlyList<ParcelItem> Items);

/// <summary>What ordering a delivery came to.</summary>
public enum OrderOutcome
{
    /// <summary>Claimed. It becomes a parcel at the next save.</summary>
    Ordered,
    NotLinked,
    NothingToSend,
    AlreadyOnItsWay,
    /// <summary>Another farm's delivery is still open.</summary>
    OnAnotherFarm,
    /// <summary>The open checkout cannot be claimed here, usually because another game holds it.</summary>
    HeldElsewhere,
    Refused,
    NoAnswer,
    /// <summary>The delivery could not be written to disk, so nothing was claimed.</summary>
    NotRecorded,
}

/// <summary>Something to tell the player.</summary>
public enum DeliveryNews
{
    /// <summary>A parcel was unsealed and can be opened.</summary>
    Arrived,
    /// <summary>A delivery was called off. Its goods are the vault's to keep or return.</summary>
    Cancelled,
}

/// <summary>Why a parcel is still sealed.</summary>
public enum SealedReason
{
    /// <summary>The vault has not confirmed it yet. This passes by itself.</summary>
    WaitingForVault,
    /// <summary>This computer has no record of ordering it for this farm.</summary>
    NoRecord,
    /// <summary>It was ordered with a vault or account that is not linked now.</summary>
    OtherVault,
    /// <summary>The delivery records file cannot be read.</summary>
    UnreadableRecords,
}

/// <summary>
/// The deliveries of one loaded farm. The vault records the goods as gone only
/// once the save holds them, and a parcel opens only after that.
///
/// Make one when a save loads and close it on return to title. A closed one
/// does nothing more with its parcels, even when a call it made is still out:
/// the farm may have loaded again, and that copy settles them. The async
/// methods may run off the game thread and take turns. <see cref="OnSaving"/>
/// and <see cref="Open"/> are for the game thread.
/// </summary>
public sealed class DeliveryMachine
{
    /// <summary>The vault locks a claimed session's items after this long without a heartbeat (CON-6).</summary>
    private static readonly TimeSpan Silence = TimeSpan.FromMinutes(5);

    private readonly object gate = new();
    private readonly SemaphoreSlim turn = new(1, 1);
    private readonly IVaultClient vault;
    private readonly Func<VaultIdentity?> linked;
    private readonly DeliveryStore store;
    private readonly string farmId;
    private readonly Func<DateTimeOffset> now;
    private readonly bool farmhand;
    private readonly List<ParcelData> parcels;
    private readonly ConcurrentQueue<DeliveryNews> news = new();

    /// <summary>A claimed delivery that no finished save holds yet.</summary>
    private Pending? pending;

    private bool closed;

    /// <param name="linked">The vault and account linked at the moment it is asked.</param>
    /// <param name="farmId">The save folder name.</param>
    /// <param name="saved">The parcels the loaded save holds.</param>
    /// <param name="farmhand">
    /// The farm is another player's. A claimed delivery goes into the farmer's
    /// data at once, for the host's save to hold, and becomes a parcel when
    /// <see cref="Confirm"/> says it did.
    /// </param>
    public DeliveryMachine(
        IVaultClient vault,
        Func<VaultIdentity?> linked,
        DeliveryStore store,
        string farmId,
        IEnumerable<ParcelData>? saved = null,
        Func<DateTimeOffset>? now = null,
        bool farmhand = false)
    {
        this.farmhand = farmhand;
        this.vault = vault;
        this.linked = linked;
        this.store = store;
        this.farmId = farmId;
        this.parcels = saved?.ToList() ?? new();
        this.now = now ?? (() => DateTimeOffset.UtcNow);
    }

    /// <summary>The parcels to show and to write to the save.</summary>
    public IReadOnlyList<ParcelData> Parcels
    {
        get
        {
            lock (this.gate)
            {
                var all = this.parcels.ToList();
                if (this.pending is { } going && (going.InSave || this.farmhand))
                {
                    all.Add(going.Parcel);
                }
                return all;
            }
        }
    }

    /// <summary>Whether a delivery is claimed and waiting for the save.</summary>
    public bool OnItsWay
    {
        get
        {
            lock (this.gate)
            {
                return this.pending is not null;
            }
        }
    }

    public bool TryTakeNews(out DeliveryNews item) => this.news.TryDequeue(out item);

    /// <summary>Why a parcel is sealed, or null when none is. A reason that needs the player comes first.</summary>
    public SealedReason? WhySealed()
    {
        List<ParcelData> sealedOnes;
        lock (this.gate)
        {
            sealedOnes = this.parcels.Where(p => p.Sealed).ToList();
        }
        if (sealedOnes.Count == 0)
        {
            return null;
        }
        if (!this.store.CanRead)
        {
            return SealedReason.UnreadableRecords;
        }
        foreach (var parcel in sealedOnes)
        {
            if (this.store.Find(parcel.SessionId) is not { } record || record.FarmId != this.farmId)
            {
                return SealedReason.NoRecord;
            }
            if (!record.Vault.Matches(this.linked()))
            {
                return SealedReason.OtherVault;
            }
        }
        return SealedReason.WaitingForVault;
    }

    /// <summary>
    /// Checks items out and claims them. When a checkout is already open, from
    /// the dashboard or an unanswered call, that one is claimed instead.
    /// </summary>
    public async Task<OrderOutcome> StartAsync(IReadOnlyList<string> itemIds, CancellationToken cancel = default)
    {
        await this.turn.WaitAsync(cancel).ConfigureAwait(false);
        try
        {
            if (this.linked() is not { } identity)
            {
                return OrderOutcome.NotLinked;
            }
            await this.SettleAsync(cancel).ConfigureAwait(false);
            lock (this.gate)
            {
                if (this.closed)
                {
                    return OrderOutcome.Refused;
                }
                if (this.pending is not null)
                {
                    return OrderOutcome.AlreadyOnItsWay;
                }
            }

            var active = await this.vault.GetActiveSession(cancel).ConfigureAwait(false);
            var session = active.Value;
            if (active.Outcome == VaultOutcome.NotFound)
            {
                if (itemIds.Count == 0)
                {
                    return OrderOutcome.NothingToSend;
                }
                var created = await this.vault.CreateSession(itemIds, cancel).ConfigureAwait(false);
                if (created.Value is null)
                {
                    return created.Outcome == VaultOutcome.Refused ? OrderOutcome.Refused : OrderOutcome.NoAnswer;
                }
                session = created.Value;
            }
            if (session is null)
            {
                return OrderOutcome.NoAnswer;
            }
            if (this.store.Find(session.Id) is { } known)
            {
                // Closed, yet the checkout is still open: an earlier claim from here was turned down.
                if (known.Closed)
                {
                    return OrderOutcome.HeldElsewhere;
                }
                return known.FarmId == this.farmId ? OrderOutcome.AlreadyOnItsWay : OrderOutcome.OnAnotherFarm;
            }
            return await this.ClaimAsync(new DeliveryRecord(session.Id, Guid.NewGuid().ToString("N"), this.farmId, identity), cancel)
                .ConfigureAwait(false);
        }
        finally
        {
            this.turn.Release();
        }
    }

    /// <summary>
    /// Keeps a delivery alive until it is saved. Touches no game state, so it
    /// can run from a timer (every 60 seconds).
    /// </summary>
    public async Task HeartbeatAsync(CancellationToken cancel = default)
    {
        await this.turn.WaitAsync(cancel).ConfigureAwait(false);
        try
        {
            Pending? going;
            lock (this.gate)
            {
                going = this.pending;
            }
            if (going is null || going.InSave || !going.Record.Vault.Matches(this.linked()))
            {
                return;
            }
            if (!this.Stale(going))
            {
                var beat = await this.vault.Heartbeat(going.Record.SessionId, going.Record.ClaimId, Array.Empty<LiveItem>(), cancel)
                    .ConfigureAwait(false);
                if (beat.Outcome == VaultOutcome.Ok)
                {
                    going.LastHeard = this.now();
                    return;
                }
                if (beat.Outcome is not (VaultOutcome.NotFound or VaultOutcome.Conflict) && !this.Stale(going))
                {
                    return;
                }
            }
            lock (this.gate)
            {
                // A save may have taken the delivery while the call was out.
                if (this.pending != going || going.InSave)
                {
                    return;
                }
                this.pending = null;
            }
            this.news.Enqueue(DeliveryNews.Cancelled);
            await this.ReturnAllAsync(going.Record, cancel).ConfigureAwait(false);
        }
        finally
        {
            this.turn.Release();
        }
    }

    /// <summary>
    /// The game is saving. Seals the delivery into a parcel, unless the vault has
    /// been silent too long to still hold it open.
    /// </summary>
    /// <returns>The parcels to write to this save.</returns>
    public IReadOnlyList<ParcelData> OnSaving()
    {
        lock (this.gate)
        {
            if (this.pending is { } going)
            {
                if (this.Stale(going))
                {
                    // ResumeAsync returns it: its record is open and it has no parcel.
                    this.pending = null;
                    this.news.Enqueue(DeliveryNews.Cancelled);
                }
                else
                {
                    going.InSave = true;
                }
            }
            return this.Parcels;
        }
    }

    /// <summary>The save is on disk. Now the vault can be told.</summary>
    public Task OnSavedAsync(CancellationToken cancel = default)
    {
        this.CompleteSave();
        return this.ResumeAsync(cancel);
    }

    /// <summary>The first half of <see cref="OnSavedAsync"/>, which makes no call.</summary>
    public void CompleteSave()
    {
        lock (this.gate)
        {
            if (this.pending is { InSave: true } going)
            {
                this.parcels.Add(going.Parcel);
                this.pending = null;
            }
        }
    }

    /// <summary>
    /// A farmhand's: the host's save holds the parcels of these sessions, so
    /// the vault can be told of them.
    /// </summary>
    public void Confirm(IEnumerable<string> savedSessions)
    {
        lock (this.gate)
        {
            if (this.pending is { } going && savedSessions.Contains(going.Record.SessionId))
            {
                this.parcels.Add(going.Parcel);
                this.pending = null;
            }
        }
    }

    /// <summary>
    /// Settles whatever is open for this farm. Call after a save loads, and from
    /// the timer to retry (SAFE-3).
    /// </summary>
    public async Task ResumeAsync(CancellationToken cancel = default)
    {
        await this.turn.WaitAsync(cancel).ConfigureAwait(false);
        try
        {
            await this.SettleAsync(cancel).ConfigureAwait(false);
        }
        finally
        {
            this.turn.Release();
        }
    }

    /// <summary>Return to title. What no save holds goes back to the vault.</summary>
    public async Task CloseAsync(CancellationToken cancel = default)
    {
        Pending? unsaved;
        lock (this.gate)
        {
            this.closed = true;
            unsaved = this.pending;
            this.pending = null;
        }
        await this.turn.WaitAsync(cancel).ConfigureAwait(false);
        try
        {
            if (unsaved is not null)
            {
                await this.ReturnAllAsync(unsaved.Record, cancel).ConfigureAwait(false);
            }
        }
        finally
        {
            this.turn.Release();
        }
    }

    /// <summary>
    /// Opens every unsealed parcel.
    /// </summary>
    /// <param name="give">Gives this many of an item and returns how many arrived.</param>
    /// <returns>How many arrived. What did not fit stays in its parcel (CON-5).</returns>
    public int Open(Func<string, int, int> give)
    {
        lock (this.gate)
        {
            var total = 0;
            for (var i = 0; i < this.parcels.Count; i++)
            {
                var parcel = this.parcels[i];
                if (parcel.Sealed)
                {
                    continue;
                }
                var left = new List<ParcelItem>();
                foreach (var item in parcel.Items)
                {
                    var wanted = (int)Math.Clamp(item.Quantity, 0, int.MaxValue);
                    var added = Math.Clamp(give(item.NativeItemId, wanted), 0, wanted);
                    total += added;
                    if (added < wanted)
                    {
                        left.Add(item with { Quantity = wanted - added });
                    }
                }
                this.parcels[i] = parcel with { Items = left };
            }
            this.parcels.RemoveAll(p => !p.Sealed && p.Items.Count == 0);
            return total;
        }
    }

    private async Task<OrderOutcome> ClaimAsync(DeliveryRecord record, CancellationToken cancel)
    {
        // On disk before the claim, so that a crash can still return it (SAFE-2).
        if (!this.store.TrySave(record))
        {
            return OrderOutcome.NotRecorded;
        }
        var claim = await this.vault.Claim(record.SessionId, record.ClaimId, cancel).ConfigureAwait(false);
        if (claim.Outcome is VaultOutcome.Refused or VaultOutcome.NotFound or VaultOutcome.Conflict)
        {
            this.store.TrySave(record with { Closed = true });
            return claim.Outcome == VaultOutcome.Conflict ? OrderOutcome.HeldElsewhere : OrderOutcome.Refused;
        }
        if (claim.Outcome != VaultOutcome.Ok)
        {
            // The claim may have landed. Nothing was given, so send it all back.
            await this.ReturnAllAsync(record, cancel).ConfigureAwait(false);
            return OrderOutcome.NoAnswer;
        }

        var read = await this.vault.GetSession(record.SessionId, cancel).ConfigureAwait(false);
        var items = read.Value is { Status: "Active", Items: { } list }
            ? list.Where(i => i.Item.Quantity > 0)
                .Select(i => new ParcelItem(i.Item.Id, i.NativeItemId, i.Item.Quantity))
                .ToList()
            : null;
        if (items is null or { Count: 0 })
        {
            await this.ReturnAllAsync(record, cancel).ConfigureAwait(false);
            return items is null ? OrderOutcome.NoAnswer : OrderOutcome.NothingToSend;
        }
        var beat = await this.vault.Heartbeat(record.SessionId, record.ClaimId, Array.Empty<LiveItem>(), cancel).ConfigureAwait(false);
        if (beat.Outcome != VaultOutcome.Ok)
        {
            await this.ReturnAllAsync(record, cancel).ConfigureAwait(false);
            return OrderOutcome.NoAnswer;
        }

        lock (this.gate)
        {
            if (!this.closed)
            {
                this.pending = new Pending(record, items, this.now());
                return OrderOutcome.Ordered;
            }
        }
        await this.ReturnAllAsync(record, cancel).ConfigureAwait(false);
        return OrderOutcome.Refused;
    }

    /// <summary>Sealed parcels first, then open records that have neither a parcel nor a delivery.</summary>
    private async Task SettleAsync(CancellationToken cancel)
    {
        List<ParcelData> waiting;
        lock (this.gate)
        {
            waiting = this.parcels.Where(p => p.Sealed).ToList();
        }
        foreach (var parcel in waiting)
        {
            if (this.IsClosed)
            {
                return;
            }
            // Without its record nothing says whether it was sent back, so it stays sealed.
            if (this.store.Find(parcel.SessionId) is not { } record || !this.Ours(record))
            {
                continue;
            }
            if (record.FullReturnSent)
            {
                this.Discard(parcel);
                continue;
            }
            await this.ReportAsync(parcel, record, cancel).ConfigureAwait(false);
        }

        foreach (var record in this.store.All())
        {
            if (this.IsClosed)
            {
                return;
            }
            if (record.Closed || !this.Ours(record))
            {
                continue;
            }
            lock (this.gate)
            {
                if (this.pending?.Record.SessionId == record.SessionId
                    || this.parcels.Any(p => p.SessionId == record.SessionId))
                {
                    continue;
                }
            }
            await this.ReturnAllAsync(record, cancel).ConfigureAwait(false);
        }
    }

    /// <summary>Tells the vault that a saved parcel's goods are gone, and unseals it once it agrees.</summary>
    private async Task ReportAsync(ParcelData parcel, DeliveryRecord record, CancellationToken cancel)
    {
        var read = await this.vault.GetSession(record.SessionId, cancel).ConfigureAwait(false);
        if (this.IsClosed)
        {
            return;
        }
        if (read.Outcome == VaultOutcome.NotFound)
        {
            this.Discard(parcel);
            this.store.TrySave(record with { Closed = true });
            return;
        }
        switch (read.Value?.Status)
        {
            case "Reconciled":
                // An earlier report landed without its answer.
                this.Unseal(parcel, record);
                return;
            case "Abandoned":
                // Never report zero to an abandoned session: its 200 does not say
                // which items it applied. The goods go back instead.
                this.Discard(parcel);
                return;
            case "Active":
                break;
            default:
                return;
        }

        var beat = await this.vault.Heartbeat(record.SessionId, record.ClaimId, Array.Empty<LiveItem>(), cancel).ConfigureAwait(false);
        if (this.IsClosed)
        {
            return;
        }
        if (beat.Outcome == VaultOutcome.Conflict)
        {
            this.Discard(parcel);
        }
        if (beat.Outcome != VaultOutcome.Ok)
        {
            return;
        }
        var gone = parcel.Items.Select(i => new LiveItem(i.ItemId, 0)).ToList();
        var sent = await this.vault.Reconcile(record.SessionId, record.ClaimId, gone, cancel).ConfigureAwait(false);
        if (this.IsClosed)
        {
            // The record stays open, so the copy loaded now asks the vault itself.
            return;
        }
        if (sent.Outcome == VaultOutcome.Ok)
        {
            this.Unseal(parcel, record);
        }
        else if (sent.Outcome is VaultOutcome.NotFound or VaultOutcome.Conflict)
        {
            this.Discard(parcel);
            this.store.TrySave(record with { Closed = true });
        }
    }

    private async Task ReturnAllAsync(DeliveryRecord record, CancellationToken cancel)
    {
        if (!record.Vault.Matches(this.linked()))
        {
            return;
        }
        // Recorded before it is sent: once the vault may have the goods back, no
        // parcel for this session may ever open.
        var sending = record with { FullReturnSent = true };
        if (!this.store.TrySave(sending))
        {
            return;
        }
        var sent = await this.vault.Reconcile(record.SessionId, record.ClaimId, Array.Empty<LiveItem>(), cancel).ConfigureAwait(false);
        if (sent.Outcome is VaultOutcome.Ok or VaultOutcome.NotFound or VaultOutcome.Conflict)
        {
            this.store.TrySave(sending with { Closed = true });
        }
    }

    private void Unseal(ParcelData parcel, DeliveryRecord record)
    {
        if (!this.store.TrySave(record with { Closed = true }))
        {
            return;
        }
        // Sent back while this report was out: the vault has the goods.
        if (this.store.Find(record.SessionId) is { FullReturnSent: true })
        {
            this.Discard(parcel);
            return;
        }
        lock (this.gate)
        {
            var index = this.parcels.IndexOf(parcel);
            if (index >= 0)
            {
                this.parcels[index] = parcel with { Sealed = false };
                this.news.Enqueue(DeliveryNews.Arrived);
            }
        }
    }

    private void Discard(ParcelData parcel)
    {
        lock (this.gate)
        {
            if (this.parcels.Remove(parcel))
            {
                this.news.Enqueue(DeliveryNews.Cancelled);
            }
        }
    }

    private bool IsClosed
    {
        get
        {
            lock (this.gate)
            {
                return this.closed;
            }
        }
    }

    private bool Ours(DeliveryRecord record) => record.FarmId == this.farmId && record.Vault.Matches(this.linked());

    private bool Stale(Pending going) => this.now() - going.LastHeard >= Silence;

    private sealed class Pending
    {
        public Pending(DeliveryRecord record, IReadOnlyList<ParcelItem> items, DateTimeOffset heard)
        {
            this.Record = record;
            this.Parcel = new ParcelData(record.SessionId, true, items);
            this.LastHeard = heard;
        }

        public DeliveryRecord Record { get; }
        public ParcelData Parcel { get; }
        public DateTimeOffset LastHeard { get; set; }

        /// <summary>The save being written, or last attempted, holds the parcel.</summary>
        public bool InSave { get; set; }
    }
}
