using System.Text.Json;
using MmoCpg.Stardew.Core;
using StardewModdingAPI;
using StardewValley;
using SObject = StardewValley.Object;

namespace MmoCpg.Stardew;

/// <summary><see cref="IGameWorld"/> over the running game.</summary>
internal sealed class SmapiGame : IGameWorld
{
    private const string SaveKey = "mmo-cpg";
    internal const string SettingsKey = "vault";
    internal const string AskMessage = "coop-ask";
    internal const string StateMessage = "coop-state";

    private readonly IModHelper helper;
    private readonly IMonitor monitor;

    public SmapiGame(IModHelper helper, IMonitor monitor)
    {
        this.helper = helper;
        this.monitor = monitor;
    }

    /// <summary>A link code waiting until the player can be shown it.</summary>
    public string? LinkCode { get; set; }

    public bool IsSplitScreen => Context.IsSplitScreen;

    public bool IsFarmhand => !Context.IsMainPlayer;

    /// <summary>A farmhand's data is kept with their farmer, under this name, which the host's save holds.</summary>
    private string FarmerKey => $"{this.helper.ModRegistry.ModID}/{SaveKey}";

    private string[] ThisMod => new[] { this.helper.ModRegistry.ModID };

    /// <summary>
    /// What the loaded farm holds for this player. The host's is in SMAPI's save
    /// data. A farmhand cannot read or write that, so theirs is in their farmer's
    /// <c>modData</c>, saved by the host along with their inventory.
    /// </summary>
    public AdapterSaveData? ReadSaveData() => this.IsFarmhand
        ? this.ReadFarmer(Game1.player)
        : this.helper.Data.ReadSaveData<AdapterSaveData>(SaveKey);

    public IReadOnlyDictionary<long, AdapterSaveData> FarmhandData()
    {
        var found = new Dictionary<long, AdapterSaveData>();
        foreach (var farmer in Game1.getAllFarmhands())
        {
            if (this.ReadFarmer(farmer) is { } data)
            {
                found[farmer.UniqueMultiplayerID] = data;
            }
        }
        return found;
    }

    public void AskHost() => this.helper.Multiplayer.SendMessage(
        true, AskMessage, modIDs: this.ThisMod, playerIDs: new[] { Game1.MasterPlayer.UniqueMultiplayerID });

    public void SendHostState(long playerId, HostState state) => this.helper.Multiplayer.SendMessage(
        state, StateMessage, modIDs: this.ThisMod, playerIDs: new[] { playerId });

    private AdapterSaveData? ReadFarmer(Farmer farmer)
    {
        if (!farmer.modData.TryGetValue(this.FarmerKey, out var json))
        {
            return null;
        }
        try
        {
            return JsonSerializer.Deserialize<AdapterSaveData>(json) is { SellBox: not null } data ? data : null;
        }
        catch (JsonException e)
        {
            this.monitor.Log($"Could not read what is kept for {farmer.Name}: {e.Message}", LogLevel.Warn);
            return null;
        }
    }

    public SellCandidate? Held() => Game1.player.CurrentItem is { } item ? Describe(item) : null;

    public bool TryTakeHeld(SellCandidate expected)
    {
        var item = Game1.player.CurrentItem;
        if (item is null || Describe(item) != expected)
        {
            return false;
        }
        Game1.player.removeItemFromInventory(item);
        return !Game1.player.Items.Contains(item);
    }

    public SellCandidate? At(int slot) =>
        slot >= 0 && slot < Game1.player.Items.Count && Game1.player.Items[slot] is { } item ? Describe(item) : null;

    public bool TryTake(int slot, SellCandidate expected)
    {
        if (this.At(slot) != expected)
        {
            return false;
        }
        var item = Game1.player.Items[slot];
        Game1.player.removeItemFromInventory(item);
        return !Game1.player.Items.Contains(item);
    }

    public int Give(string nativeItemId, int quantity)
    {
        if (!ItemRegistry.Exists(nativeItemId))
        {
            return 0;
        }
        var before = this.CountOf(nativeItemId);
        var given = 0;
        while (given < quantity)
        {
            var item = ItemRegistry.Create(nativeItemId);
            item.Stack = Math.Min(quantity - given, item.maximumStackSize());
            try
            {
                Game1.player.addItemToInventory(item);
            }
            catch (Exception e)
            {
                // Whatever did arrive is counted below, so it is not given again.
                this.monitor.Log($"Adding an item failed: {e.Message}", LogLevel.Warn);
            }
            var now = this.CountOf(nativeItemId) - before;
            if (now <= given)
            {
                break;
            }
            given = now;
        }
        return given;
    }

    public int CountOf(string nativeItemId) => Game1.player.Items.CountId(nativeItemId);

    public void WriteSaveData(AdapterSaveData data)
    {
        if (!Context.IsWorldReady)
        {
            return;
        }
        if (this.IsFarmhand)
        {
            Game1.player.modData[this.FarmerKey] = JsonSerializer.Serialize(data);
        }
        else
        {
            this.helper.Data.WriteSaveData(SaveKey, data);
        }
    }

    public void WriteSettings(VaultSettings settings) => this.helper.Data.WriteGlobalData(SettingsKey, settings);

    public void ShowLinkCode(string code) => this.LinkCode = code;

    /// <summary>The last message, for the menu to show: the game's own pop-ups are hidden under it.</summary>
    public (string Text, DateTime At)? LastTold { get; private set; }

    public void Tell(string message)
    {
        this.LastTold = (message, DateTime.UtcNow);
        this.monitor.Log(message, LogLevel.Info);
        if (Context.IsWorldReady)
        {
            Game1.addHUDMessage(new HUDMessage(message, HUDMessage.newQuest_type));
        }
    }

    /// <summary>A display name for a native id.</summary>
    public static string NameOf(string nativeItemId) => ItemRegistry.GetDataOrErrorItem(nativeItemId).DisplayName;

    private static SellCandidate Describe(Item item) => new(
        item.QualifiedItemId,
        item.Stack,
        item.Quality,
        item.modData.Keys.Any(),
        item.Name != ItemRegistry.GetDataOrErrorItem(item.QualifiedItemId).InternalName,
        item is SObject o && (o.preserve.Value.HasValue || !string.IsNullOrEmpty(o.preservedParentSheetIndex.Value)));
}
