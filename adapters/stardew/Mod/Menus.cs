using MmoCpg.Stardew.Core;
using StardewModdingAPI;
using StardewValley;

namespace MmoCpg.Stardew;

/// <summary>
/// The mod's menus, built from the game's own choice dialog. A choice opens the
/// next dialog on a later tick, once this one has closed.
/// </summary>
internal sealed partial class Menus
{
    private const int PerPage = 6;

    private readonly StardewAdapter adapter;
    private readonly Action<Func<CancellationToken, Task>> run;
    private readonly Action<string> tell;
    private Action? next;

    /// <param name="run">Runs vault work off the game thread.</param>
    /// <param name="tell">Shows the player a short message, which is also logged.</param>
    public Menus(StardewAdapter adapter, Action<Func<CancellationToken, Task>> run, Action<string> tell)
    {
        this.tell = tell;
        this.adapter = adapter;
        this.run = run;
    }

    /// <summary>Call every tick.</summary>
    public void Tick()
    {
        if (this.next is { } open && Context.IsPlayerFree)
        {
            this.next = null;
            open();
        }
    }

    public void Forget() => this.next = null;

    public void Open()
    {
        if (!Context.IsPlayerFree)
        {
            return;
        }
        if (this.adapter.Unavailable is { } reason)
        {
            Game1.drawObjectDialogue(reason);
            return;
        }
        // For the screens after this one: this one shows what the last sync brought.
        this.run(this.adapter.RefreshBalanceAsync);
        var choices = new List<(string Label, Action Chosen)>
        {
            ("Box the stack I'm holding (sells after sleep)", this.adapter.SellHeld),
            ($"Sell box ({this.adapter.SellBox.Count})", () => this.ShowSellBox(0)),
            ("Buy", () => this.ShowShop(0)),
            ("Order delivery of what I bought", this.Order),
            ($"Open parcels ({this.adapter.Parcels.Count(x => !x.Sealed)} ready, {this.adapter.Parcels.Count(x => x.Sealed)} sealed)", this.adapter.OpenParcels),
            (this.adapter.HasOpenLinkCode ? "Show my link code again" : "Link to my vault", this.Link),
        };
        this.Ask($"MMO CPG. {this.Coins()}", choices);
    }

    private string Coins() => this.adapter.Balance is { } coins ? $"Vault balance: {coins} coins." : "Vault balance not known yet.";

    private void ShowSellBox(int from)
    {
        var box = this.adapter.SellBox;
        var choices = new List<(string Label, Action Chosen)>();
        foreach (var entry in box.Skip(from).Take(PerPage))
        {
            var stack = $"{entry.Quantity} x {SmapiGame.NameOf(entry.NativeItemId)}";
            choices.Add(this.adapter.CanTakeBack(entry.Key)
                ? ($"Take back {stack}", () => this.adapter.TakeBack(entry.Key))
                : ($"{stack} ({(this.adapter.WaitsForAnotherVault(entry.Key) ? "boxed for another vault or account" : "waiting for the vault")})", () => { }));
        }
        if (from + PerPage < box.Count)
        {
            choices.Add(("More", () => this.ShowSellBox(from + PerPage)));
        }
        this.Ask(box.Count == 0 ? "The sell box is empty." : "Sell box", choices);
    }

    private void ShowShop(int from)
    {
        var listings = this.adapter.Shop.Where(l => l.NativeItemId is not null && l.BuyPrice > 0).ToList();
        var choices = new List<(string Label, Action Chosen)>();
        foreach (var listing in listings.Skip(from).Take(PerPage))
        {
            choices.Add(($"{SmapiGame.NameOf(listing.NativeItemId!)}: {listing.BuyPrice} coins each", () => this.ShowQuantities(listing)));
        }
        if (from + PerPage < listings.Count)
        {
            choices.Add(("More", () => this.ShowShop(from + PerPage)));
        }
        this.Ask(listings.Count == 0 ? "The price list has not arrived yet." : $"Buy what? {this.Coins()}", choices);
    }

    private void ShowQuantities(ShopListing listing)
    {
        var choices = new[] { 1, 5, 25, 100 }
            .Select(n => ($"{n} for {n * listing.BuyPrice} coins", (Action)(() => this.Buy(listing.Subcategory, n))))
            .ToList();
        this.Ask($"How many {SmapiGame.NameOf(listing.NativeItemId!)}? {this.Coins()}", choices);
    }

    private void Buy(string subcategory, int quantity)
    {
        var buying = this.adapter.Buy(subcategory, quantity);
        this.run(_ => buying);
    }

    private void Order()
    {
        // Called on the game thread for its checks; the rest runs off it.
        var ordering = this.adapter.OrderDelivery();
        this.run(_ => ordering);
    }

    private void Link() => this.run(cancel => this.adapter.LinkAsync(c => Task.Delay(TimeSpan.FromSeconds(3), c), cancel));

    /// <summary>Shows a link code until the player closes it. The menu can show it again.</summary>
    public void ShowLinkCode(string code) =>
        this.Ask($"Enter this code on your vault's dashboard: {code}", new() { ("Copy code", () => this.CopyLinkCode(code)) });

    private void CopyLinkCode(string code)
    {
        var copied = false;
        try
        {
            copied = DesktopClipboard.SetText(code);
        }
        catch (Exception)
        {
            // No clipboard on this system. The code can still be read and typed.
        }
        // Never the code itself: this is logged (AUTH-2).
        this.tell(copied ? "Link code copied." : "The code could not be copied. Open the menu to see it again.");
    }

    private void Ask(string question, List<(string Label, Action Chosen)> choices)
    {
        choices.Add(("Close", () => { }));
        var responses = choices.Select((c, i) => new Response(i.ToString(), c.Label)).ToArray();
        Game1.currentLocation.createQuestionDialogue(question, responses, (_, answer) =>
        {
            if (int.TryParse(answer, out var i) && i >= 0 && i < choices.Count)
            {
                this.next = choices[i].Chosen;
            }
        });
    }
}
