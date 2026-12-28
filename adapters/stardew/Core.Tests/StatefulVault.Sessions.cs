namespace MmoCpg.Stardew.Core.Tests;

internal sealed partial class StatefulVault
{
    private readonly Dictionary<string, Item> items = new();
    private readonly Dictionary<string, Session> sessions = new();
    private int ids;

    public DateTimeOffset Now { get; set; } = new(2026, 12, 28, 12, 0, 0, TimeSpan.Zero);

    public sealed class Item
    {
        public required string Id { get; init; }
        public required string Subcategory { get; init; }
        public required string NativeId { get; init; }
        public long Quantity { get; set; }
        public string State { get; set; } = "Stored";
    }

    public sealed class Session
    {
        public required string Id { get; init; }
        public required List<string> ItemIds { get; init; }
        public required DateTimeOffset Started { get; init; }
        public string Status { get; set; } = "Active";
        public string? ClaimId { get; set; }
        public DateTimeOffset? Heartbeat { get; set; }
    }

    public IReadOnlyCollection<Session> Sessions => this.sessions.Values;

    public Item AddItem(string nativeId, long quantity)
    {
        var listing = this.Shop.Find(l => l.NativeItemId == nativeId)!;
        var item = new Item { Id = $"item-{++this.ids}", Subcategory = listing.Subcategory, NativeId = nativeId, Quantity = quantity };
        this.items.Add(item.Id, item);
        return item;
    }

    public Item Stored(string id) => this.items[id];

    /// <summary>Units of an item the vault still holds, in any state.</summary>
    public long Held(string nativeId) =>
        this.items.Values.Where(i => i.NativeId == nativeId && i.State != "Consumed").Sum(i => i.Quantity);

    public Task<VaultResult<IReadOnlyList<VaultItem>>> GetItems(CancellationToken cancel = default) =>
        this.Run("GetItems", () => Ok<IReadOnlyList<VaultItem>>(
            this.Swept().items.Values.Where(i => i.State != "Consumed").Select(View).ToList()));

    public Task<VaultResult<Wallet>> Buy(string subcategory, long quantity, string key, CancellationToken cancel = default) =>
        this.Run("Buy", () => this.Keyed(key, $"buy {subcategory} {quantity}", () =>
        {
            var listing = this.Shop.Find(l => l.Subcategory == subcategory);
            if (listing is null || quantity < 1 || listing.BuyPrice * quantity > this.Coins)
            {
                return Refused<Wallet>("item not buyable");
            }
            this.Coins -= listing.BuyPrice * quantity;
            var stack = this.items.Values.FirstOrDefault(i => i.Subcategory == subcategory && i.State == "Stored");
            if (stack is null)
            {
                this.AddItem(listing.NativeItemId!, quantity);
            }
            else
            {
                stack.Quantity += quantity;
            }
            return Ok(new Wallet(this.Coins));
        }));

    public Task<VaultResult<VaultSession>> CreateSession(IReadOnlyList<string> itemIds, CancellationToken cancel = default) =>
        this.Run("CreateSession", () =>
        {
            if (this.Swept().Active() is { } open)
            {
                return new VaultResult<VaultSession>(VaultOutcome.Conflict, new VaultSession(open.Id, "stardew", "Active", null));
            }
            if (itemIds.Count == 0 || itemIds.Any(id => !this.items.TryGetValue(id, out var i) || i.State != "Stored"))
            {
                return Refused<VaultSession>("one or more items are not eligible");
            }
            var session = new Session { Id = $"session-{++this.ids}", ItemIds = itemIds.ToList(), Started = this.Now };
            this.sessions.Add(session.Id, session);
            foreach (var id in itemIds)
            {
                this.items[id].State = "CheckedOut";
            }
            return Ok(new VaultSession(session.Id, "stardew", "Active", null));
        });

    public Task<VaultResult<VaultSession>> GetActiveSession(CancellationToken cancel = default) =>
        this.Run("GetActiveSession", () => this.Swept().Active() is { } open
            ? Ok(new VaultSession(open.Id, "stardew", "Active", null))
            : NotFound<VaultSession>());

    public Task<VaultResult<VaultSession>> GetSession(string sessionId, CancellationToken cancel = default) =>
        this.Run("GetSession", () => this.Swept().sessions.TryGetValue(sessionId, out var session)
            ? Ok(new VaultSession(session.Id, "stardew", session.Status, session.ItemIds
                .Select(id => this.items[id])
                .Select(i => new SessionItem(View(i), i.NativeId))
                .ToList()))
            : NotFound<VaultSession>());

    public Task<VaultResult<VaultAck>> Claim(string sessionId, string claimId, CancellationToken cancel = default) =>
        this.Run("Claim", () =>
        {
            if (!this.Swept().sessions.TryGetValue(sessionId, out var session) || session.Status != "Active")
            {
                return NotFound<VaultAck>();
            }
            if (session.ClaimId is not null && session.ClaimId != claimId)
            {
                return Conflict<VaultAck>();
            }
            session.ClaimId = claimId;
            return Ok(new VaultAck());
        });

    public Task<VaultResult<VaultAck>> Heartbeat(string sessionId, string claimId, IReadOnlyList<LiveItem> live, CancellationToken cancel = default) =>
        this.Run("Heartbeat", () =>
        {
            if (!this.Swept().sessions.TryGetValue(sessionId, out var session) || session.Status != "Active")
            {
                return NotFound<VaultAck>();
            }
            if (session.ClaimId is not null && session.ClaimId != claimId)
            {
                return Conflict<VaultAck>();
            }
            session.Heartbeat = this.Now;
            return Ok(new VaultAck());
        });

    public Task<VaultResult<VaultAck>> Reconcile(string sessionId, string claimId, IReadOnlyList<LiveItem> live, CancellationToken cancel = default) =>
        this.Run(live.Count == 0 ? "ReconcileAll" : "Reconcile", () =>
        {
            if (!this.Swept().sessions.TryGetValue(sessionId, out var session))
            {
                return NotFound<VaultAck>();
            }
            if (session.Status == "Reconciled")
            {
                return Ok(new VaultAck());
            }
            if (session.ClaimId is not null && session.ClaimId != claimId)
            {
                return Conflict<VaultAck>();
            }
            var open = session.Status == "Active" ? "CheckedOut" : "Locked";
            var settling = session.ItemIds.Select(id => this.items[id]).Where(i => i.State == open).ToList();
            if (session.Status == "Abandoned" && (session.ClaimId is null || settling.Count == 0))
            {
                return Conflict<VaultAck>();
            }
            foreach (var item in settling)
            {
                if (live.FirstOrDefault(l => l.ItemId == item.Id)?.Quantity is { } left)
                {
                    item.Quantity = Math.Clamp(left, 0, item.Quantity);
                }
                item.State = item.Quantity > 0 ? "Stored" : "Consumed";
            }
            session.Status = "Reconciled";
            return Ok(new VaultAck());
        });

    private static VaultItem View(Item i) => new(i.Id, "Material", i.Subcategory, i.Quantity, "stardew", i.State);

    private Session? Active() => this.sessions.Values.FirstOrDefault(s => s.Status == "Active");

    /// <summary>The vault's sweep: silent sessions are abandoned.</summary>
    private StatefulVault Swept()
    {
        foreach (var session in this.sessions.Values.Where(s => s.Status == "Active"))
        {
            var silent = session.Heartbeat is { } heard
                ? this.Now - heard > TimeSpan.FromMinutes(5)
                : this.Now - session.Started > TimeSpan.FromHours(1);
            if (!silent)
            {
                continue;
            }
            session.Status = "Abandoned";
            foreach (var item in session.ItemIds.Select(id => this.items[id]).Where(i => i.State == "CheckedOut"))
            {
                item.State = session.Heartbeat is null ? "Stored" : "Locked";
            }
        }
        return this;
    }

    private static VaultResult<T> NotFound<T>()
        where T : class => new(VaultOutcome.NotFound, null);

    private static VaultResult<T> Conflict<T>()
        where T : class => new(VaultOutcome.Conflict, null);
}
