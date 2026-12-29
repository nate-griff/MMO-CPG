using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

public sealed class AdapterShopTests : IDisposable
{
    private const string Parsnip = "(O)24";

    private readonly StatefulVault vault = new() { Coins = 100 };
    private readonly FakeGame game;

    public AdapterShopTests() => this.game = new FakeGame(this.vault);

    public void Dispose() => this.game.Dispose();

    private async Task Buy(long quantity)
    {
        await this.game.Adapter!.Buy("Parsnip", quantity);
        this.game.Adapter.Tick();
    }

    [Fact]
    public async Task PurchasesArriveInOneDelivery()
    {
        await this.game.CreateFarm("Farm_1");

        await this.Buy(2);
        await this.Buy(3);
        await this.game.Order();
        await this.game.Sleep();
        this.game.Adapter!.OpenParcels();

        Assert.Equal(70, this.vault.Coins);
        Assert.Equal(5, this.game.CountOf(Parsnip));
    }

    [Fact]
    public async Task ALostAnswerIsRetriedAndChargedOnce()
    {
        await this.game.CreateFarm("Farm_1");
        var lost = false;
        this.vault.Faults = name =>
        {
            if (name != "Buy" || lost)
            {
                return Fault.None;
            }
            lost = true;
            return Fault.LoseAnswer;
        };

        await this.Buy(2);

        Assert.Equal(88, this.vault.Coins);
        Assert.Equal(2, this.vault.Held(Parsnip));
        Assert.Contains(this.game.Messages, m => m.StartsWith("Bought 2"));
    }

    [Fact]
    public async Task TooFewCoinsBuysNothing()
    {
        await this.game.CreateFarm("Farm_1");

        await this.Buy(50);

        Assert.Equal(100, this.vault.Coins);
        Assert.Contains(this.game.Messages, m => m.StartsWith("The vault would not sell that"));
    }

    [Fact]
    public async Task AnOldVaultIsAskedForNothing()
    {
        this.vault.KeysSupported = false;
        await this.game.CreateFarm("Farm_1");

        await this.Buy(1);

        Assert.DoesNotContain("Buy", this.vault.Calls);
        Assert.Contains(this.game.Messages, m => m.Contains("too old"));
    }
}
