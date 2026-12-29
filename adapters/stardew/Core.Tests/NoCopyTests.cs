using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

/// <summary>
/// Plays the fake game at random, with crashes, quits, mid-day saves and lost
/// requests, and checks after every step that nothing was ever copied: what the
/// game keeps, plus what the vault holds or has paid for, is never more than
/// there was. Losing something is allowed (SAFE-1).
/// </summary>
public class NoCopyTests
{
    private const string Parsnip = "(O)24";
    private const int Steps = 80;
    private static readonly string[] Farms = { "Farm_1", "Other_2" };

    [Fact]
    public async Task HonestRandomPlayNeverFailsACheck()
    {
        var passes = 0;
        for (var seed = 0; seed < 100; seed++)
        {
            // Without mid-day saves: the checker cannot see those, and says so
            // by failing when a quit does not give back what was last saved.
            var run = await Play(seed, midDaySaves: false, checkedPlay: true);
            Assert.DoesNotContain("| FAIL |", run.Report);
            passes += run.Report.Split("| PASS |").Length - 1;
        }
        Assert.True(passes > 200, $"only {passes} checks passed in all");
    }

    [Fact]
    public async Task RandomPlayNeverCopiesAnything()
    {
        var delivered = 0;
        var sold = 0L;
        for (var seed = 0; seed < 300; seed++)
        {
            var run = await Play(seed, midDaySaves: true, checkedPlay: false);
            delivered += run.Opened;
            sold += run.Sold;
        }
        // The walk is only worth something if it gets all the way through both flows.
        Assert.True(delivered > 100, $"only {delivered} units were ever delivered");
        Assert.True(sold > 100, $"only {sold} units were ever sold");
    }

    private static async Task<(int Opened, long Sold, string Report)> Play(int seed, bool midDaySaves, bool checkedPlay)
    {
        var random = new Random(seed);
        var vault = new StatefulVault { Coins = 0 };
        using var game = new FakeGame(vault) { Checked = checkedPlay };
        var log = new List<string>();
        var created = 20L;
        var opened = 0;
        vault.AddItem(Parsnip, 10);
        foreach (var farm in Farms)
        {
            await game.CreateFarm(farm, farm == Farms[0] ? FakeGame.Stack(Parsnip, 10) : FakeGame.Stack("(O)390", 1));
            game.Crash();
        }

        for (var step = 0; step < Steps; step++)
        {
            if (game.Adapter is null)
            {
                var farm = Farms[random.Next(4) == 0 ? 1 : 0];
                log.Add($"load {farm}");
                await game.Load(farm);
            }
            else
            {
                var action = random.Next(16);
                switch (action)
                {
                    case 0:
                        log.Add("sell");
                        game.HeldSlot = random.Next(3);
                        game.Adapter.SellHeld();
                        break;
                    case 1:
                        log.Add("take back");
                        if (game.Adapter.SellBox.Count > 0)
                        {
                            game.Adapter.TakeBack(game.Adapter.SellBox[random.Next(game.Adapter.SellBox.Count)].Key);
                        }
                        break;
                    case 2:
                    case 3:
                        log.Add("order");
                        await game.Order();
                        break;
                    case 4:
                    case 5:
                        log.Add("open");
                        var before = game.CountOf(Parsnip);
                        game.Adapter.OpenParcels();
                        opened += game.CountOf(Parsnip) - before;
                        break;
                    case 6:
                    case 7:
                        log.Add("sleep");
                        await game.Sleep();
                        break;
                    case 8:
                        var written = random.Next(2) == 0;
                        log.Add($"crash while saving, written: {written}");
                        game.CrashWhileSaving(written);
                        break;
                    case 9 when midDaySaves:
                        log.Add("save mid-day");
                        game.SaveMidDay();
                        break;
                    case 10:
                        log.Add("quit");
                        await game.QuitToTitle();
                        break;
                    case 11:
                        log.Add("crash");
                        game.Crash();
                        break;
                    case 12:
                        log.Add("tick");
                        await game.Tick();
                        break;
                    case 13:
                        var minutes = random.Next(2) == 0 ? 1 : 7;
                        log.Add($"{minutes} minutes pass");
                        vault.Now += TimeSpan.FromMinutes(minutes);
                        break;
                    case 14:
                        var rough = random.Next(2) == 0;
                        log.Add(rough ? "the network turns bad" : "the network recovers");
                        vault.Faults = rough
                            ? _ => random.Next(6) switch { 0 => Fault.Offline, 1 => Fault.LoseAnswer, _ => Fault.None }
                            : _ => Fault.None;
                        break;
                    default:
                        // A purchase in the shop, out of the coins already earned.
                        log.Add("buy");
                        var had = vault.Held(Parsnip);
                        await game.Adapter.Buy("Parsnip", 1);
                        created += vault.Held(Parsnip) - had;
                        break;
                }
                game.Adapter?.Tick();
            }

            Check(Farms.Sum(f => Units(vault, game.OnDisk(f).Inventory, game.OnDisk(f).Data)), "on disk");
            if (game.FarmId is { } loaded)
            {
                var other = game.OnDisk(Farms.Single(f => f != loaded));
                Check(Units(vault, game.Inventory, game.Data) + Units(vault, other.Inventory, other.Data), "in play");
            }

            void Check(long inGame, string where)
            {
                var total = inGame + vault.Held(Parsnip) + vault.Sold.GetValueOrDefault(Parsnip);
                Assert.True(total <= created, $"seed {seed}: {total} parsnips {where}, but only {created} exist. Steps:\n{string.Join('\n', log)}");
            }
        }
        return (opened, vault.Sold.GetValueOrDefault(Parsnip), checkedPlay ? game.Report : "");
    }

    /// <summary>Parsnips a game state could still turn into something.</summary>
    private static long Units(StatefulVault vault, IReadOnlyList<SellCandidate> inventory, AdapterSaveData? data)
    {
        var used = vault.UsedKeys.ToHashSet();
        return inventory.Where(s => s.NativeItemId == Parsnip).Sum(s => (long)s.Quantity)
            // A boxed stack the vault already paid for is only waiting to be told so.
            + (data?.SellBox.Where(e => e.NativeItemId == Parsnip && !used.Contains(e.Key)).Sum(e => (long)e.Quantity) ?? 0)
            + (data?.Parcels?.Where(p => !p.Sealed).SelectMany(p => p.Items).Where(i => i.NativeItemId == Parsnip).Sum(i => i.Quantity) ?? 0);
    }
}
