using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

public class SellOutboxTests
{
    private static readonly VaultIdentity Me = new("https://vault.example", "player-1");

    private readonly StatefulVault vault = new();
    private VaultIdentity? linked = Me;

    private static SellCandidate Parsnips(int quantity = 5) => new("(O)24", quantity, 0, false, false, false);

    private SellEntry Add(SellOutbox box, SellCandidate? candidate = null)
    {
        Assert.True(box.TryAdd(candidate ?? Parsnips(), this.vault.Shop, this.linked, out var entry, out var refusal), refusal);
        return entry!;
    }

    private static void Save(SellOutbox box)
    {
        box.BeginSave();
        box.CompleteSave();
    }

    private Task<SellReport> Flush(SellOutbox box) => box.FlushAsync(this.vault, () => this.linked);

    public static IEnumerable<object[]> Unsellable() => new[]
    {
        new object[] { Parsnips() with { Quality = 1 } },
        new object[] { Parsnips() with { HasModData = true } },
        new object[] { Parsnips() with { HasCustomName = true } },
        new object[] { Parsnips() with { IsPreserved = true } },
        new object[] { Parsnips() with { NativeItemId = "(O)72" } },
        new object[] { Parsnips() with { Quantity = 0 } },
    };

    [Theory]
    [MemberData(nameof(Unsellable))]
    public void RefusesWhatTheVaultCannotKeepOrDoesNotBuy(object candidate)
    {
        var box = new SellOutbox();

        Assert.False(box.TryAdd((SellCandidate)candidate, this.vault.Shop, Me, out var entry, out var refusal));
        Assert.Null(entry);
        Assert.NotNull(refusal);
        Assert.Empty(box.Entries);
    }

    [Fact]
    public void RefusesAListingThatPaysNothing()
    {
        this.vault.Shop[0] = this.vault.Shop[0] with { SellPrice = 0 };

        Assert.False(new SellOutbox().TryAdd(Parsnips(), this.vault.Shop, Me, out _, out _));
    }

    [Fact]
    public void RefusesWithoutALinkedAccount()
    {
        Assert.False(new SellOutbox().TryAdd(Parsnips(), this.vault.Shop, null, out _, out _));
    }

    [Fact]
    public void EachStackGetsItsOwnKey()
    {
        var box = new SellOutbox();
        var (first, second) = (this.Add(box), this.Add(box));

        Assert.Matches("^[0-9a-f]{32}$", first.Key);
        Assert.NotEqual(first.Key, second.Key);
    }

    [Fact]
    public async Task NothingIsSentUntilASaveHoldsIt()
    {
        var box = new SellOutbox();
        this.Add(box);

        await this.Flush(box);
        box.BeginSave();
        await this.Flush(box);

        Assert.DoesNotContain("SellDirect", this.vault.Calls);

        box.CompleteSave();
        var report = await this.Flush(box);

        Assert.Equal(new SellReport(1, 10, 0), report);
        Assert.Empty(box.Entries);
    }

    [Fact]
    public async Task AStackAddedDuringTheSaveWaitsForTheNextOne()
    {
        var box = new SellOutbox();
        box.BeginSave();
        this.Add(box);
        box.CompleteSave();

        await this.Flush(box);

        Assert.DoesNotContain("SellDirect", this.vault.Calls);
    }

    [Fact]
    public void AStackCanBeTakenBackOnlyUntilItIsSaved()
    {
        var box = new SellOutbox();
        var entry = this.Add(box);
        var given = new List<(string, int)>();
        int Give(string id, int quantity)
        {
            given.Add((id, quantity));
            return quantity;
        }

        Assert.True(box.CanTakeBack(entry.Key));
        var saved = this.Add(box);
        Assert.Equal(5, box.Return(entry.Key, Give));
        Save(box);

        Assert.False(box.CanTakeBack(saved.Key));
        Assert.Equal(0, box.Return(saved.Key, Give));
        Assert.Equal(new[] { ("(O)24", 5) }, given);
        Assert.Equal(saved, box.Entries.Single());
    }

    [Fact]
    public void WhatDoesNotFitStaysInTheBoxUnderANewKey()
    {
        var box = new SellOutbox();
        var entry = this.Add(box);

        Assert.Equal(2, box.Return(entry.Key, (_, _) => 2));

        var left = box.Entries.Single();
        Assert.Equal(3, left.Quantity);
        Assert.NotEqual(entry.Key, left.Key);
    }

    [Fact]
    public async Task ARefusedStackGoesBackAndIsNeverSentAgain()
    {
        var box = new SellOutbox();
        var entry = this.Add(box);
        Save(box);
        this.vault.Shop.RemoveAt(0);

        var report = await this.Flush(box);
        await this.Flush(box);

        Assert.Equal(1, report.Refused);
        Assert.True(box.Entries.Single().Refused);
        Assert.Single(this.vault.Calls, "SellDirect");
        Assert.Equal(5, box.Return(entry.Key, (_, quantity) => quantity));
        Assert.Empty(box.Entries);
    }

    [Theory]
    [InlineData(VaultOutcome.NoAnswer)]
    [InlineData(VaultOutcome.Conflict)]
    public async Task AnUnclearAnswerKeepsTheStackAndItsKey(VaultOutcome outcome)
    {
        var box = new SellOutbox();
        var entry = this.Add(box);
        Save(box);
        if (outcome == VaultOutcome.NoAnswer)
        {
            this.vault.Faults = name => name == "SellDirect" ? Fault.Offline : Fault.None;
        }
        else
        {
            await this.vault.SellDirect("(O)192", 1, entry.Key);
        }

        await this.Flush(box);

        Assert.Equal(entry, box.Entries.Single());
        Assert.False(box.CanTakeBack(entry.Key));
    }

    [Fact]
    public async Task ALostAnswerIsPaidOnce()
    {
        var box = new SellOutbox();
        this.Add(box);
        Save(box);
        this.vault.Faults = name => name == "SellDirect" ? Fault.LoseAnswer : Fault.None;
        await this.Flush(box);
        this.vault.Faults = _ => Fault.None;

        await this.Flush(box);

        Assert.Equal(10, this.vault.Coins);
        Assert.Empty(box.Entries);
    }

    [Fact]
    public async Task AReloadedOlderBoxSendsTheSameKeyAndIsPaidOnce()
    {
        var box = new SellOutbox();
        this.Add(box);
        Save(box);
        var onDisk = box.Entries;
        await this.Flush(box);

        await this.Flush(new SellOutbox(onDisk));

        Assert.Equal(10, this.vault.Coins);
        Assert.Equal(5, this.vault.Sold["(O)24"]);
    }

    [Fact]
    public async Task AVaultWithoutRequestKeysIsSentNothing()
    {
        var box = new SellOutbox();
        this.Add(box);
        Save(box);
        this.vault.KeysSupported = false;

        var report = await this.Flush(box);

        Assert.True(report.VaultTooOld);
        Assert.DoesNotContain("SellDirect", this.vault.Calls);
        Assert.Single(box.Entries);
    }

    [Fact]
    public async Task AnUnreachableVaultIsNotCalledTooOld()
    {
        var box = new SellOutbox();
        this.Add(box);
        Save(box);
        this.vault.Faults = _ => Fault.Offline;

        Assert.False((await this.Flush(box)).VaultTooOld);
    }

    [Theory]
    [InlineData("https://vault.example", "player-2")]
    [InlineData("https://other.example", "player-1")]
    [InlineData(null, null)]
    public async Task AStackIsSentOnlyToTheAccountItWasBoxedFor(string? url, string? player)
    {
        var box = new SellOutbox();
        this.Add(box);
        Save(box);
        this.linked = url is null ? null : new VaultIdentity(url, player!);

        await this.Flush(box);

        Assert.Empty(this.vault.Calls);
        Assert.Single(box.Entries);
    }

    [Fact]
    public async Task ARelinkDuringAFlushStopsTheRest()
    {
        var box = new SellOutbox();
        this.Add(box);
        this.Add(box);
        Save(box);
        this.vault.OnCall = name =>
        {
            if (name == "SellDirect")
            {
                this.linked = new VaultIdentity("https://vault.example", "player-2");
            }
        };

        await this.Flush(box);

        Assert.Single(this.vault.Calls, "SellDirect");
        Assert.Single(box.Entries);
    }
}
