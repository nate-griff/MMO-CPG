using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

/// <summary>Skipped unless a built vault is named in MMO_VAULT_BIN, as CI does.</summary>
internal sealed class VaultFactAttribute : FactAttribute
{
    public VaultFactAttribute()
    {
        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("MMO_VAULT_BIN")))
        {
            this.Skip = "Set MMO_VAULT_BIN to a built vault to run the contract tests.";
        }
    }
}

/// <summary>
/// The adapter against a real vault, started for each test, with the fake game
/// in front. Seeding and forced states use the sqlite3 command.
/// </summary>
public sealed class ContractTests : IAsyncLifetime
{
    private const string Parsnip = "(O)24";

    // The shipped Stardew parsnip prices (migration 00014).
    private const long SellPrice = 18;
    private const long BuyPrice = 36;
    private const string Token = "contract-test-token";

    private readonly string folder = Directory.CreateTempSubdirectory("mmocpg-contract").FullName;
    private Process? vault;
    private VaultSettings settings = null!;
    private VaultClient client = null!;
    private FakeGame game = null!;

    private string Database => Path.Combine(this.folder, "vault.db");

    public async Task InitializeAsync()
    {
        if (Environment.GetEnvironmentVariable("MMO_VAULT_BIN") is not { Length: > 0 } binary)
        {
            return;
        }
        var (port, adminPort) = (FreePort(), FreePort());
        var url = $"http://127.0.0.1:{port}";
        var start = new ProcessStartInfo(binary) { WorkingDirectory = this.folder };
        foreach (var (name, value) in new[]
        {
            ("PORT", port.ToString()), ("ADMIN_PORT", adminPort.ToString()), ("DB_PATH", this.Database),
            ("BASE_URL", url), ("ADMIN_BASE_URL", $"http://127.0.0.1:{adminPort}"),
            ("DISCORD_CLIENT_ID", "unused"), ("DISCORD_CLIENT_SECRET", "unused"),
        })
        {
            start.Environment[name] = value;
        }
        this.vault = Process.Start(start)!;

        using (var http = new HttpClient())
        {
            for (var attempt = 0; ; attempt++)
            {
                try
                {
                    (await http.GetAsync(url + "/healthz")).EnsureSuccessStatusCode();
                    break;
                }
                catch (HttpRequestException) when (attempt < 100)
                {
                    await Task.Delay(100);
                }
            }
        }

        this.Sql("INSERT INTO players (id, discord_id, username) VALUES ('player-1', 'd-1', 'tester')");
        this.Sql("INSERT INTO wallets (player_id, balance) VALUES ('player-1', 0)");
        this.Sql("INSERT INTO vault_capacities (player_id, slots) VALUES ('player-1', 25)");
        var hash = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(System.Text.Encoding.UTF8.GetBytes(Token))).ToLowerInvariant();
        // A vault with game-scoped tokens needs to be told which game this one is for.
        var scoped = this.Sql("SELECT COUNT(*) FROM pragma_table_info('adapter_tokens') WHERE name = 'game_id'").Trim() == "1";
        this.Sql(scoped
            ? $"INSERT INTO adapter_tokens (token_hash, player_id, label, game_id) VALUES ('{hash}', 'player-1', 'contract', 'stardew')"
            : $"INSERT INTO adapter_tokens (token_hash, player_id, label) VALUES ('{hash}', 'player-1', 'contract')");

        this.settings = new VaultSettings { BaseUrl = url };
        this.settings.Link(new LinkGrant(Token, "player-1", url));
        this.client = new VaultClient(this.settings);
        this.game = new FakeGame(this.client, () => DateTimeOffset.UtcNow) { Settings = this.settings };
    }

    public Task DisposeAsync()
    {
        this.client?.Dispose();
        this.game?.Dispose();
        if (this.vault is { HasExited: false })
        {
            this.vault.Kill();
            this.vault.WaitForExit();
        }
        Directory.Delete(this.folder, recursive: true);
        return Task.CompletedTask;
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
        this.Sql($"UPDATE wallets SET balance = {BuyPrice}");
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
        this.Sql($"UPDATE wallets SET balance = {BuyPrice}");
        await this.game.CreateFarm("Farm_1");
        await this.game.Adapter!.Buy("Parsnip", 1);
        await this.game.Order();
        this.game.CrashWhileSaving(written: true);
        var session = (await this.client.GetActiveSession()).Value!.Id;
        // What the vault's sweep does after five silent minutes.
        this.Sql("UPDATE checkout_sessions SET status = 'Abandoned'; UPDATE canonical_items SET vault_state = 'Locked'");
        Assert.Equal("Abandoned", (await this.client.GetSession(session)).Value?.Status);

        await this.game.Load("Farm_1");

        Assert.Empty(this.game.Adapter!.Parcels);
        Assert.Equal("Stored", (await this.client.GetItems()).Value!.Single().VaultState);
    }

    [VaultFact]
    public async Task TheVaultListsTheAdaptersModsAndAnUnblockReachesTheAdapter()
    {
        using var http = new HttpClient();
        var listed = System.Text.Json.JsonSerializer.Deserialize<List<ListedMod>>(
            await http.GetStringAsync(this.settings.BaseUrl + "/api/mods/stardew"),
            new System.Text.Json.JsonSerializerOptions(System.Text.Json.JsonSerializerDefaults.Web))!;

        // The vault holds its own copy of the list, so this catches the two drifting apart.
        Assert.Equal(MidDaySaveMods.All, listed.Select(m => new MidDaySaveMod(m.Id, m.Name, m.Reason)));
        Assert.All(listed, m => Assert.True(m.Blocked));

        this.Sql("INSERT INTO unblocked_mods (game_id, mod_id) VALUES ('stardew', 'DLX.QuickSave')");
        this.game.Mods.Add("DLX.QuickSave");
        await this.game.CreateFarm("Farm_1");
        await this.game.Load("Farm_1");

        Assert.Null(this.game.Adapter!.Unavailable);
    }

    private record ListedMod(string Id, string Name, string Reason, bool Blocked);

    private async Task<long> Balance() => (await this.client.GetWallet()).Value!.Balance;

    private string Sql(string statement)
    {
        var start = new ProcessStartInfo("sqlite3") { RedirectStandardOutput = true, RedirectStandardError = true };
        foreach (var argument in new[] { "-cmd", ".timeout 5000", this.Database, statement })
        {
            start.ArgumentList.Add(argument);
        }
        using var process = Process.Start(start)!;
        var output = process.StandardOutput.ReadToEnd();
        var error = process.StandardError.ReadToEnd();
        process.WaitForExit();
        Assert.True(process.ExitCode == 0, error);
        return output;
    }

    private static int FreePort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        return ((IPEndPoint)listener.LocalEndpoint).Port;
    }
}
