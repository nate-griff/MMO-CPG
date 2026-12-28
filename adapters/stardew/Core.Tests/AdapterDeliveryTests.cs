using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

public sealed class AdapterDeliveryTests : IDisposable
{
    private const string Parsnip = "(O)24";

    private readonly StatefulVault vault = new();
    private readonly FakeGame game;

    public AdapterDeliveryTests()
    {
        this.game = new FakeGame(this.vault);
        this.vault.AddItem(Parsnip, 5);
    }

    public void Dispose() => this.game.Dispose();

    private async Task Order(string farm = "Farm_1")
    {
        await this.game.CreateFarm(farm);
        await this.game.Order();
    }

    private void Open()
    {
        this.game.Adapter!.OpenParcels();
        this.game.Adapter.Tick();
    }

    [Fact]
    public async Task APurchaseArrivesTheNextMorning()
    {
        await this.Order();
        this.Open();
        Assert.Equal(0, this.game.CountOf(Parsnip));

        await this.game.Sleep();
        this.Open();

        Assert.Equal(5, this.game.CountOf(Parsnip));
        Assert.Equal(0, this.vault.Held(Parsnip));
        Assert.Contains(this.game.Messages, m => m.Contains("parcel arrived"));
        Assert.Empty(this.game.Data!.Parcels!);
    }

    [Fact]
    public async Task QuittingTheSameDayLeavesTheGoodsInTheVault()
    {
        await this.Order();

        await this.game.QuitToTitle();
        await this.game.Load("Farm_1");

        Assert.Empty(this.game.Adapter!.Parcels);
        Assert.Equal(5, this.vault.Held(Parsnip));
        Assert.Equal("Stored", this.vault.Stored("item-1").State);
    }

    [Theory]
    [InlineData(false, 0, 5)]
    [InlineData(true, 5, 0)]
    public async Task ACrashDuringTheSaveNeverCopies(bool written, int delivered, long held)
    {
        await this.Order();

        this.game.CrashWhileSaving(written);
        await this.game.Load("Farm_1");
        this.Open();

        Assert.Equal(delivered, this.game.CountOf(Parsnip));
        Assert.Equal(held, this.vault.Held(Parsnip));
    }

    [Fact]
    public async Task ASaveDuringTheDayAfterOpeningKeepsTheGoodsOnce()
    {
        await this.Order();
        await this.game.Sleep();
        this.Open();
        this.game.SaveMidDay();

        await this.game.QuitToTitle();
        await this.game.Load("Farm_1");
        this.Open();

        Assert.Equal(5, this.game.CountOf(Parsnip));
    }

    [Fact]
    public async Task WhatDoesNotFitWaitsInTheParcel()
    {
        await this.Order();
        await this.game.Sleep();
        this.game.FillInventory();

        this.Open();

        Assert.Equal(5, this.game.Data!.Parcels!.Single().Items.Single().Quantity);
        this.game.Inventory.Clear();
        this.Open();
        Assert.Equal(5, this.game.CountOf(Parsnip));
    }

    [Theory]
    [InlineData(null, "no record")]
    [InlineData("not json", "deliveries.json")]
    public async Task AParcelWithoutAReadableRecordSaysWhyItIsSealed(string? records, string said)
    {
        await this.Order();
        this.game.CrashWhileSaving(written: true);
        if (records is null)
        {
            File.Delete(this.game.DeliveriesPath); // as on a second computer
        }
        else
        {
            File.WriteAllText(this.game.DeliveriesPath, records);
        }

        await this.game.Load("Farm_1");
        await this.game.Tick();

        Assert.Single(this.game.Messages, m => m.Contains(said));
        this.Open();
        Assert.Equal(0, this.game.CountOf(Parsnip));
        Assert.Contains(said, this.game.Messages.Last());
    }

    [Fact]
    public async Task AParcelOrderedWithAnotherAccountSaysWhyItIsSealed()
    {
        await this.Order();
        this.game.CrashWhileSaving(written: true);
        this.game.Settings.Link(new LinkGrant("token", "player-2", "https://vault.example"));

        await this.game.Load("Farm_1");
        await this.game.Tick();

        Assert.Single(this.game.Messages, m => m.Contains("another vault or account"));
        this.game.Settings.Link(new LinkGrant("token", "player-1", "https://vault.example"));
        await this.game.Tick();
        this.Open();
        Assert.Equal(5, this.game.CountOf(Parsnip));
    }

    [Fact]
    public async Task OrderingWithAnUnreadableRecordsFileNamesIt()
    {
        await this.game.CreateFarm("Farm_1");
        File.WriteAllText(this.game.DeliveriesPath, "not json");

        await this.game.Order();

        Assert.Contains(this.game.Messages, m => m.Contains("deliveries.json"));
        Assert.Equal(5, this.vault.Held(Parsnip));
    }

    [Fact]
    public async Task ADeliveryIsLeftAloneWhileAnotherFarmIsLoaded()
    {
        await this.Order();
        this.game.Crash();

        await this.game.CreateFarm("Other_2");
        await this.game.Order();

        Assert.Equal("CheckedOut", this.vault.Stored("item-1").State);
        Assert.Contains(this.game.Messages, m => m.Contains("Another farm"));
    }
}
