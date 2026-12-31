namespace MmoCpg.Stardew.Core;

/// <summary>
/// Co-op over the network. Each player links their own vault and keeps their own
/// sell box and parcels. A farmhand's are kept with their farmer, beside the
/// inventory they came from, and only the host's game writes that to disk. So a
/// farmhand's mod takes nothing as saved until the host's mod says the last
/// finished save holds it.
/// </summary>
public sealed partial class StardewAdapter
{
    private const string SplitScreenReason = "MMO CPG does not work in split screen.";
    private const string WaitingForHostReason = "Waiting for the host's game, which needs the MMO CPG mod too.";

    /// <summary>Ticks between a farmhand's questions while the host has not answered (five seconds).</summary>
    private const int AskEvery = 300;

    /// <summary>A farmhand's farm that waits for the host's first answer.</summary>
    private (string FarmId, AdapterSaveData? Data)? joining;
    private int ticksWaiting;

    /// <summary>The host's: why farmhands must stay off, or null.</summary>
    private string? hostOff;

    /// <summary>The host's: what the last finished save holds for each farmhand.</summary>
    private IReadOnlyDictionary<long, HostState> farmhandsSaved = new Dictionary<long, HostState>();
    private IReadOnlyDictionary<long, HostState> farmhandsSaving = new Dictionary<long, HostState>();

    private static readonly HostState NothingSaved = new(null, Array.Empty<string>(), Array.Empty<string>());

    /// <summary>
    /// The host's: a farmhand's mod asked what the last save holds. Sends
    /// nothing before a farm has loaded; the farmhand asks again.
    /// </summary>
    public void OnFarmhandAsked(long playerId)
    {
        if (this.game.IsFarmhand)
        {
            return;
        }
        if (this.game.IsSplitScreen)
        {
            this.game.SendHostState(playerId, NothingSaved with { OffReason = SplitScreenReason });
        }
        else if (this.hostOff is { } why)
        {
            this.game.SendHostState(playerId, NothingSaved with { OffReason = why });
        }
        else if (this.farm is not null)
        {
            this.game.SendHostState(playerId, this.farmhandsSaved.GetValueOrDefault(playerId, NothingSaved));
        }
    }

    /// <summary>
    /// A farmhand's: the host's mod said what the last finished save holds. True
    /// when something may now be sent, so <see cref="SyncAsync"/> should follow.
    /// </summary>
    public bool OnHostState(HostState state)
    {
        if (!this.game.IsFarmhand)
        {
            return false;
        }
        if (this.joining is { } waiting)
        {
            this.joining = null;
            if (state.OffReason is { } why)
            {
                this.inactiveReason = why;
                this.game.Tell(why);
                return false;
            }
            this.farm = this.LoadFarm(waiting.FarmId, waiting.Data, state);
            return true;
        }
        if (this.farm is not { } current || state.OffReason is not null)
        {
            return false;
        }
        current.Box.Confirm(state.SavedKeys);
        current.Delivery.Confirm(state.SavedSessions);
        return true;
    }

    private void ResetCoop()
    {
        this.joining = null;
        this.hostOff = null;
        this.farmhandsSaved = new Dictionary<long, HostState>();
        this.farmhandsSaving = new Dictionary<long, HostState>();
    }

    private void Join(string farmId, AdapterSaveData? data)
    {
        this.joining = (farmId, data);
        this.ticksWaiting = 0;
        this.inactiveReason = WaitingForHostReason;
        this.game.AskHost();
    }

    private void AskAgain()
    {
        if (this.joining is not null && ++this.ticksWaiting % AskEvery == 0)
        {
            this.game.AskHost();
        }
    }

    private void RefuseFarmhands(string modId)
    {
        if (!this.game.IsFarmhand)
        {
            this.hostOff = $"MMO CPG is off: the host's game has {modId}, which can save during the day.";
        }
    }

    /// <summary>What has just loaded came from disk, so all of it is saved.</summary>
    private void HostLoaded() => this.farmhandsSaved = this.ReadFarmhands();

    /// <summary>Read before the game writes, so that nothing counts as saved that the file lacks.</summary>
    private void HostSaving() => this.farmhandsSaving = this.ReadFarmhands();

    private void HostSaved()
    {
        this.farmhandsSaved = this.farmhandsSaving;
        if (this.game.IsSplitScreen)
        {
            return;
        }
        foreach (var (playerId, state) in this.farmhandsSaved)
        {
            this.game.SendHostState(playerId, state);
        }
    }

    private IReadOnlyDictionary<long, HostState> ReadFarmhands() =>
        this.game.FarmhandData().ToDictionary(
            farmhand => farmhand.Key,
            farmhand => new HostState(
                null,
                farmhand.Value.SellBox.Select(e => e.Key).ToList(),
                (farmhand.Value.Parcels ?? Array.Empty<ParcelData>()).Select(p => p.SessionId).ToList()));
}
