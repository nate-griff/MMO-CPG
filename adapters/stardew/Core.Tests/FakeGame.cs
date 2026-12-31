using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

/// <summary>
/// A stand-in for the game, so that saves, sleeping and selling can be tested
/// without Stardew Valley. It models when the game keeps things, as the save
/// checks in SPIKE.md found it:
///
/// - what is written at <c>Saving</c> is on disk with that save,
/// - <c>Saved</c> fires after the file is written,
/// - quitting to title without sleeping throws the day away,
/// - a new farm is saved once, without <c>Saving</c> or <c>Saved</c>,
/// - the save folder name identifies the farm.
///
/// It also models what those checks did not try: a crash at each point of a
/// save, a mod that saves during the day, and co-op, which is in
/// FakeGame.Coop.cs.
/// </summary>
internal sealed partial class FakeGame : IGameWorld, IDisposable
{
    private const int Slots = 12;
    private const int MaxStack = 999;

    private readonly Dictionary<string, SaveFile> disk = new();
    private readonly IVaultClient vault;
    private readonly Func<DateTimeOffset> now;

    /// <summary>Where the delivery records go: outside every save, so a crash leaves them.</summary>
    private readonly string folder = Directory.CreateTempSubdirectory("mmocpg").FullName;

    public FakeGame(StatefulVault vault)
        : this(vault, () => vault.Now)
    {
    }

    /// <summary>A fake game in front of any vault, with its clock.</summary>
    public FakeGame(IVaultClient vault, Func<DateTimeOffset> now)
    {
        this.vault = vault;
        this.now = now;
    }

    public string DeliveriesPath => Path.Combine(this.folder, "deliveries.json");

    public void Dispose() => Directory.Delete(this.folder, recursive: true);

    /// <summary>Set to watch this game with the in-game checker.</summary>
    public bool Checked { get; set; }

    /// <summary>The checker's report, when one has been written.</summary>
    public string ReportPath => Path.Combine(this.folder, "check-report.md");
    public string Report => File.ReadAllText(this.ReportPath);

    /// <summary>Makes the game say it removed or gave items when it did not.</summary>
    public bool RemovalLies { get; set; }
    public bool GiveLies { get; set; }

    /// <summary>What a save file holds.</summary>
    public sealed record SaveFile(
        IReadOnlyList<SellCandidate> Inventory,
        AdapterSaveData? Data,
        IReadOnlyDictionary<long, SaveFile>? Farmhands = null);

    public List<SellCandidate> Inventory { get; private set; } = new();
    public AdapterSaveData? Data { get; private set; }
    public string? FarmId { get; private set; }
    public StardewAdapter? Adapter { get; private set; }

    public VaultSettings Settings { get; set; } = Linked();
    public List<string> Messages { get; } = new();
    public List<string> LinkCodes { get; } = new();
    public List<string> Mods { get; } = new();
    public List<string> RefuseBesideMods { get; } = new();

    public int HeldSlot { get; set; }
    public bool IsSplitScreen { get; set; }
    public bool RemovalFails { get; set; }

    public SaveFile OnDisk(string farmId) => this.disk[farmId];

    public static readonly LinkSubject Farmer = new("-123456789", "Robin");

    public static VaultSettings Linked()
    {
        var settings = new VaultSettings { BaseUrl = "https://vault.example" };
        settings.Link(new LinkGrant("token", "player-1", "https://vault.example"));
        return settings;
    }

    public static SellCandidate Stack(string id, int quantity) => new(id, quantity, 0, false, false, false);

    /// <summary>Creating a farm saves it once, before the first day.</summary>
    public Task CreateFarm(string farmId, params SellCandidate[] inventory)
    {
        this.disk[farmId] = new SaveFile(inventory.ToList(), null);
        return this.Load(farmId);
    }

    /// <summary>Starts the mod on a farm, as the game does when a save loads.</summary>
    public async Task Load(string farmId)
    {
        var file = this.disk[farmId];
        this.FarmId = farmId;
        this.Inventory = file.Inventory.ToList();
        this.Data = file.Data;
        this.LoadCabins(file);
        var deliveries = new DeliveryStore(this.DeliveriesPath);
        // A new checker each load, as after a restart of the game.
        var checker = this.Checked ? new HandRunChecker(this.folder, "fake game", now: this.now) : null;
        this.Adapter = new StardewAdapter(this, this.vault, this.Settings, deliveries, this.RefuseBesideMods, this.now, checker);
        this.Adapter.OnSaveLoaded(farmId, this.Data, this.Mods);
        await this.Adapter.SyncAsync();
        this.Adapter.Tick();
    }

    public void Add(string id, int quantity) => this.Inventory.Add(Stack(id, quantity));

    /// <summary>Sleeps: the game saves overnight.</summary>
    public async Task Sleep()
    {
        this.Adapter!.OnSaving();
        this.FarmhandsSaveEvents(saving: true);
        this.WriteDisk();
        this.Adapter.OnSaved();
        this.FarmhandsSaveEvents(saving: false);
        await this.Adapter.SyncAsync();
        this.Adapter.Tick();
        await this.DeliverMessages();
    }

    /// <summary>The game dies during the night, before or after the file is written.</summary>
    public void CrashWhileSaving(bool written)
    {
        this.Adapter!.OnSaving();
        if (written)
        {
            this.WriteDisk();
        }
        this.Crash();
    }

    /// <summary>A mod writes the save during the day. SMAPI raises no save events for it.</summary>
    public void SaveMidDay() => this.WriteDisk();

    public async Task QuitToTitle()
    {
        var closing = this.Adapter!.OnReturnedToTitle();
        this.Crash();
        await closing;
    }

    /// <summary>The game stops with no event at all.</summary>
    public void Crash()
    {
        this.FarmId = null;
        this.Adapter = null;
        this.Data = null;
        this.Inventory = new();
    }

    /// <summary>A minute or a tick passes: the timer syncs and the game ticks.</summary>
    public async Task Tick()
    {
        if (this.Adapter is { } adapter)
        {
            await adapter.SyncAsync();
            adapter.Tick();
        }
    }

    public SellCandidate? Held() => this.HeldSlot < this.Inventory.Count ? this.Inventory[this.HeldSlot] : null;

    public bool TryTakeHeld(SellCandidate expected)
    {
        if (this.RemovalFails || !expected.Equals(this.Held()))
        {
            return false;
        }
        if (!this.RemovalLies)
        {
            this.Inventory.RemoveAt(this.HeldSlot);
        }
        return true;
    }

    public SellCandidate? At(int slot) => slot >= 0 && slot < this.Inventory.Count ? this.Inventory[slot] : null;

    public bool TryTake(int slot, SellCandidate expected)
    {
        if (this.RemovalFails || !expected.Equals(this.At(slot)))
        {
            return false;
        }
        if (!this.RemovalLies)
        {
            this.Inventory.RemoveAt(slot);
        }
        return true;
    }

    public int Give(string nativeItemId, int quantity)
    {
        if (this.GiveLies)
        {
            return quantity;
        }
        var given = 0;
        while (given < quantity && this.Inventory.Count < Slots)
        {
            var stack = Math.Min(quantity - given, MaxStack);
            this.Inventory.Add(Stack(nativeItemId, stack));
            given += stack;
        }
        return given;
    }

    public int CountOf(string nativeItemId) => this.Inventory.Where(s => s.NativeItemId == nativeItemId).Sum(s => s.Quantity);

    /// <summary>Fills every free slot with something else.</summary>
    public void FillInventory()
    {
        while (this.Inventory.Count < Slots)
        {
            this.Add("(O)390", 1);
        }
    }

    public void WriteSaveData(AdapterSaveData data)
    {
        Assert.NotNull(this.FarmId);
        this.Data = data;
        this.KeepInCabin(data);
    }

    public void WriteSettings(VaultSettings settings) => this.Settings = settings;

    public void ShowLinkCode(string code) => this.LinkCodes.Add(code);

    public void Tell(string message) => this.Messages.Add(message);

    /// <summary>Orders a delivery and lets the game tick.</summary>
    public async Task Order()
    {
        await this.Adapter!.OrderDelivery();
        this.Adapter.Tick();
    }

    private void WriteDisk() => this.disk[this.FarmId!] = new SaveFile(this.Inventory.ToList(), this.Data, this.SavedCabins());
}
