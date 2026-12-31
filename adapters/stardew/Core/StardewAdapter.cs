using System.Collections.Concurrent;

namespace MmoCpg.Stardew.Core;

/// <summary>
/// The adapter itself: what happens on each game event and player action. The
/// mod only connects it to SMAPI and draws its menus.
///
/// Members that return nothing are for the game thread. The async ones may run
/// off it: they never touch <see cref="IGameWorld"/>, and what they have to show
/// or write waits for the next <see cref="Tick"/>.
/// </summary>
public sealed partial class StardewAdapter
{
    private readonly IGameWorld game;
    private readonly IVaultClient vault;
    private readonly VaultSettings settings;
    private readonly DeliveryStore deliveries;
    private readonly HandRunChecker? checker;
    private readonly HashSet<string> refuseBesideMods;
    private readonly Func<DateTimeOffset>? now;
    private readonly ConcurrentQueue<string> messages = new();

    private Farm? farm;
    private volatile Wallet? wallet;
    private volatile IReadOnlyList<ShopListing> shop = Array.Empty<ShopListing>();
    private volatile bool settingsChanged;
    private volatile string? linkCode;
    private volatile string? openLinkCode;
    private string? inactiveReason = "Load a farm first.";
    private string? lastWarning;
    private int linking;

    /// <summary>True from <see cref="OnSaving"/> until the save is on disk.</summary>
    private bool saving;

    /// <param name="refuseBesideMods">
    /// Ids of more mods to turn off beside, on top of <see cref="MidDaySaveMods"/>
    /// (PLAT-1). The vault cannot unblock these: the player added them.
    /// </param>
    public StardewAdapter(
        IGameWorld game,
        IVaultClient vault,
        VaultSettings settings,
        DeliveryStore deliveries,
        IReadOnlyCollection<string>? refuseBesideMods = null,
        Func<DateTimeOffset>? now = null,
        HandRunChecker? checker = null)
    {
        // The checker sees each call pass through, and changes none.
        this.checker = checker;
        this.game = checker?.Watch(game) ?? game;
        this.vault = checker?.Watch(vault) ?? vault;
        this.settings = settings;
        this.deliveries = deliveries;
        this.now = now;
        this.refuseBesideMods = (refuseBesideMods ?? Array.Empty<string>())
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
    }

    /// <summary>The vault's price list, as last fetched.</summary>
    public IReadOnlyList<ShopListing> Shop => this.shop;

    /// <summary>The stacks in the sell box of the loaded farm.</summary>
    public IReadOnlyList<SellEntry> SellBox => this.farm?.Box.Entries ?? Array.Empty<SellEntry>();

    /// <summary>The player's coins when the vault last said, or null when it has not.</summary>
    public long? Balance => this.wallet?.Balance;

    /// <summary>Why nothing can be done right now, or null.</summary>
    public string? Unavailable =>
        this.farm is null ? this.inactiveReason : this.game.IsSplitScreen ? SplitScreenReason : null;

    /// <summary>A save has loaded. Follow with <see cref="SyncAsync"/>.</summary>
    /// <param name="farmId">The save folder name.</param>
    /// <param name="data">What the save holds, or null for a farm that never used the mod.</param>
    /// <param name="loadedMods">The ids of every mod SMAPI loaded.</param>
    public void OnSaveLoaded(string farmId, AdapterSaveData? data, IReadOnlyCollection<string> loadedMods)
    {
        this.farm = null;
        this.saving = false;
        this.lastSealedWarning = null;
        this.ResetCoop();
        // The checker's checks are about saving a farm of one's own.
        if (this.checker is not null)
        {
            this.checker.Paused = this.game.IsFarmhand;
        }
        if (this.game.IsSplitScreen)
        {
            this.inactiveReason = SplitScreenReason;
        }
        else if (loadedMods.FirstOrDefault(this.IsRefused) is { } blocked)
        {
            this.inactiveReason = $"MMO CPG is off: {blocked} can save during the day, which it cannot work beside."
                + (this.refuseBesideMods.Contains(blocked) ? "" : " A vault admin can unblock it.");
            this.RefuseFarmhands(blocked);
        }
        else if (this.game.IsFarmhand)
        {
            this.Join(farmId, data);
            return;
        }
        else
        {
            var loaded = this.LoadFarm(farmId, data);
            // Before anything can be sent, so that the checker knows what the save holds.
            this.checker?.Loaded(farmId, data);
            this.farm = loaded;
            this.HostLoaded();
            return;
        }
        this.game.Tell(this.inactiveReason);
    }

    /// <summary>
    /// The player's own list always holds. The built-in one holds unless the
    /// vault has unblocked the mod. Read only when a save loads: turning off
    /// during a day would leave what was boxed out of the save.
    /// </summary>
    private bool IsRefused(string modId) =>
        this.refuseBesideMods.Contains(modId)
        || (MidDaySaveMods.All.Any(m => string.Equals(m.Id, modId, StringComparison.OrdinalIgnoreCase)) && !this.settings.IsUnblocked(modId));

    /// <summary>The game is saving. A farmhand's game saves nothing, so it waits for the host's word.</summary>
    public void OnSaving()
    {
        if (this.game.IsFarmhand || this.farm is not { } current)
        {
            return;
        }
        this.saving = true;
        current.Box.BeginSave();
        current.Delivery.OnSaving();
        this.Write(current);
        this.checker?.Saving();
        this.HostSaving();
    }

    /// <summary>The save is on disk. Follow with <see cref="SyncAsync"/>.</summary>
    public void OnSaved()
    {
        this.saving = false;
        if (this.game.IsFarmhand || this.farm is not { } current)
        {
            return;
        }
        // Before anything can be sent, for the same reason.
        this.checker?.Saved();
        current.Box.CompleteSave();
        current.Delivery.CompleteSave();
        this.HostSaved();
    }

    /// <summary>Returns a task that sends back what no save holds.</summary>
    public Task OnReturnedToTitle()
    {
        var left = this.farm;
        if (left is not null)
        {
            this.checker?.ReturnedToTitle();
        }
        this.farm = null;
        this.ResetCoop();
        this.inactiveReason = "Load a farm first.";
        return left is null ? Task.CompletedTask : Task.Run(() => left.Delivery.CloseAsync());
    }

    /// <summary>Call every game tick.</summary>
    public void Tick()
    {
        this.AskAgain();
        if (this.farm is { } current && !this.game.IsSplitScreen)
        {
            // The game may already have written the inventory, so it stays as it is until the save is done.
            if (!this.saving)
            {
                this.HandBackRefused(current);
            }
            this.TellDeliveryNews(current);
            this.Write(current);
        }
        if (this.settingsChanged)
        {
            this.settingsChanged = false;
            this.game.WriteSettings(this.settings);
        }
        if (this.linkCode is { } code)
        {
            this.linkCode = null;
            this.game.ShowLinkCode(code);
        }
        while (this.messages.TryDequeue(out var message))
        {
            this.game.Tell(message);
        }
    }

    /// <summary>
    /// Catches up with the vault. Call at startup, after a load, after a save and
    /// from a timer every 60 seconds.
    /// </summary>
    public async Task SyncAsync(CancellationToken cancel = default)
    {
        // With or without a farm: the answer has to be there when one loads.
        await this.RefreshModsAsync(cancel).ConfigureAwait(false);
        if (this.farm is not { } current)
        {
            return;
        }
        var listings = await this.vault.GetShop(cancel).ConfigureAwait(false);
        if (listings.Value is { } list)
        {
            this.shop = list;
        }
        var report = await current.Box.FlushAsync(this.vault, () => this.settings.Identity, cancel).ConfigureAwait(false);
        this.Announce(report, await this.RefreshBalanceAsync(cancel).ConfigureAwait(false));
        await current.Delivery.HeartbeatAsync(cancel).ConfigureAwait(false);
        await current.Delivery.ResumeAsync(cancel).ConfigureAwait(false);
        this.AnnounceSealed(current);
    }

    private async Task RefreshModsAsync(CancellationToken cancel)
    {
        var result = await this.vault.GetMods(cancel).ConfigureAwait(false);
        if (result.Value is not { } answer)
        {
            return;
        }
        var held = this.settings.Mods;
        if (held is null || held.BaseUrl != answer.BaseUrl || !held.Unblocked.SequenceEqual(answer.Unblocked))
        {
            this.settings.Mods = answer;
            this.settingsChanged = true;
        }
    }

    /// <summary>Asks the vault for the balance. False when it did not say.</summary>
    public async Task<bool> RefreshBalanceAsync(CancellationToken cancel = default)
    {
        var before = this.wallet;
        var result = this.settings.Identity is null
            ? new VaultResult<Wallet>(VaultOutcome.Unauthorized, null)
            : await this.vault.GetWallet(cancel).ConfigureAwait(false);
        if (result.Value is not null || result.Outcome == VaultOutcome.Unauthorized)
        {
            // A purchase answered meanwhile knows better than this older answer.
            Interlocked.CompareExchange(ref this.wallet, result.Value, before);
        }
        return result.Value is not null;
    }

    /// <summary>Moves the held stack into the sell box. It sells after the next sleep.</summary>
    public void SellHeld() => this.Box(this.game.Held, "Hold the stack you want to sell.", this.game.TryTakeHeld);

    /// <summary>Moves the stack in one inventory slot into the sell box, as <see cref="SellHeld"/> does.</summary>
    public void SellSlot(int slot) =>
        this.Box(() => this.game.At(slot), "That slot is empty.", candidate => this.game.TryTake(slot, candidate));

    private void Box(Func<SellCandidate?> find, string nothingThere, Func<SellCandidate, bool> take)
    {
        if (this.Unavailable is { } reason)
        {
            this.game.Tell(reason);
            return;
        }
        var current = this.farm!;
        if (find() is not { } candidate)
        {
            this.game.Tell(nothingThere);
            return;
        }
        if (this.shop.Count == 0)
        {
            this.game.Tell("The vault's price list has not arrived. Try again in a moment.");
            return;
        }
        if (!current.Box.TryAdd(candidate, this.shop, this.settings.Identity, out var entry, out var refusal))
        {
            this.game.Tell(refusal);
            return;
        }
        if (!take(candidate))
        {
            // The stack is still the player's. Drop the entry without giving anything.
            current.Box.Return(entry.Key, (_, quantity) => quantity);
            this.game.Tell("The stack could not be taken, so nothing was boxed.");
            return;
        }
        this.Write(current);
        this.game.Tell($"Boxed {entry.Quantity}. It sells after you sleep.");
    }

    /// <summary>Takes a stack back out of the sell box, when it has not been saved yet.</summary>
    public void TakeBack(string key)
    {
        if (this.Unavailable is { } reason)
        {
            this.game.Tell(reason);
            return;
        }
        var current = this.farm!;
        if (!current.Box.CanTakeBack(key))
        {
            this.game.Tell("That stack was saved with your farm and may already be sold.");
            return;
        }
        if (current.Box.Return(key, this.game.Give) == 0)
        {
            this.game.Tell("Your inventory is full.");
        }
        this.Write(current);
    }

    public bool CanTakeBack(string key) => this.farm?.Box.CanTakeBack(key) == true;

    /// <summary>Whether a saved stack is held because another vault or account is linked now.</summary>
    public bool WaitsForAnotherVault(string key) =>
        this.farm is { } current
        && current.Box.Entries.FirstOrDefault(e => e.Key == key) is { Refused: false } entry
        && !current.Box.CanTakeBack(key)
        && !entry.Vault.Matches(this.settings.Identity);

    /// <summary>Whether a link code is waiting to be entered. <see cref="LinkAsync"/> then shows it again.</summary>
    public bool HasOpenLinkCode => this.openLinkCode is not null;

    /// <summary>
    /// Links to the player's account with a one-time code (AUTH-1). Returns when
    /// the code is used or expires. While one is open, shows that one again.
    /// </summary>
    /// <param name="subject">Read on the game thread before this runs off it.</param>
    /// <param name="wait">Waits between polls.</param>
    public async Task LinkAsync(LinkSubject subject, Func<CancellationToken, Task> wait, CancellationToken cancel = default)
    {
        if (Interlocked.Exchange(ref this.linking, 1) == 1)
        {
            // The player may have closed the code before entering it.
            if (this.openLinkCode is { } open)
            {
                this.linkCode = open;
            }
            else
            {
                this.messages.Enqueue("Still asking your vault for a link code.");
            }
            return;
        }
        try
        {
            var start = await this.vault.LinkStart(subject, cancel).ConfigureAwait(false);
            if (start.Value is not { } link)
            {
                this.messages.Enqueue("Could not reach the vault to start linking.");
                return;
            }
            if (this.settings.SendsUnencrypted)
            {
                this.messages.Enqueue("Warning: this vault address is not encrypted, so others on the network could read your link.");
            }
            this.openLinkCode = link.Code;
            this.linkCode = link.Code;
            var until = DateTimeOffset.TryParse(link.ExpiresAt, out var expires) ? expires : DateTimeOffset.UtcNow.AddMinutes(10);
            while (DateTimeOffset.UtcNow < until && !cancel.IsCancellationRequested)
            {
                await wait(cancel).ConfigureAwait(false);
                var poll = await this.vault.LinkPoll(link.Code, cancel).ConfigureAwait(false);
                if (poll.Value is { } grant)
                {
                    this.settings.Link(grant);
                    this.settingsChanged = true;
                    this.wallet = null;
                    this.goods = null;
                    this.lastWarning = null;
                    this.lastSealedWarning = null;
                    this.messages.Enqueue("Linked to your vault.");
                    // Fetches the prices now, so that buying works without waiting for the timer.
                    await this.SyncAsync(cancel).ConfigureAwait(false);
                    return;
                }
                if (poll.Outcome == VaultOutcome.NotFound)
                {
                    break;
                }
            }
            this.messages.Enqueue("The link code expired. Start linking again.");
        }
        finally
        {
            this.openLinkCode = null;
            Interlocked.Exchange(ref this.linking, 0);
        }
    }

    /// <param name="host">For a farmhand, what the host's last finished save holds.</param>
    private Farm LoadFarm(string farmId, AdapterSaveData? data, HostState? host = null)
    {
        // A farmhand's parcel that no finished save holds is a day thrown away:
        // without it, the open record sends the goods back.
        var parcels = host is null ? data?.Parcels : data?.Parcels?.Where(p => host.SavedSessions.Contains(p.SessionId));
        var delivery = new DeliveryMachine(
            this.vault, () => this.settings.Identity, this.deliveries, farmId, parcels, this.now, farmhand: host is not null);
        return new Farm(farmId, new SellOutbox(data?.SellBox, host?.SavedKeys), delivery) { Written = data };
    }

    private void Announce(SellReport report, bool balanceKnown)
    {
        if (report.Sold > 0)
        {
            this.messages.Enqueue($"The vault paid for {report.Sold} stack(s)." + (balanceKnown ? $" Balance: {this.Balance} coins." : ""));
        }
        var warning = report.VaultTooOld ? "Your vault is too old for this mod. Update it; nothing was sent."
            : report.Unauthorized ? "The vault no longer accepts your link. Link again."
            : report.ForAnotherVault > 0 ? $"{report.ForAnotherVault} stack(s) in the sell box were boxed for another vault or account. Link that one again to sell them."
            : null;
        if (warning is not null && warning != this.lastWarning)
        {
            this.messages.Enqueue(warning);
        }
        this.lastWarning = warning;
    }

    private void HandBackRefused(Farm current)
    {
        foreach (var entry in current.Box.Entries.Where(e => e.Refused))
        {
            if (current.Box.Return(entry.Key, this.game.Give) > 0)
            {
                this.game.Tell("The vault would not buy a stack, so it is back in your inventory.");
            }
        }
    }

    /// <summary>Keeps the game's copy of the adapter data current, so that any save holds it.</summary>
    private void Write(Farm current)
    {
        var data = this.Snapshot(current);
        if (current.Written is null ? IsEmpty(data) : Same(current.Written, data))
        {
            return;
        }
        this.game.WriteSaveData(data);
        current.Written = data;
    }

    private AdapterSaveData Snapshot(Farm current) => new(current.Box.Entries, current.Delivery.Parcels);

    private static bool IsEmpty(AdapterSaveData data) => data.SellBox.Count == 0 && data.Parcels is null or { Count: 0 };

    private static bool Same(AdapterSaveData first, AdapterSaveData second) =>
        first.SellBox.SequenceEqual(second.SellBox)
        && (first.Parcels ?? Array.Empty<ParcelData>()).SequenceEqual(second.Parcels ?? Array.Empty<ParcelData>());

    private sealed class Farm
    {
        public Farm(string id, SellOutbox box, DeliveryMachine delivery)
        {
            this.Id = id;
            this.Box = box;
            this.Delivery = delivery;
        }

        public string Id { get; }
        public SellOutbox Box { get; }
        public DeliveryMachine Delivery { get; }

        /// <summary>What the game's copy of the adapter data holds.</summary>
        public AdapterSaveData? Written { get; set; }
    }
}
