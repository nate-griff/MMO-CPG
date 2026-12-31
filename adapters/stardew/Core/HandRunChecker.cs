using System.Text;
using System.Text.Json;

namespace MmoCpg.Stardew.Core;

/// <summary>
/// Watches the mod while a person plays, marks each hand-run check PASS or FAIL,
/// and writes a report. It only watches: it passes every call through unchanged,
/// reads inventory counts, and never gives, takes, saves or presses anything.
///
/// What it expects is kept on disk, because several checks end with a quit and
/// are judged the next time the farm loads. A FAIL stays until the report's
/// folder is cleared.
/// </summary>
public sealed class HandRunChecker
{
    /// <summary>The crops the vault trades in version one.</summary>
    private static readonly string[] Crops = { "(O)24", "(O)190", "(O)192", "(O)284", "(O)Carrot", "(O)262", "(O)276" };

    private static readonly (string Id, string Title, string How)[] Checks =
    {
        ("link", "Linking to the vault", "Menu, Link to my vault, enter the code on the dashboard"),
        ("box", "Boxing a stack takes it from the inventory", "Hold a crop, menu, Box the stack"),
        ("quit-sale", "Quitting before sleep gives a boxed stack back", "Sleep with a stack in your inventory, box it, quit to title, load the farm"),
        ("wait", "Nothing is sold before sleep", "Box a stack and sleep"),
        ("paid", "A boxed stack is paid for after sleep", "Box a stack and sleep"),
        ("buy", "Buying with coins", "Menu, Buy"),
        ("quit-order", "Quitting before sleep sends an order back", "Order a delivery, quit to title, load the farm"),
        ("parcel", "An order becomes a parcel at sleep", "Order a delivery and sleep"),
        ("unseal", "The parcel unseals after sleep", "Order a delivery and sleep"),
        ("open", "Opening a parcel puts the goods in the inventory", "Menu, Open parcels"),
    };

    private static readonly TimeSpan Silence = TimeSpan.FromMinutes(5);
    private static readonly JsonSerializerOptions Json = new() { IncludeFields = false, WriteIndented = true };

    private readonly object gate = new();
    private readonly string folder;
    private readonly string versions;
    private readonly Action<string> log;
    private readonly Func<DateTimeOffset> now;
    private readonly State state;

    private IGameWorld? game;
    private string? farm;
    private AdapterSaveData written = new(Array.Empty<SellEntry>());
    private AdapterSaveData saving = new(Array.Empty<SellEntry>());
    private Dictionary<string, int> savingCounts = new();
    private int given;

    /// <param name="folder">Where the report and the checker's notes go.</param>
    /// <param name="versions">The game, SMAPI and mod versions, for the report.</param>
    public HandRunChecker(string folder, string versions, Action<string>? log = null, Func<DateTimeOffset>? now = null)
    {
        this.folder = folder;
        this.versions = versions;
        this.log = log ?? (_ => { });
        this.now = now ?? (() => DateTimeOffset.UtcNow);
        this.state = this.ReadState();
        this.Observe(() => { });
    }

    public string ReportPath => Path.Combine(this.folder, "check-report.md");

    /// <summary>Set on another player's farm, which these checks do not judge.</summary>
    public bool Paused { get; set; }

    private string StatePath => Path.Combine(this.folder, "check-state.json");

    public IGameWorld Watch(IGameWorld inner) => new WatchedGame(this, this.game = inner);

    public IVaultClient Watch(IVaultClient inner) => new WatchedVault(this, inner);

    /// <summary>A save has loaded. Call before the mod does anything with it.</summary>
    public void Loaded(string farmId, AdapterSaveData? data) => this.Observe(() =>
    {
        this.farm = farmId;
        this.written = data ?? new(Array.Empty<SellEntry>());
        var boxed = this.written.SellBox.Select(e => e.Key).ToHashSet();
        var parcels = Sessions(this.written);
        var counts = this.Counts();

        foreach (var (key, stack) in this.state.Unsaved.Where(u => u.Value.Farm == farmId).ToList())
        {
            // A key the save does hold was saved without a sleep being seen.
            if (!boxed.Contains(key))
            {
                var before = this.state.Counts.GetValueOrDefault(farmId)?.GetValueOrDefault(stack.Item) ?? 0;
                var held = counts.GetValueOrDefault(stack.Item);
                if (this.state.Sent.Contains(key))
                {
                    this.Mark("quit-sale", false, "a stack was sent to the vault and then came back with the last save");
                }
                else if (held == before && before > 0)
                {
                    this.Mark("quit-sale", true, "the stack was back after quitting, and nothing was sent for it");
                }
                else if (held == before)
                {
                    // Harvested since the last sleep, so no save had it to give back.
                    this.Note("quit-sale", $"not judged: the last sleep saved no {stack.Item}, so there was nothing to give back. Sleep with the stack in your inventory, then box it and quit");
                }
                else
                {
                    // A save the checker did not see changes the counts, and so would a fault.
                    this.Note("quit-sale", $"not judged: after quitting, the inventory holds {held} of {stack.Item}, and the last sleep saved {before}. A mod that saves during the day does this. Try again");
                }
            }
            this.state.Unsaved.Remove(key);
        }
        this.state.Saved.UnionWith(boxed);

        foreach (var (session, order) in this.state.Orders.Where(o => o.Value.Farm == farmId && !o.Value.Saved))
        {
            if (parcels.Contains(session))
            {
                order.Saved = true;
                this.Mark("parcel", true, "the save held the parcel");
            }
            else
            {
                order.Left = true;
            }
        }
        this.state.Counts[farmId] = counts;
    });

    /// <summary>The game is saving, and the mod has written its data.</summary>
    public void Saving() => this.Observe(() =>
    {
        this.saving = this.written;
        this.savingCounts = this.Counts();
    });

    /// <summary>The save is on disk.</summary>
    public void Saved() => this.Observe(() =>
    {
        if (this.farm is not { } current)
        {
            return;
        }
        var keys = this.saving.SellBox.Select(e => e.Key).ToList();
        this.state.Saved.UnionWith(keys);
        keys.ForEach(k => this.state.Unsaved.Remove(k));
        this.state.Counts[current] = this.savingCounts;

        var parcels = Sessions(this.saving);
        // An order from a thrown-away day can linger until the vault takes it back.
        foreach (var (session, order) in this.state.Orders.Where(o => o.Value.Farm == current && !o.Value.Saved && !o.Value.Left).ToList())
        {
            if (parcels.Contains(session))
            {
                order.Saved = true;
                this.Mark("parcel", true, "the order was in the save as a parcel");
                continue;
            }
            if (this.now() - order.Heard < Silence)
            {
                this.Mark("parcel", false, "slept after ordering, and the save held no parcel");
            }
            else
            {
                this.log("An order was called off before sleep: the vault had not been heard from for five minutes.");
            }
            this.state.Orders.Remove(session);
        }
    });

    public void ReturnedToTitle() => this.Observe(() =>
    {
        foreach (var order in this.state.Orders.Values.Where(o => o.Farm == this.farm && !o.Saved))
        {
            order.Left = true;
        }
        this.farm = null;
        this.written = new(Array.Empty<SellEntry>());
    });

    private void Boxed(SellCandidate stack, int before, int after) => this.Observe(() =>
        this.Mark("box", before - after == stack.Quantity, $"{stack.NativeItemId}: {before} before, {after} after boxing {stack.Quantity}"));

    private void Wrote(AdapterSaveData data) => this.Observe(() =>
    {
        foreach (var entry in data.SellBox.Where(e => !e.Refused))
        {
            if (this.farm is { } current && !this.state.Saved.Contains(entry.Key) && !this.state.Sent.Contains(entry.Key))
            {
                this.state.Unsaved[entry.Key] = new Stack(current, entry.NativeItemId);
            }
        }
        var boxed = data.SellBox.Select(e => e.Key).ToHashSet();
        foreach (var key in this.state.Unsaved.Where(u => u.Value.Farm == this.farm && !boxed.Contains(u.Key)).Select(u => u.Key).ToList())
        {
            this.state.Unsaved.Remove(key);
        }

        var after = (data.Parcels ?? Array.Empty<ParcelData>()).ToDictionary(p => p.SessionId);
        foreach (var parcel in after.Values.Where(p => !p.Sealed && this.state.Orders.ContainsKey(p.SessionId)))
        {
            this.Mark("unseal", true, "the vault confirmed the parcel after sleep");
            this.state.Orders.Remove(parcel.SessionId);
        }
        var taken = (this.written.Parcels ?? Array.Empty<ParcelData>())
            .Where(p => !p.Sealed)
            .Sum(p => Total(p) - (after.TryGetValue(p.SessionId, out var left) ? Total(left) : 0));
        if (taken > 0)
        {
            this.Mark("open", this.given >= taken, $"{taken} left the parcels and {this.given} reached the inventory");
        }
        this.given = 0;
        this.written = data;
    });

    private void Gave(int claimed, int arrived)
    {
        // A full inventory is tried again every tick, and there is nothing new to record.
        if (claimed == 0 && arrived == 0)
        {
            return;
        }
        this.Observe(() =>
        {
            this.given += arrived;
            if (claimed != arrived)
            {
                this.Mark("open", false, $"the game reported {claimed} given, but the inventory gained {arrived}");
            }
        });
    }

    private void Selling(string key, VaultOutcome outcome, string? message) => this.Observe(() =>
    {
        var saved = this.state.Saved.Contains(key);
        this.Mark("wait", saved, saved ? "sent only after its save" : "a stack was sent before any save held it");
        this.state.Sent.Add(key);
        if (outcome == VaultOutcome.Ok)
        {
            this.Mark("paid", true, "the vault paid");
        }
        else if (outcome == VaultOutcome.Refused)
        {
            // The vault may refuse for good reason, and the stack then comes back.
            this.Note("paid", $"not judged: the vault refused a stack ({message}). Try again with another");
        }
    });

    private void Claimed(string session) => this.Observe(() =>
    {
        if (this.farm is { } current)
        {
            this.state.Orders[session] = new Order { Farm = current, Heard = this.now() };
        }
    });

    private void Beat(string session, VaultOutcome outcome) => this.Observe(() =>
    {
        if (!this.state.Orders.TryGetValue(session, out var order) || order.Saved)
        {
            return;
        }
        if (outcome == VaultOutcome.Ok)
        {
            order.Heard = this.now();
        }
        else if (outcome is VaultOutcome.NotFound or VaultOutcome.Conflict)
        {
            this.state.Orders.Remove(session);
        }
    });

    private void Reconciled(string session, int items, VaultOutcome outcome) => this.Observe(() =>
    {
        if (!this.state.Orders.TryGetValue(session, out var order))
        {
            return;
        }
        if (items > 0)
        {
            if (!order.Saved)
            {
                this.Mark("quit-order", false, "the vault was told the goods were gone before any save held them");
            }
            return;
        }
        // An empty report sends everything back.
        if (!order.Left)
        {
            this.state.Orders.Remove(session);
        }
        else if (outcome == VaultOutcome.Ok)
        {
            this.Mark("quit-order", true, "the order went back to the vault after quitting");
            this.state.Orders.Remove(session);
        }
    });

    private void Passed(string check, string detail) => this.Observe(() => this.Mark(check, true, detail));

    private void Mark(string check, bool passed, string detail)
    {
        var result = this.state.Results.TryGetValue(check, out var seen) ? seen : new Result();
        result.Open = false;
        result.Failed |= !passed;
        // Keep the first failure's words: later passes do not explain it away.
        if (!passed || !result.Failed)
        {
            result.Detail = detail;
        }
        result.Seen = this.now().ToString("yyyy-MM-dd HH:mm 'UTC'");
        this.state.Results[check] = result;
        this.log($"Check '{check}': {(passed ? "PASS" : "FAIL")}. {detail}");
    }

    /// <summary>
    /// Records what was seen without a verdict, where ordinary play and a fault
    /// look alike. It never replaces a verdict.
    /// </summary>
    private void Note(string check, string detail)
    {
        if (this.state.Results.TryGetValue(check, out var seen) && !seen.Open)
        {
            return;
        }
        this.state.Results[check] = new Result { Open = true, Detail = detail, Seen = this.now().ToString("yyyy-MM-dd HH:mm 'UTC'") };
        this.log($"Check '{check}': NOT YET. {detail}");
    }

    /// <summary>Runs one observation, then writes it down. A fault here never reaches the game.</summary>
    private void Observe(Action observe)
    {
        if (this.Paused)
        {
            return;
        }
        try
        {
            lock (this.gate)
            {
                observe();
                Directory.CreateDirectory(this.folder);
                Replace(this.StatePath, JsonSerializer.Serialize(this.state, Json));
                Replace(this.ReportPath, this.Report());
            }
        }
        catch (Exception e)
        {
            this.log($"The checker could not record something: {e.Message}");
        }
    }

    private string Report()
    {
        var report = new StringBuilder();
        report.Append("# MMO CPG hand-run checks\n\n").Append(this.versions).Append(".\n\n");
        report.Append("| Check | Result | What was seen, or how to try it | When |\n|---|---|---|---|\n");
        foreach (var (id, title, how) in Checks)
        {
            var found = this.state.Results.TryGetValue(id, out var result);
            var mark = !found || result!.Open ? "NOT YET" : result!.Failed ? "FAIL" : "PASS";
            var text = found ? result!.Detail.Replace("|", "/").ReplaceLineEndings(" ") : how;
            report.Append($"| {title} | {mark} | {text} | {result?.Seen} |\n");
        }
        report.Append("\nNot judged here: whether the menus and link code are readable, multiplayer, and other mods.\n");
        return report.ToString();
    }

    private State ReadState()
    {
        try
        {
            return File.Exists(this.StatePath)
                ? JsonSerializer.Deserialize<State>(File.ReadAllText(this.StatePath), Json) ?? new State()
                : new State();
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException)
        {
            return new State();
        }
    }

    private Dictionary<string, int> Counts() => Crops.ToDictionary(c => c, c => this.game!.CountOf(c));

    private static HashSet<string> Sessions(AdapterSaveData data) =>
        (data.Parcels ?? Array.Empty<ParcelData>()).Select(p => p.SessionId).ToHashSet();

    private static long Total(ParcelData parcel) => parcel.Items.Sum(i => i.Quantity);

    private static void Replace(string path, string text)
    {
        File.WriteAllText(path + ".tmp", text);
        File.Move(path + ".tmp", path, overwrite: true);
    }

    private sealed class State
    {
        public Dictionary<string, Result> Results { get; set; } = new();

        /// <summary>Boxed stacks no save has held, by key.</summary>
        public Dictionary<string, Stack> Unsaved { get; set; } = new();
        public HashSet<string> Saved { get; set; } = new();
        public HashSet<string> Sent { get; set; } = new();

        /// <summary>Claimed orders still being followed, by session.</summary>
        public Dictionary<string, Order> Orders { get; set; } = new();

        /// <summary>Crop counts at each farm's last save or load.</summary>
        public Dictionary<string, Dictionary<string, int>> Counts { get; set; } = new();
    }

    private sealed record Stack(string Farm, string Item);

    private sealed class Order
    {
        public string Farm { get; set; } = "";
        public bool Saved { get; set; }

        /// <summary>The day was thrown away before the order was saved.</summary>
        public bool Left { get; set; }
        public DateTimeOffset Heard { get; set; }
    }

    private sealed class Result
    {
        public bool Failed { get; set; }

        /// <summary>Something was seen, but it says nothing either way.</summary>
        public bool Open { get; set; }
        public string Detail { get; set; } = "";
        public string Seen { get; set; } = "";
    }

    private sealed class WatchedGame : IGameWorld
    {
        private readonly HandRunChecker checker;
        private readonly IGameWorld inner;

        public WatchedGame(HandRunChecker checker, IGameWorld inner)
        {
            this.checker = checker;
            this.inner = inner;
        }

        public bool IsSplitScreen => this.inner.IsSplitScreen;

        public bool IsFarmhand => this.inner.IsFarmhand;

        public IReadOnlyDictionary<long, AdapterSaveData> FarmhandData() => this.inner.FarmhandData();

        public void AskHost() => this.inner.AskHost();

        public void SendHostState(long playerId, HostState state) => this.inner.SendHostState(playerId, state);

        public SellCandidate? Held() => this.inner.Held();

        public bool TryTakeHeld(SellCandidate expected)
        {
            var before = this.inner.CountOf(expected.NativeItemId);
            var taken = this.inner.TryTakeHeld(expected);
            if (taken)
            {
                this.checker.Boxed(expected, before, this.inner.CountOf(expected.NativeItemId));
            }
            return taken;
        }

        public SellCandidate? At(int slot) => this.inner.At(slot);

        public bool TryTake(int slot, SellCandidate expected)
        {
            var before = this.inner.CountOf(expected.NativeItemId);
            var taken = this.inner.TryTake(slot, expected);
            if (taken)
            {
                this.checker.Boxed(expected, before, this.inner.CountOf(expected.NativeItemId));
            }
            return taken;
        }

        public int Give(string nativeItemId, int quantity)
        {
            var before = this.inner.CountOf(nativeItemId);
            var added = this.inner.Give(nativeItemId, quantity);
            this.checker.Gave(added, this.inner.CountOf(nativeItemId) - before);
            return added;
        }

        public int CountOf(string nativeItemId) => this.inner.CountOf(nativeItemId);

        public void WriteSaveData(AdapterSaveData data)
        {
            this.inner.WriteSaveData(data);
            this.checker.Wrote(data);
        }

        public void WriteSettings(VaultSettings settings) => this.inner.WriteSettings(settings);

        public void ShowLinkCode(string code) => this.inner.ShowLinkCode(code);

        public void Tell(string message) => this.inner.Tell(message);
    }

    private sealed class WatchedVault : IVaultClient
    {
        private readonly HandRunChecker checker;
        private readonly IVaultClient inner;

        public WatchedVault(HandRunChecker checker, IVaultClient inner)
        {
            this.checker = checker;
            this.inner = inner;
        }

        public bool SupportsRequestKeys => this.inner.SupportsRequestKeys;

        public Task<VaultResult<LinkCode>> LinkStart(LinkSubject subject, CancellationToken cancel = default) =>
            this.inner.LinkStart(subject, cancel);

        public async Task<VaultResult<LinkGrant>> LinkPoll(string code, CancellationToken cancel = default)
        {
            var result = await this.inner.LinkPoll(code, cancel).ConfigureAwait(false);
            if (result.Outcome == VaultOutcome.Ok)
            {
                this.checker.Passed("link", "the vault linked this game");
            }
            return result;
        }

        public Task<VaultResult<IReadOnlyList<ShopListing>>> GetShop(CancellationToken cancel = default) => this.inner.GetShop(cancel);

        public Task<VaultResult<ModAnswer>> GetMods(CancellationToken cancel = default) => this.inner.GetMods(cancel);

        public Task<VaultResult<IReadOnlyList<VaultItem>>> GetItems(CancellationToken cancel = default) => this.inner.GetItems(cancel);

        public Task<VaultResult<Wallet>> GetWallet(CancellationToken cancel = default) => this.inner.GetWallet(cancel);

        public async Task<VaultResult<Wallet>> SellDirect(string nativeItemId, long quantity, string key, CancellationToken cancel = default)
        {
            var result = await this.inner.SellDirect(nativeItemId, quantity, key, cancel).ConfigureAwait(false);
            this.checker.Selling(key, result.Outcome, result.Message);
            return result;
        }

        public async Task<VaultResult<Wallet>> Buy(string subcategory, long quantity, string key, CancellationToken cancel = default)
        {
            var result = await this.inner.Buy(subcategory, quantity, key, cancel).ConfigureAwait(false);
            if (result.Outcome == VaultOutcome.Ok)
            {
                this.checker.Passed("buy", $"bought {quantity} x {subcategory}");
            }
            return result;
        }

        public Task<VaultResult<VaultSession>> CreateSession(IReadOnlyList<string> itemIds, CancellationToken cancel = default) =>
            this.inner.CreateSession(itemIds, cancel);

        public Task<VaultResult<VaultSession>> GetSession(string sessionId, CancellationToken cancel = default) =>
            this.inner.GetSession(sessionId, cancel);

        public Task<VaultResult<VaultSession>> GetActiveSession(CancellationToken cancel = default) => this.inner.GetActiveSession(cancel);

        public async Task<VaultResult<VaultAck>> Claim(string sessionId, string claimId, CancellationToken cancel = default)
        {
            var result = await this.inner.Claim(sessionId, claimId, cancel).ConfigureAwait(false);
            if (result.Outcome == VaultOutcome.Ok)
            {
                this.checker.Claimed(sessionId);
            }
            return result;
        }

        public async Task<VaultResult<VaultAck>> Heartbeat(string sessionId, string claimId, IReadOnlyList<LiveItem> items, CancellationToken cancel = default)
        {
            var result = await this.inner.Heartbeat(sessionId, claimId, items, cancel).ConfigureAwait(false);
            this.checker.Beat(sessionId, result.Outcome);
            return result;
        }

        public async Task<VaultResult<VaultAck>> Reconcile(string sessionId, string claimId, IReadOnlyList<LiveItem> items, CancellationToken cancel = default)
        {
            var result = await this.inner.Reconcile(sessionId, claimId, items, cancel).ConfigureAwait(false);
            this.checker.Reconciled(sessionId, items.Count, result.Outcome);
            return result;
        }
    }
}
