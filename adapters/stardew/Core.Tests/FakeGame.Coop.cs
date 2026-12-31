using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

/// <summary>
/// Co-op, as the adapter relies on it and as no one has yet tried it in the
/// game: a farmhand's inventory and data are one thing, held live by the host's
/// game and written only by its save, and a farmhand who joins gets what the
/// host holds at that moment.
/// </summary>
internal sealed partial class FakeGame
{
    /// <summary>One farmhand as the host's game holds them.</summary>
    private sealed class Cabin
    {
        public List<SellCandidate> Inventory { get; init; } = new();
        public AdapterSaveData? Data { get; set; }
    }

    private readonly Dictionary<long, Cabin> cabins = new();
    private readonly Dictionary<long, FakeGame> joined = new();

    /// <summary>Mod messages on the way, kept by the host's game.</summary>
    private readonly Queue<Func<Task>> messages = new();

    private FakeGame? host;
    private long playerId;

    public bool IsFarmhand => this.host is not null;

    /// <summary>False for a host who does not run the mod.</summary>
    public bool RunsMod { get; set; } = true;

    /// <summary>Gives a farmhand something on this host's farm, before or after they first join.</summary>
    public void GiveFarmhand(long id, params SellCandidate[] stacks) => this.CabinOf(id).Inventory.AddRange(stacks);

    public IReadOnlyList<SellCandidate> FarmhandInventory(long id) => this.CabinOf(id).Inventory;

    /// <summary>Joins another player's farm, or rejoins it.</summary>
    public async Task Join(FakeGame farm, long id)
    {
        this.host = farm;
        this.playerId = id;
        farm.joined[id] = this;
        var cabin = farm.CabinOf(id);
        this.FarmId = $"coop-{id}";
        this.Inventory = cabin.Inventory;
        this.Data = cabin.Data;
        this.Adapter = new StardewAdapter(
            this, this.vault, this.Settings, new DeliveryStore(this.DeliveriesPath), this.RefuseBesideMods, this.now);
        this.Adapter.OnSaveLoaded(this.FarmId, this.Data, this.Mods);
        await farm.DeliverMessages();
    }

    /// <summary>The farmhand returns to title, or their connection drops: the host's game keeps them.</summary>
    public async Task Leave()
    {
        this.host!.joined.Remove(this.playerId);
        await this.QuitToTitle();
    }

    /// <summary>The farmhand's game dies with no event.</summary>
    public void Die()
    {
        this.host!.joined.Remove(this.playerId);
        this.Crash();
    }

    /// <summary>The host quits, which puts every farmhand out.</summary>
    public async Task HostQuits()
    {
        foreach (var farmhand in this.joined.Values.ToList())
        {
            await farmhand.Leave();
        }
        await this.QuitToTitle();
    }

    public async Task DeliverMessages()
    {
        while (this.messages.TryDequeue(out var message))
        {
            await message();
        }
    }

    public IReadOnlyDictionary<long, AdapterSaveData> FarmhandData() =>
        this.cabins.Where(c => c.Value.Data is not null).ToDictionary(c => c.Key, c => c.Value.Data!);

    public void AskHost()
    {
        var farm = this.host!;
        var id = this.playerId;
        farm.messages.Enqueue(() =>
        {
            if (farm.RunsMod)
            {
                farm.Adapter?.OnFarmhandAsked(id);
            }
            return Task.CompletedTask;
        });
    }

    public void SendHostState(long id, HostState state) => this.messages.Enqueue(async () =>
    {
        if (this.joined.TryGetValue(id, out var farmhand) && farmhand.Adapter is { } adapter && adapter.OnHostState(state))
        {
            await adapter.SyncAsync();
            adapter.Tick();
        }
    });

    private Cabin CabinOf(long id)
    {
        if (!this.cabins.TryGetValue(id, out var cabin))
        {
            this.cabins[id] = cabin = new Cabin();
        }
        return cabin;
    }

    private void KeepInCabin(AdapterSaveData data)
    {
        if (this.host is { } farm)
        {
            farm.CabinOf(this.playerId).Data = data;
        }
    }

    private void LoadCabins(SaveFile file)
    {
        this.cabins.Clear();
        this.joined.Clear();
        this.messages.Clear();
        foreach (var (id, saved) in file.Farmhands ?? new Dictionary<long, SaveFile>())
        {
            this.cabins[id] = new Cabin { Inventory = saved.Inventory.ToList(), Data = saved.Data };
        }
    }

    private IReadOnlyDictionary<long, SaveFile> SavedCabins() =>
        this.cabins.ToDictionary(c => c.Key, c => new SaveFile(c.Value.Inventory.ToList(), c.Value.Data));

    /// <summary>A farmhand's game may raise the save events too, and must do nothing on them.</summary>
    private void FarmhandsSaveEvents(bool saving)
    {
        foreach (var farmhand in this.joined.Values)
        {
            if (saving)
            {
                farmhand.Adapter!.OnSaving();
            }
            else
            {
                farmhand.Adapter!.OnSaved();
            }
        }
    }
}
