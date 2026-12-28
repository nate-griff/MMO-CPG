namespace MmoCpg.Stardew.Core;

public sealed partial class StardewAdapter
{
    private int ordering;

    /// <summary>The parcels of the loaded farm.</summary>
    public IReadOnlyList<ParcelData> Parcels => this.farm?.Delivery.Parcels ?? Array.Empty<ParcelData>();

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
            this.game.Tell("No parcel has arrived.");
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
                .Where(i => i.OriginGame == "stardew" && i.VaultState == "Stored" && i.Quantity > 0)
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
                OrderOutcome.NotRecorded => "The order could not be written to disk, so nothing was taken from the vault.",
                OrderOutcome.Refused => "The vault would not send it.",
                _ => "Could not reach the vault. Nothing was delivered.",
            });
        }
        finally
        {
            Interlocked.Exchange(ref this.ordering, 0);
        }
    }

    private void TellDeliveryNews(Farm current)
    {
        while (current.Delivery.TryTakeNews(out var news))
        {
            this.game.Tell(news == DeliveryNews.Arrived
                ? "Your parcel arrived. Open it from the MMO CPG menu."
                : "A delivery was called off. Its goods are back in the vault, or held there for its admin.");
        }
    }
}
