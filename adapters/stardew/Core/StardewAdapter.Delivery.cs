namespace MmoCpg.Stardew.Core;

public sealed partial class StardewAdapter
{
    private const string UnreadableRecords = "the delivery records file (MmoCpg/deliveries.json) cannot be read";

    private int ordering;
    private volatile IReadOnlyList<VaultItem>? goods;
    private string? lastSealedWarning;

    /// <summary>The parcels of the loaded farm.</summary>
    public IReadOnlyList<ParcelData> Parcels => this.farm?.Delivery.Parcels ?? Array.Empty<ParcelData>();

    /// <summary>What an order would bring, as of the last <see cref="RefreshGoodsAsync"/>. Null before one has answered.</summary>
    public IReadOnlyList<VaultItem>? Goods => this.goods;

    /// <summary>Asks the vault what is waiting there for this game, to show it.</summary>
    public async Task RefreshGoodsAsync(CancellationToken cancel = default)
    {
        var identity = this.settings.Identity;
        var stored = identity is null
            ? new VaultResult<IReadOnlyList<VaultItem>>(VaultOutcome.Unauthorized, null)
            : await this.vault.GetItems(cancel).ConfigureAwait(false);
        if (stored.Value is { } items)
        {
            this.goods = items.Where(Deliverable).ToList();
        }
        else if (stored.Outcome == VaultOutcome.Unauthorized)
        {
            this.goods = null;
        }
    }

    private static bool Deliverable(VaultItem item) =>
        item.OriginGame == "stardew" && item.VaultState == "Stored" && item.Quantity > 0;

    /// <summary>
    /// Orders everything of this game's that sits in the vault, or claims the
    /// checkout already open. It arrives as a parcel after the next sleep.
    /// Call on the game thread; the returned task may finish off it.
    /// </summary>
    public Task OrderDelivery(CancellationToken cancel = default)
    {
        if (this.Unavailable is { } reason)
        {
            this.game.Tell(reason);
            return Task.CompletedTask;
        }
        if (Interlocked.Exchange(ref this.ordering, 1) == 1)
        {
            this.game.Tell("Your order is already being placed.");
            return Task.CompletedTask;
        }
        return this.OrderAsync(this.farm!, cancel);
    }

    /// <summary>Opens the parcels that have arrived.</summary>
    public void OpenParcels()
    {
        if (this.Unavailable is { } reason)
        {
            this.game.Tell(reason);
            return;
        }
        var current = this.farm!;
        if (!current.Delivery.Parcels.Any(p => !p.Sealed))
        {
            this.game.Tell(current.Delivery.WhySealed() is { } why ? Explain(why) : "No parcel has arrived.");
            return;
        }
        var given = current.Delivery.Open(this.game.Give);
        this.Write(current);
        this.game.Tell(current.Delivery.Parcels.Any(p => !p.Sealed)
            ? $"Took {given}. Your inventory is full, so the rest stays in the parcel."
            : $"Took {given} from your parcels.");
    }

    private async Task OrderAsync(Farm current, CancellationToken cancel)
    {
        try
        {
            var stored = await this.vault.GetItems(cancel).ConfigureAwait(false);
            if (stored.Value is not { } items)
            {
                this.messages.Enqueue(stored.Outcome == VaultOutcome.Unauthorized
                    ? "Link to your vault first."
                    : "Could not reach the vault.");
                return;
            }
            var ids = items
                .Where(Deliverable)
                .Select(i => i.Id)
                .ToList();
            var outcome = await current.Delivery.StartAsync(ids, cancel).ConfigureAwait(false);
            this.messages.Enqueue(outcome switch
            {
                OrderOutcome.Ordered => "Ordered. It arrives after you sleep.",
                OrderOutcome.NotLinked => "Link to your vault first.",
                OrderOutcome.NothingToSend => "There is nothing in your vault to deliver.",
                OrderOutcome.AlreadyOnItsWay => "A delivery is already on its way.",
                OrderOutcome.OnAnotherFarm => "Another farm's delivery is still open. Load that farm, or wait a few minutes.",
                OrderOutcome.NotRecorded => this.deliveries.CanRead
                    ? "The order could not be written to disk, so nothing was taken from the vault."
                    : $"Nothing was taken from the vault: {UnreadableRecords}.",
                OrderOutcome.HeldElsewhere => "That delivery cannot be claimed from here. Another game may be holding it, so try again in a few minutes.",
                OrderOutcome.Refused => "The vault would not send it.",
                _ => "Could not reach the vault. Nothing was delivered.",
            });
        }
        finally
        {
            Interlocked.Exchange(ref this.ordering, 0);
        }
    }

    /// <summary>Says once why a parcel will stay sealed until the player does something.</summary>
    private void AnnounceSealed(Farm current)
    {
        var why = current.Delivery.WhySealed();
        var warning = why is null or SealedReason.WaitingForVault ? null : Explain(why.Value);
        if (warning is not null && warning != this.lastSealedWarning)
        {
            this.messages.Enqueue(warning);
        }
        this.lastSealedWarning = warning;
    }

    private static string Explain(SealedReason why) => why switch
    {
        SealedReason.NoRecord => "A parcel is sealed: this computer has no record of ordering it. Load this farm on the computer that ordered it.",
        SealedReason.OtherVault => "A parcel is sealed: it was ordered with another vault or account. Link that one again to open it.",
        SealedReason.UnreadableRecords => $"A parcel is sealed: {UnreadableRecords}.",
        _ => "A parcel is waiting for the vault to confirm it.",
    };

    private void TellDeliveryNews(Farm current)
    {
        while (current.Delivery.TryTakeNews(out var news))
        {
            this.game.Tell(news == DeliveryNews.Arrived
                ? "Your parcel arrived. Open it from the Vault tab in the game menu."
                : "A delivery was called off. Its goods are back in the vault, or held there for its admin.");
        }
    }
}
