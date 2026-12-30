using System.Net;
using System.Net.Http.Headers;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace MmoCpg.Stardew.Core;

/// <summary><see cref="IVaultClient"/> over HTTP.</summary>
public sealed class VaultClient : IVaultClient, IDisposable
{
    private const string GameId = "stardew";
    private const string RequestKeyHeader = "Idempotency-Key";
    private const string RequestKeysHeader = "X-Request-Keys";
    private const int MaxShownMessage = 200;

    private static readonly JsonSerializerOptions Json = new() { PropertyNamingPolicy = JsonNamingPolicy.CamelCase };
    private static readonly Regex ValidKey = new("^[A-Za-z0-9-]{16,64}$", RegexOptions.CultureInvariant);

    private readonly VaultSettings settings;
    private readonly HttpClient http;
    private volatile string? keyedBaseUrl;

    public VaultClient(VaultSettings settings, HttpMessageHandler? handler = null)
    {
        this.settings = settings;
        this.http = new HttpClient(handler ?? new SocketsHttpHandler
        {
            ConnectTimeout = TimeSpan.FromSeconds(3),
            // A redirect is a wrong address, not something to follow with a token.
            AllowAutoRedirect = false,
            UseCookies = false,
        })
        {
            Timeout = TimeSpan.FromSeconds(10),
            MaxResponseContentBufferSize = 4 * 1024 * 1024,
        };
    }

    public bool SupportsRequestKeys => VaultAddress.Same(this.keyedBaseUrl, this.settings.BaseUrl);

    public void Dispose() => this.http.Dispose();

    public Task<VaultResult<LinkCode>> LinkStart(LinkSubject subject, CancellationToken cancel = default) =>
        this.Send(HttpMethod.Post, "/api/adapter/link/start",
            new { gameId = GameId, subjectId = subject.Id, subjectName = subject.Name }, false, null, (text, _) =>
            Read<LinkCode>(text) is { Code: not null, ExpiresAt: not null } link ? link : null, cancel);

    public Task<VaultResult<LinkGrant>> LinkPoll(string code, CancellationToken cancel = default) =>
        this.Send(HttpMethod.Post, "/api/adapter/link/poll", new { code }, false, null, (text, baseUrl) =>
            Read<TokenAnswer>(text) is { Token: not null, PlayerId: not null } answer
                ? new LinkGrant(answer.Token, answer.PlayerId, baseUrl)
                : null, cancel);

    public Task<VaultResult<IReadOnlyList<ShopListing>>> GetShop(CancellationToken cancel = default) =>
        this.Send(HttpMethod.Get, "/api/shop/" + GameId, null, true, null, (text, _) =>
            Read<List<ShopListing>>(text) is { } list && list.All(l => l is { Category: not null, Subcategory: not null })
                ? (IReadOnlyList<ShopListing>)list
                : null, cancel);

    public Task<VaultResult<ModAnswer>> GetMods(CancellationToken cancel = default) =>
        this.Send(HttpMethod.Get, "/api/mods/" + GameId, null, false, null, (text, baseUrl) =>
            Read<List<ModSetting>>(text) is { } list && list.All(m => m is { Id: not null })
                ? new ModAnswer(baseUrl, list.Where(m => m.Blocked == false).Select(m => m.Id!).ToList())
                : null, cancel);

    public Task<VaultResult<IReadOnlyList<VaultItem>>> GetItems(CancellationToken cancel = default) =>
        this.Send(HttpMethod.Get, "/api/players/me/items?gameId=stardew", null, true, null, (text, _) =>
            Read<List<VaultItem>>(text) is { } list && list.All(Complete)
                ? (IReadOnlyList<VaultItem>)list
                : null, cancel);

    public Task<VaultResult<Wallet>> GetWallet(CancellationToken cancel = default) =>
        this.Send(HttpMethod.Get, "/api/players/me/wallet", null, true, null, ReadWallet, cancel);

    public Task<VaultResult<Wallet>> SellDirect(string nativeItemId, long quantity, string key, CancellationToken cancel = default) =>
        this.Send(HttpMethod.Post, $"/api/shop/{GameId}/sell-direct", new { nativeItemId, quantity }, true, Checked(key), ReadWallet, cancel);

    public Task<VaultResult<Wallet>> Buy(string subcategory, long quantity, string key, CancellationToken cancel = default) =>
        this.Send(HttpMethod.Post, $"/api/shop/{GameId}/buy", new { subcategory, quantity }, true, Checked(key), ReadWallet, cancel);

    public async Task<VaultResult<VaultSession>> CreateSession(IReadOnlyList<string> itemIds, CancellationToken cancel = default)
    {
        var result = await this.Send(HttpMethod.Post, "/api/sessions", new { gameId = GameId, itemIds }, true, null, ReadSession, cancel)
            .ConfigureAwait(false);
        if (result.Outcome == VaultOutcome.Conflict && Read<SessionRef>(result.Message) is { Id: not null } open)
        {
            return result with { Value = new VaultSession(open.Id, GameId, "Active", null) };
        }
        return result;
    }

    public Task<VaultResult<VaultSession>> GetSession(string sessionId, CancellationToken cancel = default) =>
        this.Send(HttpMethod.Get, SessionPath(sessionId), null, true, null, ReadSession, cancel);

    public Task<VaultResult<VaultSession>> GetActiveSession(CancellationToken cancel = default) =>
        this.Send(HttpMethod.Get, "/api/players/me/sessions/active?gameId=" + GameId, null, true, null, ReadSession, cancel);

    public Task<VaultResult<VaultAck>> Claim(string sessionId, string claimId, CancellationToken cancel = default) =>
        this.Send(HttpMethod.Post, SessionPath(sessionId) + "/claim", new { claimId }, true, null, (text, _) =>
            Read<ClaimAnswer>(text) is { Claimed: true } ? new VaultAck() : null, cancel);

    public Task<VaultResult<VaultAck>> Heartbeat(string sessionId, string claimId, IReadOnlyList<LiveItem> items, CancellationToken cancel = default) =>
        this.Send(HttpMethod.Post, SessionPath(sessionId) + "/heartbeat", new { claimId, items }, true, null, ReadAck, cancel);

    public Task<VaultResult<VaultAck>> Reconcile(string sessionId, string claimId, IReadOnlyList<LiveItem> items, CancellationToken cancel = default) =>
        this.Send(HttpMethod.Post, SessionPath(sessionId) + "/reconcile", new { claimId, items }, true, null, ReadAck, cancel);

    private async Task<VaultResult<T>> Send<T>(
        HttpMethod method,
        string path,
        object? body,
        bool signedIn,
        string? key,
        Func<string, string, T?> read,
        CancellationToken cancel)
        where T : class
    {
        // Read the address once, so that a change during the call cannot pair
        // one vault's token with another's URL.
        var baseUrl = this.settings.BaseUrl.Trim().TrimEnd('/');
        this.settings.DropStaleToken();
        var token = VaultAddress.Same(baseUrl, this.settings.TokenBaseUrl) ? this.settings.Token : null;

        HttpStatusCode status;
        string text;
        bool fromVault;
        bool isWebPage;
        try
        {
            using var request = new HttpRequestMessage(method, baseUrl + path)
            {
                Version = HttpVersion.Version20,
                VersionPolicy = HttpVersionPolicy.RequestVersionOrLower,
            };
            if (signedIn && token is not null)
            {
                request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            }
            if (key is not null)
            {
                request.Headers.Add(RequestKeyHeader, key);
            }
            if (body is not null)
            {
                request.Content = new ByteArrayContent(JsonSerializer.SerializeToUtf8Bytes(body, body.GetType(), Json));
                request.Content.Headers.ContentType = new MediaTypeHeaderValue("application/json");
            }
            using var response = await this.http.SendAsync(request, cancel).ConfigureAwait(false);
            status = response.StatusCode;
            text = await response.Content.ReadAsStringAsync(cancel).ConfigureAwait(false);
            fromVault = response.Headers.Contains(RequestKeysHeader);
            isWebPage = response.Content.Headers.ContentType?.MediaType == "text/html"
                || text.TrimStart().StartsWith('<');
        }
        catch (Exception e) when (e is HttpRequestException or IOException or InvalidOperationException
            or UriFormatException or NotSupportedException or FormatException
            || (e is OperationCanceledException && !cancel.IsCancellationRequested))
        {
            return new VaultResult<T>(VaultOutcome.NoAnswer, null);
        }

        if (fromVault)
        {
            this.keyedBaseUrl = baseUrl;
        }
        else if ((int)status is >= 200 and < 300)
        {
            this.keyedBaseUrl = null;
        }
        if (status is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden)
        {
            return new VaultResult<T>(VaultOutcome.Unauthorized, null);
        }
        // A sign-in page or a proxy can answer in the vault's place. Only the
        // vault's own word counts for a change or a refusal.
        if (!fromVault && (method != HttpMethod.Get || (int)status >= 400))
        {
            return new VaultResult<T>(VaultOutcome.NoAnswer, null);
        }
        var message = text.Trim();
        // A refusal is shown to the player, so only the start of a long one is kept.
        var shown = message.Length > MaxShownMessage ? message[..MaxShownMessage] : message;
        return status switch
        {
            HttpStatusCode.OK when !isWebPage && read(text, baseUrl) is { } value => new VaultResult<T>(VaultOutcome.Ok, value),
            HttpStatusCode.Accepted => new VaultResult<T>(VaultOutcome.Pending, null),
            HttpStatusCode.BadRequest => new VaultResult<T>(VaultOutcome.Refused, null, shown),
            HttpStatusCode.NotFound or HttpStatusCode.Gone => new VaultResult<T>(VaultOutcome.NotFound, null, shown),
            HttpStatusCode.Conflict => new VaultResult<T>(VaultOutcome.Conflict, null, message),
            _ => new VaultResult<T>(VaultOutcome.NoAnswer, null),
        };
    }

    private static string Checked(string key) =>
        ValidKey.IsMatch(key) ? key : throw new ArgumentException("A request key is 16 to 64 letters, digits or hyphens.", nameof(key));

    private static string SessionPath(string sessionId) => "/api/sessions/" + Uri.EscapeDataString(sessionId);

    private static T? Read<T>(string? text)
        where T : class
    {
        try
        {
            return text is null ? null : JsonSerializer.Deserialize<T>(text, Json);
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private static bool Complete(VaultItem? item) =>
        item is { Id: not null, Category: not null, Subcategory: not null, OriginGame: not null, VaultState: not null };

    private static Wallet? ReadWallet(string text, string baseUrl) =>
        Read<BalanceAnswer>(text) is { Balance: { } balance } ? new Wallet(balance) : null;

    private static VaultSession? ReadSession(string text, string baseUrl) =>
        Read<VaultSession>(text) is { Id: not null, GameId: not null, Status: not null } session
            && (session.Items is null || session.Items.All(i => i is { NativeItemId: not null } && Complete(i.Item)))
            ? session
            : null;

    // Heartbeat and reconcile succeed with an empty body.
    private static VaultAck? ReadAck(string text, string baseUrl) => new();

    private record TokenAnswer(string? Token, string? PlayerId);

    private record BalanceAnswer(long? Balance);

    private record SessionRef(string? Id);

    private record ClaimAnswer(bool Claimed);
}
