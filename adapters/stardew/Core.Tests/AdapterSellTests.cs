using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

public sealed class AdapterSellTests : IDisposable
{
    private const string Parsnip = "(O)24";

    private readonly StatefulVault vault = new();
    private readonly FakeGame game;

    public AdapterSellTests() => this.game = new FakeGame(this.vault);

    public void Dispose() => this.game.Dispose();

    private async Task Box()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.Adapter!.SellHeld();
    }

    [Fact]
    public async Task SellingPaysAfterSleep()
    {
        await this.Box();
        Assert.Empty(this.game.Inventory);
        await this.game.Tick();
        Assert.Equal(0, this.vault.Coins);

        await this.game.Sleep();

        Assert.Equal(10, this.vault.Coins);
        Assert.Empty(this.game.Adapter!.SellBox);
        Assert.Empty(this.game.Data!.SellBox);
    }

    [Fact]
    public async Task AStackBoxedForAnotherAccountWaitsAndSaysWhy()
    {
        await this.Box();
        this.game.Settings.Link(new LinkGrant("token", "player-2", "https://vault.example"));
        Assert.False(this.game.Adapter!.WaitsForAnotherVault(this.game.Adapter.SellBox[0].Key));

        await this.game.Sleep();
        await this.game.Tick();

        var entry = Assert.Single(this.game.Adapter.SellBox);
        Assert.True(this.game.Adapter.WaitsForAnotherVault(entry.Key));
        Assert.Equal(0, this.vault.Coins);
        Assert.Single(this.game.Messages, m => m.Contains("another vault or account"));

        this.game.Settings.Link(new LinkGrant("token", "player-1", "https://vault.example"));
        await this.game.Tick();

        Assert.Equal(10, this.vault.Coins);
        Assert.Empty(this.game.Adapter.SellBox);
    }

    [Fact]
    public async Task AStackFromAnySlotCanBeBoxedWithoutHoldingIt()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack("(O)192", 3), FakeGame.Stack(Parsnip, 5));

        this.game.Adapter!.SellSlot(1);

        Assert.Equal("(O)192", Assert.Single(this.game.Inventory).NativeItemId);
        var entry = Assert.Single(this.game.Adapter.SellBox);
        Assert.Equal((Parsnip, 5), (entry.NativeItemId, entry.Quantity));
    }

    [Fact]
    public async Task AnEmptySlotBoxesNothing()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));

        this.game.Adapter!.SellSlot(7);
        await this.game.Tick();

        Assert.Empty(this.game.Adapter.SellBox);
        Assert.Single(this.game.Inventory);
        Assert.Contains("That slot is empty.", this.game.Messages);
    }

    [Fact]
    public async Task ANewFarmsFirstSaveHasNothingToLose()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));

        Assert.Null(this.game.OnDisk("Farm_1").Data);
        Assert.Null(this.game.Data);
    }

    [Fact]
    public async Task QuittingWithoutSleepingGivesTheStackBack()
    {
        await this.Box();

        await this.game.QuitToTitle();
        await this.game.Load("Farm_1");

        Assert.Equal(5, this.game.CountOf(Parsnip));
        Assert.Empty(this.game.Adapter!.SellBox);
        Assert.Equal(0, this.vault.Coins);
    }

    [Theory]
    [InlineData(false, 5, 0)]
    [InlineData(true, 0, 10)]
    public async Task ACrashDuringTheSaveNeverCopies(bool written, int parsnips, long coins)
    {
        await this.Box();

        this.game.CrashWhileSaving(written);
        await this.game.Load("Farm_1");

        Assert.Equal(parsnips, this.game.CountOf(Parsnip));
        Assert.Equal(coins, this.vault.Coins);
    }

    [Fact]
    public async Task ASaveDuringTheDayKeepsTheBoxAndTheInventoryInStep()
    {
        await this.Box();
        this.game.SaveMidDay();

        await this.game.QuitToTitle();
        await this.game.Load("Farm_1");

        Assert.Equal(0, this.game.CountOf(Parsnip));
        Assert.Equal(10, this.vault.Coins);
    }

    [Fact]
    public async Task ASaleWithALostAnswerIsPaidOnceAfterQuitting()
    {
        await this.Box();
        this.vault.Faults = name => name == "SellDirect" ? Fault.LoseAnswer : Fault.None;
        await this.game.Sleep();
        this.vault.Faults = _ => Fault.None;

        await this.game.QuitToTitle();
        await this.game.Load("Farm_1");

        Assert.Equal(10, this.vault.Coins);
        Assert.Equal(0, this.game.CountOf(Parsnip));
    }

    [Fact]
    public async Task AResentSaleReportsTheBalanceOfNowNotOfThen()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.Adapter!.SellHeld();
        await this.game.Sleep();
        var paid = this.vault.Coins;
        // Spent since, and the save on disk still holds the sold stack.
        this.vault.Coins = paid - 1;
        await this.game.QuitToTitle();
        this.game.Messages.Clear();

        await this.game.Load("Farm_1");

        Assert.Equal(paid - 1, this.vault.Coins);
        Assert.Equal(paid - 1, this.game.Adapter!.Balance);
        Assert.Contains($"The vault paid for 1 stack(s). Balance: {paid - 1} coins.", this.game.Messages);
    }

    [Fact]
    public async Task TheBalanceFollowsAPurchaseAndASync()
    {
        this.vault.Coins = 1000;
        await this.game.CreateFarm("Farm_1");
        Assert.Equal(1000, this.game.Adapter!.Balance);

        await this.game.Adapter.Buy("Parsnip", 1);
        Assert.Equal(this.vault.Coins, this.game.Adapter.Balance);
        Assert.NotEqual(1000, this.vault.Coins);

        this.vault.Coins = 7;
        await this.game.Tick();
        Assert.Equal(7, this.game.Adapter.Balance);
    }

    [Fact]
    public async Task ASaleIsStillReportedWhenTheBalanceDoesNotArrive()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.Adapter!.SellHeld();
        this.vault.Faults = name => name == "GetWallet" ? Fault.Offline : Fault.None;

        await this.game.Sleep();

        Assert.Contains("The vault paid for 1 stack(s).", this.game.Messages);
    }

    [Fact]
    public async Task ARefusedSaleComesBackToTheInventory()
    {
        await this.Box();
        this.vault.Shop.Clear();

        await this.game.Sleep();

        Assert.Equal(5, this.game.CountOf(Parsnip));
        Assert.Empty(this.game.Data!.SellBox);
    }

    [Fact]
    public async Task ARefusalDuringTheSaveWaitsUntilItIsOnDisk()
    {
        await this.Box();
        this.vault.Faults = name => name == "SellDirect" ? Fault.Offline : Fault.None;
        await this.game.Sleep(); // saved, but the sale never reached the vault
        this.vault.Faults = _ => Fault.None;
        this.vault.Shop.Clear();

        this.game.Adapter!.OnSaving();
        await this.game.Adapter.SyncAsync();
        this.game.Adapter.Tick();
        Assert.Equal(0, this.game.CountOf(Parsnip));

        this.game.Adapter.OnSaved();
        this.game.Adapter.Tick();
        Assert.Equal(5, this.game.CountOf(Parsnip));
    }

    [Fact]
    public async Task LinkingFetchesThePricesAtOnce()
    {
        this.vault.Faults = name => name == "GetShop" ? Fault.Offline : Fault.None; // unlinked, so no prices yet
        await this.game.CreateFarm("Farm_1");
        this.vault.Faults = _ => Fault.None;

        await this.game.Adapter!.LinkAsync(FakeGame.Farmer, _ => Task.CompletedTask);

        Assert.NotEmpty(this.game.Adapter.Shop);
    }

    [Fact]
    public async Task AStackCanBeTakenBackBeforeSleep()
    {
        await this.Box();

        this.game.Adapter!.TakeBack(this.game.Adapter.SellBox.Single().Key);

        Assert.Equal(5, this.game.CountOf(Parsnip));
        Assert.Empty(this.game.Data!.SellBox);
    }

    [Fact]
    public async Task NothingIsBoxedWhenTheStackCannotBeRemoved()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.RemovalFails = true;

        this.game.Adapter!.SellHeld();

        Assert.Equal(5, this.game.CountOf(Parsnip));
        Assert.Empty(this.game.Adapter.SellBox);
    }

    [Fact]
    public async Task MultiplayerIsRefusedAndTheSaveLeftAlone()
    {
        this.game.IsMultiplayer = true;
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));

        this.game.Adapter!.SellHeld();
        await this.game.Sleep();

        Assert.Equal(5, this.game.CountOf(Parsnip));
        Assert.Null(this.game.Data);
        Assert.Contains(this.game.Messages, m => m.Contains("singleplayer"));
    }

    [Fact]
    public async Task AListedMidDaySaveModTurnsTheModOff()
    {
        this.game.RefuseBesideMods.Add("example.SaveAnywhere");
        this.game.Mods.Add("Example.saveanywhere");
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));

        this.game.Adapter!.SellHeld();

        Assert.Equal(5, this.game.CountOf(Parsnip));
        Assert.NotNull(this.game.Adapter.Unavailable);
    }

    [Theory]
    [InlineData("DLX.QuickSave")]
    [InlineData("tbonehunter.QuickSaveAutomated")]
    [InlineData("NoobSama101.MultiSaveCheckpoint")]
    [InlineData("NoobSama101.MultiSaveCheckpointQuickSaveEdition")]
    [InlineData("omegasis.saveanywhere")]
    public async Task KnownMidDaySaveModsAreRefusedWithNothingInTheConfig(string id)
    {
        this.game.Mods.Add(id);
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));

        this.game.Adapter!.SellHeld();

        Assert.Equal(5, this.game.CountOf(Parsnip));
        Assert.Contains(id, this.game.Adapter.Unavailable);
    }

    [Theory]
    [InlineData("SMAPI.SaveBackup")]
    [InlineData("aedenthorn.MultiSave")]
    [InlineData("recon88.MultiSave")]
    public async Task ModsThatOnlyCopyTheOvernightSaveAreNotRefused(string id)
    {
        this.game.Mods.Add(id);
        await this.game.CreateFarm("Farm_1");

        Assert.Null(this.game.Adapter!.Unavailable);
    }

    [Fact]
    public async Task AModTheVaultUnblockedIsAllowedFromTheNextLoad()
    {
        this.vault.Unblocked.Add("dlx.quicksave");
        this.game.Mods.Add("DLX.QuickSave");

        // Nothing has been heard from the vault yet, so the first load refuses it.
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        Assert.Contains("A vault admin can unblock it", this.game.Adapter!.Unavailable);

        await this.game.Load("Farm_1");

        Assert.Null(this.game.Adapter!.Unavailable);
        this.game.Adapter.SellHeld();
        Assert.Empty(this.game.Inventory);
    }

    [Fact]
    public async Task UnblockingOneModLeavesTheOthersRefused()
    {
        this.vault.Unblocked.Add("DLX.QuickSave");
        this.game.Mods.Add("DLX.QuickSave");
        this.game.Mods.Add("Omegasis.SaveAnywhere");
        await this.game.CreateFarm("Farm_1");

        await this.game.Load("Farm_1");

        Assert.Contains("Omegasis.SaveAnywhere", this.game.Adapter!.Unavailable);
    }

    [Fact]
    public async Task TheLastAnswerHoldsWhileTheVaultCannotBeReached()
    {
        this.vault.Unblocked.Add("DLX.QuickSave");
        this.game.Mods.Add("DLX.QuickSave");
        await this.game.CreateFarm("Farm_1");
        this.vault.Faults = _ => Fault.Offline;

        await this.game.Load("Farm_1");

        Assert.Null(this.game.Adapter!.Unavailable);
    }

    [Fact]
    public async Task BlockingAgainWaitsForTheNextLoad()
    {
        this.vault.Unblocked.Add("DLX.QuickSave");
        this.game.Mods.Add("DLX.QuickSave");
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        await this.game.Load("Farm_1");

        this.vault.Unblocked.Clear();
        await this.game.Adapter!.SyncAsync();

        // Turning off mid-day would leave a boxed stack out of the save.
        Assert.Null(this.game.Adapter.Unavailable);
        await this.game.Load("Farm_1");
        Assert.NotNull(this.game.Adapter!.Unavailable);
    }

    [Fact]
    public async Task AnotherVaultsAnswerDoesNotCount()
    {
        this.game.Settings.Mods = new ModAnswer("https://other.example", new[] { "DLX.QuickSave" });
        this.vault.Faults = _ => Fault.Offline;
        this.game.Mods.Add("DLX.QuickSave");

        await this.game.CreateFarm("Farm_1");

        Assert.NotNull(this.game.Adapter!.Unavailable);
    }

    [Fact]
    public async Task TheVaultCannotUnblockWhatThePlayerRefused()
    {
        this.vault.Unblocked.Add("DLX.QuickSave");
        this.game.RefuseBesideMods.Add("DLX.QuickSave");
        this.game.Mods.Add("DLX.QuickSave");
        await this.game.CreateFarm("Farm_1");

        await this.game.Load("Farm_1");

        Assert.NotNull(this.game.Adapter!.Unavailable);
        Assert.DoesNotContain("admin", this.game.Adapter.Unavailable);
    }

    [Fact]
    public async Task LinkingShowsTheCodeAndKeepsTheTokenOutOfTheSave()
    {
        await this.game.CreateFarm("Farm_1");

        await this.game.Adapter!.LinkAsync(FakeGame.Farmer, _ => Task.CompletedTask);
        this.game.Adapter.Tick();

        Assert.Equal(FakeGame.Farmer, this.vault.LinkedAs);
        Assert.Equal(new[] { "CODE" }, this.game.LinkCodes);
        Assert.DoesNotContain(this.game.Messages, m => m.Contains("CODE"));
        Assert.Equal("token", this.game.Settings.Token);
        Assert.Null(this.game.Data);
    }

    [Fact]
    public async Task LinkingAgainShowsTheSameCodeWhileItIsStillGood()
    {
        await this.game.CreateFarm("Farm_1");
        var adapter = this.game.Adapter!;
        var entered = new TaskCompletionSource();

        var linking = adapter.LinkAsync(FakeGame.Farmer, _ => entered.Task);
        adapter.Tick();
        Assert.True(adapter.HasOpenLinkCode);
        await adapter.LinkAsync(FakeGame.Farmer, _ => Task.CompletedTask);
        adapter.Tick();

        Assert.Equal(new[] { "CODE", "CODE" }, this.game.LinkCodes);
        Assert.Single(this.vault.Calls, c => c == "LinkStart");

        entered.SetResult();
        await linking;
        Assert.False(adapter.HasOpenLinkCode);
        Assert.Equal("token", this.game.Settings.Token);
    }
}
