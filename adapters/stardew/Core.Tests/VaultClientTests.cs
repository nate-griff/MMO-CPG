using System.Net;
using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

public class VaultClientTests
{
    private const string Key = "0123456789abcdef0123456789abcdef";

    private readonly FakeVault vault = new();
    private readonly VaultSettings settings = new() { BaseUrl = "https://vault.example" };
    private readonly VaultClient client;

    public VaultClientTests()
    {
        this.settings.Link(new LinkGrant("secret", "player-1", "https://vault.example"));
        this.client = new VaultClient(this.settings, this.vault);
    }

    [Theory]
    [InlineData(200, VaultOutcome.Ok)]
    [InlineData(202, VaultOutcome.Pending)]
    [InlineData(400, VaultOutcome.Refused)]
    [InlineData(404, VaultOutcome.NotFound)]
    [InlineData(410, VaultOutcome.NotFound)]
    [InlineData(409, VaultOutcome.Conflict)]
    [InlineData(401, VaultOutcome.Unauthorized)]
    [InlineData(403, VaultOutcome.Unauthorized)]
    [InlineData(302, VaultOutcome.NoAnswer)]
    [InlineData(429, VaultOutcome.NoAnswer)]
    [InlineData(500, VaultOutcome.NoAnswer)]
    public async Task MapsEachStatus(int status, VaultOutcome outcome)
    {
        this.vault.Status = (HttpStatusCode)status;
        this.vault.Body = "{\"balance\":12}";

        var result = await this.client.SellDirect("(O)24", 3, Key);

        Assert.Equal(outcome, result.Outcome);
        Assert.Equal(outcome == VaultOutcome.Ok ? new Wallet(12) : null, result.Value);
    }

    [Theory]
    [InlineData(200)]
    [InlineData(400)]
    [InlineData(404)]
    [InlineData(409)]
    public async Task AnAnswerThatIsNotTheVaultsIsNoAnswer(int status)
    {
        this.vault.IsVault = false;
        this.vault.Status = (HttpStatusCode)status;
        this.vault.Body = "{\"balance\":12}";

        Assert.Equal(VaultOutcome.NoAnswer, (await this.client.SellDirect("(O)24", 3, Key)).Outcome);
    }

    [Theory]
    [InlineData(400)]
    [InlineData(404)]
    public async Task OnlyTheStartOfALongRefusalIsKept(int status)
    {
        this.vault.Status = (HttpStatusCode)status;
        this.vault.Body = new string('x', 5000);

        var result = await this.client.SellDirect("(O)24", 3, Key);

        Assert.Equal(new string('x', 200), result.Message);
    }

    [Fact]
    public async Task ANetworkFailureIsNoAnswer()
    {
        this.vault.Failure = new HttpRequestException("refused");

        Assert.Equal(VaultOutcome.NoAnswer, (await this.client.GetWallet()).Outcome);
    }

    [Fact]
    public async Task AnAnswerMissingItsBalanceIsNoAnswer()
    {
        Assert.Equal(VaultOutcome.NoAnswer, (await this.client.GetWallet()).Outcome);
    }

    [Theory]
    [InlineData(true, "text/html", "<!doctype html><title>Vault</title>")]
    [InlineData(false, "text/html", "<!doctype html><title>Sign in</title>")]
    [InlineData(true, "application/json", "{\"claimed\":false}")]
    [InlineData(true, "application/json", "{}")]
    public async Task ClaimNeedsAnExplicitYes(bool isVault, string contentType, string body)
    {
        this.vault.IsVault = isVault;
        this.vault.ContentType = contentType;
        this.vault.Body = body;

        Assert.NotEqual(VaultOutcome.Ok, (await this.client.Claim("session-1", "claim-1")).Outcome);
    }

    [Fact]
    public async Task ClaimSucceedsOnClaimedTrue()
    {
        this.vault.Body = "{\"claimed\":true}";

        Assert.Equal(VaultOutcome.Ok, (await this.client.Claim("session-1", "claim-1")).Outcome);
        Assert.Equal("https://vault.example/api/sessions/session-1/claim", this.vault.Requests.Single().Url);
    }

    [Fact]
    public async Task ARetrySendsTheSameKeyAndBytes()
    {
        this.vault.Status = HttpStatusCode.InternalServerError;
        await this.client.SellDirect("(O)24", 3, Key);
        await this.client.SellDirect("(O)24", 3, Key);

        var (first, second) = (this.vault.Requests[0], this.vault.Requests[1]);
        Assert.Equal(Key, first.Key);
        Assert.Equal(first.Key, second.Key);
        Assert.Equal(first.Body, second.Body);
        Assert.Equal("{\"nativeItemId\":\"(O)24\",\"quantity\":3}", first.Text);
    }

    [Fact]
    public async Task AMalformedKeyIsNeverSent()
    {
        await Assert.ThrowsAsync<ArgumentException>(() => this.client.Buy("Potato", 1, "short"));
        Assert.Empty(this.vault.Requests);
    }

    [Fact]
    public async Task OnlyAModMarkedUnblockedCountsAsUnblocked()
    {
        this.vault.Body = "[{\"id\":\"a\",\"blocked\":false},{\"id\":\"b\",\"blocked\":true},{\"id\":\"c\"}]";

        var answer = (await this.client.GetMods()).Value!;

        Assert.Equal(new[] { "a" }, answer.Unblocked);
        Assert.Equal(this.settings.BaseUrl, answer.BaseUrl);
        var sent = Assert.Single(this.vault.Requests);
        Assert.EndsWith("/api/mods/stardew", sent.Url);
        Assert.Null(sent.Authorization);
    }

    [Fact]
    public async Task RequestKeySupportFollowsTheVault()
    {
        this.vault.Body = "[]";
        Assert.False(this.client.SupportsRequestKeys);

        await this.client.GetShop();
        Assert.True(this.client.SupportsRequestKeys);

        this.settings.BaseUrl = "https://other.example";
        Assert.False(this.client.SupportsRequestKeys);

        this.vault.IsVault = false;
        await this.client.GetShop();
        Assert.False(this.client.SupportsRequestKeys);
    }

    [Fact]
    public async Task AChangedAddressDropsTheTokenForGood()
    {
        this.vault.Body = "{\"balance\":1}";
        await this.client.GetWallet();
        this.settings.BaseUrl = "https://other.example";
        await this.client.GetWallet();
        this.settings.BaseUrl = "https://vault.example";
        await this.client.GetWallet();

        Assert.Equal(new[] { "Bearer secret", null, null }, this.vault.Requests.Select(r => r.Authorization));
        Assert.Null(this.settings.Token);
        Assert.Null(this.settings.Identity);
    }

    [Fact]
    public void TheSameAddressWrittenDifferentlyKeepsTheToken()
    {
        this.settings.BaseUrl = "HTTPS://Vault.Example:443/";
        this.settings.DropStaleToken();

        Assert.Equal("secret", this.settings.Token);
    }

    [Theory]
    [InlineData("http://vault.example", true)]
    [InlineData("http://192.168.1.10:8080", true)]
    [InlineData("http://localhost:8080", false)]
    [InlineData("http://127.0.0.1:8080", false)]
    [InlineData("http://[::1]:8080", false)]
    [InlineData("https://vault.example", false)]
    public void WarnsOnlyForUnencryptedRemoteAddresses(string url, bool warns)
    {
        Assert.Equal(warns, new VaultSettings { BaseUrl = url }.SendsUnencrypted);
    }

    [Fact]
    public void AnotherVaultOrAccountDoesNotMatch()
    {
        var made = new VaultIdentity("https://vault.example", "player-1");

        Assert.True(made.Matches(this.settings.Identity));
        Assert.False(made.Matches(new VaultIdentity("https://vault.example", "player-2")));
        Assert.False(made.Matches(new VaultIdentity("https://other.example", "player-1")));
        Assert.False(made.Matches(null));
    }

    [Fact]
    public async Task LinkingNamesTheGameAndTheFarmerAndRecordsTheAddress()
    {
        this.vault.Body = "{\"code\":\"abc\",\"expiresAt\":\"2026-12-28T00:00:00Z\"}";
        await this.client.LinkStart(new LinkSubject("-42", "Robin"));
        this.vault.Body = "{\"token\":\"new\",\"playerId\":\"player-2\"}";
        var poll = await this.client.LinkPoll("abc");

        Assert.Equal("{\"gameId\":\"stardew\",\"subjectId\":\"-42\",\"subjectName\":\"Robin\"}", this.vault.Requests[0].Text);
        Assert.Null(this.vault.Requests[0].Authorization);
        Assert.Equal(new LinkGrant("new", "player-2", "https://vault.example"), poll.Value);
    }

    [Fact]
    public async Task ASecondCheckoutNamesTheOpenSession()
    {
        this.vault.Status = HttpStatusCode.Conflict;
        this.vault.Body = "{\"error\":\"active session already exists\",\"id\":\"session-9\"}";

        var result = await this.client.CreateSession(new[] { "item-1" });

        Assert.Equal(VaultOutcome.Conflict, result.Outcome);
        Assert.Equal("session-9", result.Value?.Id);
    }

    [Fact]
    public async Task ACloseSendsZeroButLeavesOutWhatIsUnset()
    {
        this.vault.Body = "";

        var result = await this.client.Reconcile("session-1", "claim-1", new[] { new LiveItem("a", 0), new LiveItem("b") });

        Assert.Equal(VaultOutcome.Ok, result.Outcome);
        Assert.Equal(
            "{\"claimId\":\"claim-1\",\"items\":[{\"itemId\":\"a\",\"quantity\":0},{\"itemId\":\"b\"}]}",
            this.vault.Requests.Single().Text);
    }

    [Fact]
    public async Task TheOpenCheckoutIsAskedForThisGame()
    {
        this.vault.Body = "{\"id\":\"session-2\",\"gameId\":\"stardew\",\"status\":\"Active\"}";

        var result = await this.client.GetActiveSession();

        Assert.Equal("session-2", result.Value?.Id);
        Assert.Equal("https://vault.example/api/players/me/sessions/active?gameId=stardew", this.vault.Requests.Single().Url);
    }
}
