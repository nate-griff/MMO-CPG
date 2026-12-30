using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

/// <summary>Skipped unless MMO_VAULT_WORKER names the vault-worker folder, as CI does.</summary>
internal sealed class VaultFactAttribute : FactAttribute
{
    public VaultFactAttribute()
    {
        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("MMO_VAULT_WORKER")))
        {
            this.Skip = "Set MMO_VAULT_WORKER to the vault-worker folder (after npm ci) to run the contract tests.";
        }
    }
}

/// <summary>
/// The adapter against a real vault, started for each test on this machine with
/// Node, with the fake game in front. Seeding and forced states use the test
/// vault's /__test/sql.
/// </summary>
public sealed class ContractTests : IAsyncLifetime
{
    private const string Parsnip = "(O)24";

    // The shipped Stardew parsnip prices (migration 00014).
    private const long SellPrice = 18;
    private const long BuyPrice = 36;
    private const string Token = "contract-test-token";

    private readonly HttpClient http = new();
    private Process? vault;
    private string url = null!;
    private VaultSettings settings = null!;
    private VaultClient client = null!;
    private FakeGame game = null!;

    public async Task InitializeAsync()
    {
        if (Environment.GetEnvironmentVariable("MMO_VAULT_WORKER") is not { Length: > 0 } folder)
        {
            return;
        }
        this.url = await this.StartVault(folder);

        await this.Sql("INSERT INTO players (id, discord_id, username) VALUES ('player-1', 'd-1', 'tester')");
        await this.Sql("INSERT INTO allowed_players (discord_id) VALUES ('d-1')");
        await this.Sql("INSERT INTO wallets (player_id, balance) VALUES ('player-1', 0)");
        await this.Sql("INSERT INTO vault_capacities (player_id, slots) VALUES ('player-1', 25)");
        var hash = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(System.Text.Encoding.UTF8.GetBytes(Token))).ToLowerInvariant();
        await this.Sql($"INSERT INTO adapter_tokens (token_hash, player_id, label, game_id) VALUES ('{hash}', 'player-1', 'contract', 'stardew')");

        this.settings = new VaultSettings { BaseUrl = url };
        this.settings.Link(new LinkGrant(Token, "player-1", url));
        this.client = new VaultClient(this.settings);
        this.game = new FakeGame(this.client, () => DateTimeOffset.UtcNow) { Settings = this.settings };
    }

    public Task DisposeAsync()
    {
        this.client?.Dispose();
        this.game?.Dispose();
        this.http.Dispose();
        this.StopVault();
        return Task.CompletedTask;
    }

    /// <summary>
    /// Starts a vault and waits until it answers. The port was free when it was
    /// picked but can be taken before the vault listens on it, so a vault that
    /// stops early is started again on another one.
    /// </summary>
    private async Task<string> StartVault(string folder)
    {
        var said = new System.Text.StringBuilder();
        for (var start = 1; ; start++)
        {
            var port = FreePort();
            var address = $"http://127.0.0.1:{port}";
            var info = new ProcessStartInfo("node")
            {
                WorkingDirectory = folder,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
            };
            info.ArgumentList.Add("test/run.mjs");
            info.ArgumentList.Add("--serve");
            info.Environment["PORT_BASE"] = port.ToString();
            // Kept, because CI shows nothing a child process prints.
            void Keep(object sender, DataReceivedEventArgs line)
            {
                lock (said)
                {
                    said.AppendLine(line.Data);
                }
            }
            this.vault = new Process { StartInfo = info };
            this.vault.OutputDataReceived += Keep;
            this.vault.ErrorDataReceived += Keep;
            this.vault.Start();
            this.vault.BeginOutputReadLine();
            this.vault.BeginErrorReadLine();

            for (var attempt = 0; attempt < 600 && !this.vault.HasExited; attempt++)
            {
                try
                {
                    (await this.http.GetAsync(address + "/healthz")).EnsureSuccessStatusCode();
                    return address;
                }
                catch (HttpRequestException)
                {
                    await Task.Delay(100);
                }
            }

            var stopped = this.vault.HasExited;
            this.StopVault();
            if (!stopped || start == 3)
            {
                lock (said)
                {
                    throw new InvalidOperationException($"The test vault did not start. It said:\n{said}");
                }
            }
        }
    }

    private void StopVault()
    {
        if (this.vault is { HasExited: false })
        {
            // Node starts the vault as a child of its own.
            this.vault.Kill(entireProcessTree: true);
            this.vault.WaitForExit();
        }
        this.vault?.Dispose();
        this.vault = null;
    }

    [VaultFact]
    public async Task SellingBuyingAndDeliveryRunAgainstARealVault()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.Adapter!.SellHeld();
        await this.game.Sleep();
        Assert.Equal(5 * SellPrice, await this.Balance());
        Assert.Empty(this.game.Adapter!.SellBox);

        await this.game.Adapter.Buy("Parsnip", 1);
        Assert.Equal((5 * SellPrice) - BuyPrice, await this.Balance());

        await this.game.Order();
        await this.game.Sleep();
        this.game.Adapter!.OpenParcels();

        Assert.Equal(1, this.game.CountOf(Parsnip));
        Assert.DoesNotContain((await this.client.GetItems()).Value!, i => i.VaultState != "Consumed");
    }

    // The vault's migrations seed the goods, and the mod holds which group each is
    // browsed under. This keeps the two together.
    [VaultFact]
    public async Task EveryShippedGoodHasAShopGroup()
    {
        var shop = (await this.client.GetShop()).Value!;

        Assert.Equal(222, shop.Count);
        Assert.Empty(shop.Where(l => l.NativeItemId is null || ShopGroups.Of(l.NativeItemId) == ShopGroups.Other).Select(l => l.Subcategory));
        Assert.Equal(ShopGroups.Names.Where(n => n != ShopGroups.Other), ShopGroups.Present(shop));
    }

    [VaultFact]
    public async Task SeedsAreSoldToThePlayerAndNeverBoughtBack()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack("(O)472", 3));

        this.game.Adapter!.SellHeld();

        Assert.Empty(this.game.Adapter.SellBox);
        Assert.Equal(3, this.game.CountOf("(O)472"));
        Assert.Equal(VaultOutcome.Refused, (await this.client.SellDirect("(O)472", 1, Guid.NewGuid().ToString("N"))).Outcome);
    }

    [VaultFact]
    public async Task AReplayedSaleIsPaidOnce()
    {
        var key = Guid.NewGuid().ToString("N");

        var first = await this.client.SellDirect(Parsnip, 3, key);
        var again = await this.client.SellDirect(Parsnip, 3, key);

        Assert.Equal((VaultOutcome.Ok, VaultOutcome.Ok), (first.Outcome, again.Outcome));
        Assert.Equal(3 * SellPrice, await this.Balance());
        Assert.True(this.client.SupportsRequestKeys);
    }

    [VaultFact]
    public async Task QuittingBeforeSleepReturnsTheOrder()
    {
        await this.Sql($"UPDATE wallets SET balance = {BuyPrice}");
        await this.game.CreateFarm("Farm_1");
        await this.game.Adapter!.Buy("Parsnip", 1);
        await this.game.Order();
        Assert.Equal("CheckedOut", (await this.client.GetItems()).Value!.Single().VaultState);

        await this.game.QuitToTitle();

        Assert.Equal("Stored", (await this.client.GetItems()).Value!.Single().VaultState);
    }

    [VaultFact]
    public async Task AnAbandonedSessionReadsBackAndItsGoodsReturn()
    {
        await this.Sql($"UPDATE wallets SET balance = {BuyPrice}");
        await this.game.CreateFarm("Farm_1");
        await this.game.Adapter!.Buy("Parsnip", 1);
        await this.game.Order();
        this.game.CrashWhileSaving(written: true);
        var session = (await this.client.GetActiveSession()).Value!.Id;
        // What the vault's sweep does after five silent minutes.
        await this.Sql("UPDATE checkout_sessions SET status = 'Abandoned'");
        await this.Sql("UPDATE canonical_items SET vault_state = 'Locked'");
        Assert.Equal("Abandoned", (await this.client.GetSession(session)).Value?.Status);

        await this.game.Load("Farm_1");

        Assert.Empty(this.game.Adapter!.Parcels);
        Assert.Equal("Stored", (await this.client.GetItems()).Value!.Single().VaultState);
    }

    [VaultFact]
    public async Task TheVaultListsTheAdaptersModsAndAnUnblockReachesTheAdapter()
    {
        var listed = System.Text.Json.JsonSerializer.Deserialize<List<ListedMod>>(
            await this.http.GetStringAsync(this.settings.BaseUrl + "/api/mods/stardew"),
            new System.Text.Json.JsonSerializerOptions(System.Text.Json.JsonSerializerDefaults.Web))!;

        // The vault holds its own copy of the list, so this catches the two drifting apart.
        Assert.Equal(MidDaySaveMods.All, listed.Select(m => new MidDaySaveMod(m.Id, m.Name, m.Reason)));
        Assert.All(listed, m => Assert.True(m.Blocked));

        await this.Sql("INSERT INTO unblocked_mods (game_id, mod_id) VALUES ('stardew', 'DLX.QuickSave')");
        this.game.Mods.Add("DLX.QuickSave");
        await this.game.CreateFarm("Farm_1");
        await this.game.Load("Farm_1");

        Assert.Null(this.game.Adapter!.Unavailable);
    }

    private record ListedMod(string Id, string Name, string Reason, bool Blocked);

    private async Task<long> Balance() => (await this.client.GetWallet()).Value!.Balance;

    private async Task Sql(string statement)
    {
        var body = System.Text.Json.JsonSerializer.Serialize(new { statements = new[] { new[] { statement } } });
        using var answer = await this.http.PostAsync(this.url + "/__test/sql", new StringContent(body));
        Assert.True(answer.IsSuccessStatusCode, await answer.Content.ReadAsStringAsync());
    }

    private static int FreePort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        return ((IPEndPoint)listener.LocalEndpoint).Port;
    }
}
