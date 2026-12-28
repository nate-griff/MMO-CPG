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
    private Action? next;

    /// <param name="run">Runs vault work off the game thread.</param>
    public Menus(StardewAdapter adapter, Action<Func<CancellationToken, Task>> run)
    {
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
        var choices = new List<(string Label, Action Chosen)>
        {
            ("Box the stack I'm holding (sells after sleep)", this.adapter.SellHeld),
            ($"Sell box ({this.adapter.SellBox.Count})", () => this.ShowSellBox(0)),
            ("Order delivery of what I bought", this.Order),
            ($"Open parcels ({this.adapter.Parcels.Count(x => !x.Sealed)} ready, {this.adapter.Parcels.Count(x => x.Sealed)} sealed)", this.adapter.OpenParcels),
            ("Link to my vault", this.Link),
        };
        this.Ask("MMO CPG", choices);
    }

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

    private void Order()
    {
        // Called on the game thread for its checks; the rest runs off it.
        var ordering = this.adapter.OrderDelivery();
        this.run(_ => ordering);
    }

    private void Link() => this.run(cancel => this.adapter.LinkAsync(c => Task.Delay(TimeSpan.FromSeconds(3), c), cancel));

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
