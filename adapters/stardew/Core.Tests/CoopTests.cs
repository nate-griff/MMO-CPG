using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

/// <summary>Two players on one farm, each with their own vault account.</summary>
public sealed class CoopTests : IDisposable
{
    private const string Parsnip = "(O)24";
    private const long Sam = 222;

    private readonly StatefulVault hostVault = new();
    private readonly StatefulVault samVault = new();
    private readonly FakeGame host;
    private readonly FakeGame sam;

    public CoopTests()
    {
        this.host = new FakeGame(this.hostVault);
        this.sam = new FakeGame(this.samVault);
    }

    public void Dispose()
    {
        this.host.Dispose();
        this.sam.Dispose();
    }

    /// <summary>A farm with both players holding five parsnips, saved once.</summary>
    private async Task Start()
    {
        await this.host.CreateFarm("Farm_1", FakeGame.Stack(Parsnip, 5));
        this.host.GiveFarmhand(Sam, FakeGame.Stack(Parsnip, 5));
        await this.host.Sleep();
        await this.sam.Join(this.host, Sam);
    }

    private async Task Reload()
    {
        await this.host.HostQuits();
        await this.host.Load("Farm_1");
    }

    private async Task Order()
    {
        this.samVault.AddItem(Parsnip, 7);
        await this.sam.Order();
    }

    private void Open()
    {
        this.sam.Adapter!.OpenParcels();
        this.sam.Adapter.Tick();
    }

    [Fact]
    public async Task EachPlayersSalePaysTheirOwnVaultAfterTheHostSaves()
    {
        await this.Start();
        this.host.Adapter!.SellHeld();
        this.sam.Adapter!.SellHeld();
        await this.sam.Tick();
        await this.host.Tick();
        Assert.Equal((0, 0), (this.hostVault.Coins, this.samVault.Coins));

        await this.host.Sleep();

        Assert.Equal((10, 10), (this.hostVault.Coins, this.samVault.Coins));
        Assert.Empty(this.sam.Adapter.SellBox);
        Assert.Empty(this.sam.Inventory);
    }

    [Fact]
    public async Task AHostWhoQuitsBeforeSleepGivesTheFarmhandTheirStackBack()
    {
        await this.Start();
        this.sam.Adapter!.SellHeld();

        await this.Reload();
        await this.sam.Join(this.host, Sam);
        await this.host.Sleep();

        Assert.Equal(5, this.sam.CountOf(Parsnip));
        Assert.Equal(0, this.samVault.Coins);
        Assert.Empty(this.sam.Adapter!.SellBox);
    }

    [Fact]
    public async Task AFarmhandWhoLeavesMidDayIsPaidOnceForWhatTheHostThenSaved()
    {
        await this.Start();
        this.sam.Adapter!.SellHeld();
        await this.sam.Leave();
        await this.host.Sleep();
        Assert.Equal(0, this.samVault.Coins);

        await this.sam.Join(this.host, Sam);
        await this.sam.Tick();

        Assert.Equal(10, this.samVault.Coins);
        Assert.Empty(this.sam.Inventory);
        Assert.Empty(this.sam.Adapter!.SellBox);
    }

    [Fact]
    public async Task AFarmhandWhoRejoinsTheSameDayIsNotPaidAndCanTakeTheStackBack()
    {
        await this.Start();
        this.sam.Adapter!.SellHeld();
        await this.sam.Leave();

        await this.sam.Join(this.host, Sam);
        await this.sam.Tick();

        Assert.Equal(0, this.samVault.Coins);
        this.sam.Adapter!.TakeBack(Assert.Single(this.sam.Adapter.SellBox).Key);
        Assert.Equal(5, this.sam.CountOf(Parsnip));
        Assert.Empty(this.sam.Adapter.SellBox);
    }

    [Fact]
    public async Task ASaleThatPaidAndWasThenThrownAwayIsNotPaidTwice()
    {
        await this.Start();
        this.sam.Adapter!.SellHeld();
        await this.host.Sleep();
        Assert.Equal(10, this.samVault.Coins);

        // The box was emptied after the save, so the save still holds the stack in it.
        await this.Reload();
        await this.sam.Join(this.host, Sam);
        await this.sam.Tick();

        Assert.Equal(10, this.samVault.Coins);
        Assert.Empty(this.sam.Adapter!.SellBox);
        Assert.Empty(this.sam.Inventory);
    }

    [Fact]
    public async Task AFarmhandsDeliveryArrivesAfterTheHostSaves()
    {
        await this.Start();
        await this.Order();
        this.Open();
        Assert.Equal(5, this.sam.CountOf(Parsnip));
        Assert.True(Assert.Single(this.sam.Adapter!.Parcels).Sealed);

        await this.host.Sleep();
        this.Open();

        Assert.Equal(12, this.sam.CountOf(Parsnip));
        Assert.Equal(0, this.samVault.Held(Parsnip));
        Assert.Empty(this.sam.Adapter.Parcels);
    }

    [Fact]
    public async Task AFarmhandWhoLeavesBeforeTheSaveKeepsTheGoodsInTheVault()
    {
        await this.Start();
        await this.Order();

        await this.sam.Leave();
        await this.host.Sleep();
        await this.sam.Join(this.host, Sam);
        await this.sam.Tick();
        this.Open();

        Assert.Equal(5, this.sam.CountOf(Parsnip));
        Assert.Equal(7, this.samVault.Held(Parsnip));
        Assert.Equal("Stored", this.samVault.Stored("item-1").State);
        Assert.Empty(this.sam.Adapter!.Parcels);
    }

    [Fact]
    public async Task AHostWhoQuitsBeforeSleepLeavesADeliveryInTheVault()
    {
        await this.Start();
        await this.Order();

        await this.Reload();
        await this.sam.Join(this.host, Sam);
        await this.sam.Tick();

        Assert.Empty(this.sam.Adapter!.Parcels);
        Assert.Equal(7, this.samVault.Held(Parsnip));
        Assert.Equal(5, this.sam.CountOf(Parsnip));
    }

    [Theory]
    [InlineData(false, 5, 7)] // Back before the host saved: the order is called off.
    [InlineData(true, 12, 0)] // The host saved first: the parcel is theirs.
    public async Task AFarmhandWhoseGameDiesGetsTheGoodsOnceOrNotAtAll(bool hostSaved, int parsnips, long held)
    {
        await this.Start();
        await this.Order();

        this.sam.Die();
        if (hostSaved)
        {
            await this.host.Sleep();
        }
        await this.sam.Join(this.host, Sam);
        await this.sam.Tick();
        await this.host.Sleep();
        this.Open();

        Assert.Equal(parsnips, this.sam.CountOf(Parsnip));
        Assert.Equal(held, this.samVault.Held(Parsnip));
    }

    [Fact]
    public async Task AParcelOpenedOnAThrownAwayDayOpensOnceAgain()
    {
        await this.Start();
        await this.Order();
        await this.host.Sleep();
        this.Open();

        await this.Reload();
        await this.sam.Join(this.host, Sam);
        await this.sam.Tick();
        this.Open();

        Assert.Equal(12, this.sam.CountOf(Parsnip));
        Assert.Equal(0, this.samVault.Held(Parsnip));
    }

    [Fact]
    public async Task AFarmhandWaitsForAHostThatRunsTheMod()
    {
        this.host.RunsMod = false;
        await this.Start();

        Assert.Contains("needs the MMO CPG mod", this.sam.Adapter!.Unavailable);
        this.sam.Adapter.SellHeld();
        Assert.Equal(5, this.sam.CountOf(Parsnip));

        // The farmhand keeps asking, so an answer that comes late is still taken.
        this.host.RunsMod = true;
        for (var tick = 0; tick < 300; tick++)
        {
            this.sam.Adapter.Tick();
        }
        await this.host.DeliverMessages();

        Assert.Null(this.sam.Adapter.Unavailable);
    }

    [Fact]
    public async Task AHostWithAModThatSavesDuringTheDayKeepsFarmhandsOff()
    {
        this.host.Mods.Add(MidDaySaveMods.All[0].Id);
        await this.Start();

        Assert.Contains(MidDaySaveMods.All[0].Id, this.sam.Adapter!.Unavailable);
        this.sam.Adapter.SellHeld();
        Assert.Equal(5, this.sam.CountOf(Parsnip));
    }
}
