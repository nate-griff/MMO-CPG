namespace MmoCpg.Stardew.Core.Tests;

/// <summary>How a call to <see cref="StatefulVault"/> goes wrong.</summary>
public enum Fault
{
    None,
    /// <summary>The request never arrives.</summary>
    Offline,
    /// <summary>The vault acts, and the answer is lost.</summary>
    LoseAnswer,
}

/// <summary>
/// A vault that keeps state, so that tests can lose a request or its answer and
/// see what the vault really holds. It follows the real vault's rules for the
/// calls the adapter makes; the contract tests check those against the real one.
/// </summary>
internal sealed partial class StatefulVault : IVaultClient
{
    private readonly Dictionary<string, (string Request, long Balance)> keys = new();

    public List<ShopListing> Shop { get; } = new()
    {
        new("Material", "Parsnip", 2, 6, "(O)24"),
        new("Material", "Potato", 2, 6, "(O)192"),
    };

    public long Coins { get; set; }

    /// <summary>Units the vault has paid for, by native id.</summary>
    public Dictionary<string, long> Sold { get; } = new();

    /// <summary>Request keys the vault has acted on.</summary>
    public IEnumerable<string> UsedKeys => this.keys.Keys;

    /// <summary>Set to make the next calls fail, by method name.</summary>
    public Func<string, Fault> Faults { get; set; } = _ => Fault.None;

    /// <summary>False for a vault too old to send X-Request-Keys.</summary>
    public bool KeysSupported { get; set; } = true;

    /// <summary>Runs as each call arrives, to change things mid-flight.</summary>
    public Action<string>? OnCall { get; set; }

    /// <summary>Names of the calls that reached the vault or tried to.</summary>
    public List<string> Calls { get; } = new();

    public bool SupportsRequestKeys { get; private set; }

    /// <summary>Who the last link was for.</summary>
    public LinkSubject? LinkedAs { get; private set; }

    public Task<VaultResult<LinkCode>> LinkStart(LinkSubject subject, CancellationToken cancel = default) =>
        this.Run("LinkStart", () =>
        {
            this.LinkedAs = subject;
            return Ok(new LinkCode("CODE", DateTimeOffset.UtcNow.AddMinutes(10).ToString("O")));
        });

    public Task<VaultResult<LinkGrant>> LinkPoll(string code, CancellationToken cancel = default) =>
        this.Run("LinkPoll", () => Ok(new LinkGrant("token", "player-1", "https://vault.example")));

    public Task<VaultResult<IReadOnlyList<ShopListing>>> GetShop(CancellationToken cancel = default) =>
        this.Run("GetShop", () => Ok<IReadOnlyList<ShopListing>>(this.Shop.ToList()));

    /// <summary>Listed mods this vault's administrator has unblocked.</summary>
    public List<string> Unblocked { get; } = new();

    public string BaseUrl { get; set; } = "https://vault.example";

    public Task<VaultResult<ModAnswer>> GetMods(CancellationToken cancel = default) =>
        this.Run("GetMods", () => Ok(new ModAnswer(this.BaseUrl, this.Unblocked.ToList())));

    public Task<VaultResult<Wallet>> GetWallet(CancellationToken cancel = default) =>
        this.Run("GetWallet", () => Ok(new Wallet(this.Coins)));

    public Task<VaultResult<Wallet>> SellDirect(string nativeItemId, long quantity, string key, CancellationToken cancel = default) =>
        this.Run("SellDirect", () => this.Keyed(key, $"sell {nativeItemId} {quantity}", () =>
        {
            var listing = this.Shop.Find(l => l.NativeItemId == nativeItemId && l.SellPrice > 0);
            if (listing is null || quantity < 1)
            {
                return Refused<Wallet>("item not sellable");
            }
            this.Coins += listing.SellPrice * quantity;
            this.Sold[nativeItemId] = this.Sold.GetValueOrDefault(nativeItemId) + quantity;
            return Ok(new Wallet(this.Coins));
        }));

    private VaultResult<Wallet> Keyed(string key, string request, Func<VaultResult<Wallet>> act)
    {
        if (this.keys.TryGetValue(key, out var done))
        {
            return done.Request == request
                ? Ok(new Wallet(done.Balance))
                : new VaultResult<Wallet>(VaultOutcome.Conflict, null);
        }
        var result = act();
        if (result.Outcome == VaultOutcome.Ok)
        {
            this.keys[key] = (request, result.Value!.Balance);
        }
        return result;
    }

    /// <summary>Calls of this name made while it is set answer only when released.</summary>
    public string? HoldCalls { get; set; }

    /// <summary>Releases one held call each, which then answers from the vault as it is at that moment.</summary>
    public List<Action> HeldCalls { get; } = new();

    private Task<VaultResult<T>> Run<T>(string name, Func<VaultResult<T>> act)
        where T : class
    {
        if (name != this.HoldCalls)
        {
            return Task.FromResult(this.Answer(name, act));
        }
        var held = new TaskCompletionSource<VaultResult<T>>();
        this.HeldCalls.Add(() => held.SetResult(this.Answer(name, act)));
        return held.Task;
    }

    private VaultResult<T> Answer<T>(string name, Func<VaultResult<T>> act)
        where T : class
    {
        this.Calls.Add(name);
        this.OnCall?.Invoke(name);
        var fault = this.Faults(name);
        var result = fault == Fault.Offline ? null : act();
        if (result is null || fault == Fault.LoseAnswer)
        {
            return new VaultResult<T>(VaultOutcome.NoAnswer, null);
        }
        this.SupportsRequestKeys = this.KeysSupported;
        return result;
    }

    private static VaultResult<T> Ok<T>(T value)
        where T : class => new(VaultOutcome.Ok, value);

    private static VaultResult<T> Refused<T>(string why)
        where T : class => new(VaultOutcome.Refused, null, why);
}
