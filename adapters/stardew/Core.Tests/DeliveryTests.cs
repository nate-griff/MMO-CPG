using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

public sealed class DeliveryTests : IDisposable
{
    private const string Parsnip = "(O)24";
    private const string Farm = "Farm_1";

    private static readonly VaultIdentity Me = new("https://vault.example", "player-1");

    private readonly StatefulVault vault = new();
    private readonly string folder = Directory.CreateTempSubdirectory("mmocpg").FullName;
    private readonly DeliveryStore store;
    private readonly string itemId;
    private VaultIdentity? linked = Me;

    public DeliveryTests()
    {
        this.store = new DeliveryStore(Path.Combine(this.folder, "deliveries.json"));
        this.itemId = this.vault.AddItem(Parsnip, 5).Id;
    }

    public void Dispose() => Directory.Delete(this.folder, recursive: true);

    private DeliveryMachine Load(IReadOnlyList<ParcelData>? saved = null, string farm = Farm) =>
        new(this.vault, () => this.linked, this.store, farm, saved, () => this.vault.Now);

    private Task<OrderOutcome> Order(DeliveryMachine machine) => machine.StartAsync(new[] { this.itemId });

    /// <summary>Sleeps, and returns what the save file then holds.</summary>
    private static async Task<IReadOnlyList<ParcelData>> Sleep(DeliveryMachine machine)
    {
        var onDisk = machine.OnSaving();
        await machine.OnSavedAsync();
        return onDisk;
    }

    private static int Open(DeliveryMachine machine) => machine.Open((_, quantity) => quantity);

    private void Fail(string call, Fault fault) => this.vault.Faults = name => name == call ? fault : Fault.None;

    private void Heal() => this.vault.Faults = _ => Fault.None;

    private void AssertReturned()
    {
        Assert.Equal("Stored", this.vault.Stored(this.itemId).State);
        Assert.Equal(5, this.vault.Stored(this.itemId).Quantity);
    }

    private static List<DeliveryNews> News(DeliveryMachine machine)
    {
        var all = new List<DeliveryNews>();
        while (machine.TryTakeNews(out var news))
        {
            all.Add(news);
        }
        return all;
    }

    [Fact]
    public async Task AParcelOpensOnlyAfterTheSaveAndTheVaultAgree()
    {
        var machine = this.Load();

        Assert.Equal(OrderOutcome.Ordered, await this.Order(machine));
        Assert.Empty(machine.Parcels);
        Assert.Equal(0, Open(machine));

        var onDisk = machine.OnSaving();
        Assert.True(onDisk.Single().Sealed);
        Assert.Equal("CheckedOut", this.vault.Stored(this.itemId).State);
        Assert.Equal(0, Open(machine));

        await machine.OnSavedAsync();

        Assert.Equal("Consumed", this.vault.Stored(this.itemId).State);
        Assert.Equal(new[] { DeliveryNews.Arrived }, News(machine));
        Assert.Equal(5, Open(machine));
        Assert.Empty(machine.Parcels);
    }

    [Theory]
    [InlineData("Claim", Fault.Offline)]
    [InlineData("Claim", Fault.LoseAnswer)]
    [InlineData("GetSession", Fault.Offline)]
    [InlineData("Heartbeat", Fault.Offline)]
    public async Task NothingIsGivenUnlessTheClaimAndFirstHeartbeatSucceed(string call, Fault fault)
    {
        var machine = this.Load();
        this.Fail(call, fault);

        Assert.Equal(OrderOutcome.NoAnswer, await this.Order(machine));
        this.Heal();
        await Sleep(machine);

        Assert.Empty(machine.Parcels);
        this.AssertReturned();
    }

    [Fact]
    public async Task QuitBeforeTheSaveReturnsEverything()
    {
        var machine = this.Load();
        await this.Order(machine);

        await machine.CloseAsync();

        this.AssertReturned();
    }

    [Fact]
    public async Task ACrashBeforeTheSaveReturnsEverythingWhenTheSameFarmLoads()
    {
        await this.Order(this.Load());

        await this.Load(farm: "Other_2").ResumeAsync();
        Assert.Equal("CheckedOut", this.vault.Stored(this.itemId).State);

        await this.Load().ResumeAsync();

        this.AssertReturned();
    }

    [Fact]
    public async Task ACrashAfterTheSaveSettlesWhenTheFarmLoadsAgain()
    {
        var machine = this.Load();
        await this.Order(machine);
        var onDisk = machine.OnSaving();

        var reloaded = this.Load(onDisk);
        await reloaded.ResumeAsync();

        Assert.Equal("Consumed", this.vault.Stored(this.itemId).State);
        Assert.Equal(5, Open(reloaded));
    }

    [Fact]
    public async Task AnotherFarmLeavesTheDeliveryAlone()
    {
        await this.Order(this.Load());
        this.vault.Calls.Clear();
        var other = this.Load(farm: "Other_2");

        await other.ResumeAsync();
        await other.HeartbeatAsync();

        Assert.Empty(this.vault.Calls);
        Assert.Equal(OrderOutcome.OnAnotherFarm, await this.Order(other));
    }

    [Fact]
    public async Task ASilentDeliveryMakesNoParcelAndComesBack()
    {
        var machine = this.Load();
        await this.Order(machine);
        this.vault.Now += TimeSpan.FromMinutes(6);

        var onDisk = await Sleep(machine);

        Assert.Empty(onDisk);
        this.AssertReturned();
        Assert.Contains(DeliveryNews.Cancelled, News(machine));
    }

    [Fact]
    public async Task HeartbeatsKeepADeliveryAliveThroughALongDay()
    {
        var machine = this.Load();
        await this.Order(machine);
        for (var minute = 0; minute < 30; minute++)
        {
            this.vault.Now += TimeSpan.FromMinutes(1);
            await machine.HeartbeatAsync();
        }

        await Sleep(machine);

        Assert.Equal(5, Open(machine));
    }

    [Fact]
    public async Task AVaultThatSaysTheSessionIsGoneCancelsTheDelivery()
    {
        var machine = this.Load();
        await this.Order(machine);
        this.vault.Sessions.Single().Status = "Abandoned";
        this.vault.Stored(this.itemId).State = "Locked";

        await machine.HeartbeatAsync();
        var onDisk = await Sleep(machine);

        Assert.Empty(onDisk);
        this.AssertReturned();
    }

    [Fact]
    public async Task AbandonedSessionDiscardsTheParcelWithoutReportingZero()
    {
        var machine = this.Load();
        await this.Order(machine);
        var onDisk = machine.OnSaving();
        this.vault.Now += TimeSpan.FromMinutes(6);

        var reloaded = this.Load(onDisk);
        await reloaded.ResumeAsync();

        Assert.Empty(reloaded.Parcels);
        Assert.DoesNotContain("Reconcile", this.vault.Calls);
        this.AssertReturned();
    }

    [Theory]
    [InlineData("GetSession", Fault.Offline)]
    [InlineData("Heartbeat", Fault.Offline)]
    [InlineData("Reconcile", Fault.Offline)]
    [InlineData("Reconcile", Fault.LoseAnswer)]
    public async Task NoAnswerKeepsTheParcelSealedUntilARetry(string call, Fault fault)
    {
        var machine = this.Load();
        await this.Order(machine);
        this.Fail(call, fault);

        await Sleep(machine);

        Assert.True(machine.Parcels.Single().Sealed);
        Assert.Equal(0, Open(machine));

        this.Heal();
        await machine.ResumeAsync();

        Assert.Equal(5, Open(machine));
        Assert.Equal(0, this.vault.Held(Parsnip));
    }

    [Fact]
    public async Task QuitAfterTheUnsealBeforeTheNextSaveUnsealsAgain()
    {
        var machine = this.Load();
        await this.Order(machine);
        var onDisk = await Sleep(machine);
        Open(machine);

        var reloaded = this.Load(onDisk);
        await reloaded.ResumeAsync();

        Assert.Equal(5, Open(reloaded));
    }

    [Fact]
    public async Task AfterAFullReturnAnOlderParcelNeverOpens()
    {
        var machine = this.Load();
        await this.Order(machine);
        var onDisk = machine.OnSaving();

        // An older save without the parcel loads and sends everything back.
        await this.Load().ResumeAsync();
        this.AssertReturned();

        var later = this.Load(onDisk);
        await later.ResumeAsync();

        Assert.Empty(later.Parcels);
        Assert.Equal(0, Open(later));
        this.AssertReturned();
    }

    [Fact]
    public async Task AFullReturnWhoseAnswerWasLostStillSealsTheParcelOut()
    {
        var machine = this.Load();
        await this.Order(machine);
        var onDisk = machine.OnSaving();
        this.Fail("ReconcileAll", Fault.LoseAnswer);
        await this.Load().ResumeAsync();
        this.Heal();

        var later = this.Load(onDisk);
        await later.ResumeAsync();

        Assert.Equal(0, Open(later));
        this.AssertReturned();
    }

    [Fact]
    public async Task AParcelWithoutItsRecordStaysSealed()
    {
        var machine = this.Load();
        await this.Order(machine);
        var onDisk = machine.OnSaving();
        File.Delete(Path.Combine(this.folder, "deliveries.json"));

        var elsewhere = this.Load(onDisk);
        await elsewhere.ResumeAsync();

        Assert.True(elsewhere.Parcels.Single().Sealed);
    }

    [Fact]
    public async Task ACheckoutMadeOnTheDashboardIsClaimed()
    {
        await this.vault.CreateSession(new[] { this.itemId });
        var machine = this.Load();

        Assert.Equal(OrderOutcome.Ordered, await machine.StartAsync(Array.Empty<string>()));
        await Sleep(machine);

        Assert.Equal(5, Open(machine));
    }

    [Fact]
    public async Task ASecondOrderTheSameDayDoesNotClaimAgain()
    {
        var machine = this.Load();
        await this.Order(machine);

        Assert.Equal(OrderOutcome.AlreadyOnItsWay, await this.Order(machine));
        Assert.Single(this.vault.Calls, "Claim");
    }

    [Fact]
    public async Task ACheckoutAnotherGameClaimedSaysSoEachTime()
    {
        var open = (await this.vault.CreateSession(new[] { this.itemId })).Value!;
        await this.vault.Claim(open.Id, "their-claim");
        var machine = this.Load();

        Assert.Equal(OrderOutcome.HeldElsewhere, await this.Order(machine));
        Assert.Equal(OrderOutcome.HeldElsewhere, await this.Order(machine));
    }

    /// <summary>Saved but not yet reported, with a vault that has since abandoned the session.</summary>
    private async Task<(DeliveryMachine, IReadOnlyList<ParcelData>)> SavedAndAbandoned()
    {
        var machine = this.Load();
        await this.Order(machine);
        var onDisk = machine.OnSaving();
        machine.CompleteSave();
        this.vault.Now += TimeSpan.FromMinutes(7);
        return (machine, onDisk);
    }

    [Theory]
    [InlineData(0, 1)]
    [InlineData(1, 0)]
    public async Task ACheckStillOutAfterQuitAndReloadNeverCopies(int first, int second)
    {
        var (old, onDisk) = await this.SavedAndAbandoned();
        this.vault.HoldCalls = "GetSession";
        var checking = old.ResumeAsync();
        var closing = old.CloseAsync();
        var machine = this.Load(onDisk);
        var checks = new[] { checking, machine.ResumeAsync() };
        this.vault.HoldCalls = null;

        this.vault.HeldCalls[first]();
        await checks[first];
        this.vault.HeldCalls[second]();
        await checks[second];
        await closing;

        Assert.Empty(machine.Parcels);
        this.AssertReturned();
    }

    [Fact]
    public async Task AParcelSentBackWhileItsReportWasOutNeverOpens()
    {
        var (machine, _) = await this.SavedAndAbandoned();
        this.vault.HoldCalls = "GetSession";
        var checking = machine.ResumeAsync();
        this.vault.HoldCalls = null;
        var record = this.store.All().Single();
        this.store.TrySave(record with { FullReturnSent = true });
        await this.vault.Reconcile(record.SessionId, record.ClaimId, Array.Empty<LiveItem>());

        this.vault.HeldCalls[0]();
        await checking;

        Assert.Empty(machine.Parcels);
        Assert.True(this.store.All().Single().FullReturnSent);
        this.AssertReturned();
    }

    [Fact]
    public async Task OnlyWhatFitsIsTakenFromAParcel()
    {
        var machine = this.Load();
        await this.Order(machine);
        await Sleep(machine);

        Assert.Equal(2, machine.Open((_, _) => 2));
        Assert.Equal(3, machine.Parcels.Single().Items.Single().Quantity);
        Assert.Equal(3, Open(machine));
    }

    [Fact]
    public async Task NothingIsClaimedWhenItCannotBeWrittenDown()
    {
        var unwritable = new DeliveryStore(this.folder);
        var machine = new DeliveryMachine(this.vault, () => this.linked, unwritable, Farm);

        Assert.Equal(OrderOutcome.NotRecorded, await this.Order(machine));
        Assert.DoesNotContain("Claim", this.vault.Calls);
    }

    [Fact]
    public async Task AnotherAccountIsSentNothing()
    {
        var machine = this.Load();
        await this.Order(machine);
        var onDisk = machine.OnSaving();
        this.linked = new VaultIdentity("https://vault.example", "player-2");
        this.vault.Calls.Clear();

        await this.Load(onDisk).ResumeAsync();

        Assert.Empty(this.vault.Calls);
    }

    [Fact]
    public void TheStoreKeepsRecordsAndLeavesAnUnreadableFileAlone()
    {
        var path = Path.Combine(this.folder, "records.json");
        var record = new DeliveryRecord("s", "c", Farm, Me);

        Assert.True(new DeliveryStore(path).TrySave(record));
        Assert.Equal(record, new DeliveryStore(path).Find("s"));

        File.WriteAllText(path, "{ not json");
        Assert.False(new DeliveryStore(path).TrySave(record));
        Assert.Equal("{ not json", File.ReadAllText(path));
    }
}
