using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

public sealed class HandRunCheckerTests : IDisposable
{
    private const string Parsnip = "(O)24";

    private readonly StatefulVault vault = new() { Coins = 100 };
    private readonly FakeGame game;

    public HandRunCheckerTests() => this.game = new FakeGame(this.vault) { Checked = true };

    public void Dispose() => this.game.Dispose();

    private string Result(string title) =>
        this.game.Report.Split('\n').Single(line => line.StartsWith($"| {title} |")).Split('|')[2].Trim();

    private async Task Reload()
    {
        await this.game.QuitToTitle();
        await this.game.Load("Farm_1");
    }

    [Fact]
    public async Task PlayingThroughPassesEveryCheck()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        await this.game.Adapter!.LinkAsync(FakeGame.Farmer, _ => Task.CompletedTask);

        this.game.Adapter.SellHeld();
        this.game.Adapter.Tick();
        await this.Reload();

        this.game.Adapter!.SellHeld();
        await this.game.Sleep();

        await this.game.Adapter!.Buy("Parsnip", 2);
        await this.game.Order();
        await this.Reload();

        await this.game.Order();
        await this.game.Sleep();
        this.game.Adapter!.OpenParcels();
        this.game.Adapter.Tick();

        var rows = this.game.Report.Split('\n').Where(l => l.StartsWith("| ")).Skip(1).ToList();
        Assert.Equal(10, rows.Count);
        Assert.All(rows, row => Assert.Contains("| PASS |", row));
    }

    [Fact]
    public async Task NothingIsMarkedBeforeItIsTried()
    {
        await this.game.CreateFarm("Farm_1");

        Assert.Equal("NOT YET", this.Result("A boxed stack is paid for after sleep"));
    }

    [Fact]
    public async Task AGameThatDoesNotRemoveTheStackFails()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.RemovalLies = true;

        this.game.Adapter!.SellHeld();

        Assert.Equal("FAIL", this.Result("Boxing a stack takes it from the inventory"));
    }

    [Fact]
    public async Task AGameThatDoesNotGiveTheGoodsFails()
    {
        this.vault.AddItem(Parsnip, 5);
        await this.game.CreateFarm("Farm_1");
        await this.game.Order();
        await this.game.Sleep();
        this.game.GiveLies = true;

        this.game.Adapter!.OpenParcels();

        Assert.Equal("FAIL", this.Result("Opening a parcel puts the goods in the inventory"));
    }

    [Fact]
    public async Task ARefusedSaleIsNotAFailure()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.Adapter!.SellHeld();
        this.vault.Shop.Clear(); // an admin stopped buying it

        await this.game.Sleep();

        Assert.Equal("NOT YET", this.Result("A boxed stack is paid for after sleep"));
    }

    [Fact]
    public async Task AMidDaySaveDoesNotFailTheQuitCheck()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.Add(Parsnip, 3); // harvested since the last sleep
        this.game.SaveMidDay(); // another mod writes the save, raising no events
        this.game.Adapter!.SellHeld();

        await this.Reload();

        Assert.Equal("NOT YET", this.Result("Quitting before sleep gives a boxed stack back"));
    }

    [Fact]
    public async Task AStackNoSaveHeldDoesNotPassTheQuitCheck()
    {
        await this.game.CreateFarm("Farm_1");
        this.game.Add(Parsnip, 5); // harvested since the last sleep
        this.game.Adapter!.SellHeld();
        this.game.Adapter.Tick();

        await this.Reload();

        Assert.Equal("NOT YET", this.Result("Quitting before sleep gives a boxed stack back"));
    }

    [Fact]
    public async Task AStackThatCannotComeBackDoesNotRewriteTheReportEveryTick()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.game.Adapter!.SellHeld();
        this.game.FillInventory();
        this.vault.Shop.Clear();
        await this.game.Sleep();
        File.Delete(this.game.ReportPath);

        this.game.Adapter!.Tick();

        Assert.False(File.Exists(this.game.ReportPath));
    }

    [Fact]
    public async Task TheReportHoldsNoToken()
    {
        await this.game.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        await this.game.Adapter!.LinkAsync(FakeGame.Farmer, _ => Task.CompletedTask);

        Assert.DoesNotContain("token", this.game.Report);
    }
}
