using System.Text.RegularExpressions;

namespace MmoCpg.Stardew.Core;

public sealed partial class StardewAdapter
{
    private int buying;

    /// <summary>
    /// Buys into the vault; the goods come with the next delivery ordered. Call
    /// on the game thread; the returned task may finish off it.
    /// </summary>
    public Task Buy(string subcategory, long quantity, CancellationToken cancel = default)
    {
        if (this.Unavailable is { } reason)
        {
            this.game.Tell(reason);
            return Task.CompletedTask;
        }
        if (this.shop.Count == 0 || !this.vault.SupportsRequestKeys)
        {
            this.game.Tell(this.shop.Count == 0
                ? "The vault's price list has not arrived. Try again in a moment."
                : "Your vault is too old for this mod. Update it; nothing was bought.");
            return Task.CompletedTask;
        }
        if (Interlocked.Exchange(ref this.buying, 1) == 1)
        {
            this.game.Tell("Still buying. Try again in a moment.");
            return Task.CompletedTask;
        }
        return this.BuyAsync(subcategory, quantity, cancel);
    }

    private async Task BuyAsync(string subcategory, long quantity, CancellationToken cancel)
    {
        try
        {
            // One key for every attempt, so the vault charges once (CON-8).
            var key = Guid.NewGuid().ToString("N");
            var result = await this.vault.Buy(subcategory, quantity, key, cancel).ConfigureAwait(false);
            for (var retry = 0; retry < 2 && result.Outcome == VaultOutcome.NoAnswer && this.vault.SupportsRequestKeys; retry++)
            {
                result = await this.vault.Buy(subcategory, quantity, key, cancel).ConfigureAwait(false);
            }
            if (result.Value is { } paid)
            {
                this.wallet = paid;
            }
            this.messages.Enqueue(result.Outcome switch
            {
                VaultOutcome.Ok => $"Bought {quantity} x {Words(subcategory)}. Balance: {result.Value!.Balance} coins. Order a delivery to receive it.",
                VaultOutcome.Refused => $"The vault would not sell that: {result.Message}.",
                VaultOutcome.Unauthorized => "Link to your vault first.",
                _ => "The vault did not answer. If the purchase went through, the goods are in your vault.",
            });
        }
        finally
        {
            Interlocked.Exchange(ref this.buying, 0);
        }
    }

    /// <summary>A vault name such as "GreenBean" as words.</summary>
    private static string Words(string name) => Regex.Replace(name, "(?<=[a-z])(?=[A-Z])", " ");
}
