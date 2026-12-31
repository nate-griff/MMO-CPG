namespace MmoCpg.Stardew.Core;

/// <summary>
/// Everything the adapter needs from the game. The mod implements it with SMAPI,
/// and the tests with a fake. Call every member on the game thread only.
/// </summary>
public interface IGameWorld
{
    /// <summary>True in split screen, which the mod does not support.</summary>
    bool IsSplitScreen { get; }

    /// <summary>True when this player has joined another player's farm over the network.</summary>
    bool IsFarmhand { get; }

    /// <summary>
    /// The host only: what the mod keeps for each farmhand of the loaded farm,
    /// as the game holds it now, by player id.
    /// </summary>
    IReadOnlyDictionary<long, AdapterSaveData> FarmhandData();

    /// <summary>A farmhand only: asks the host's mod what the last finished save holds.</summary>
    void AskHost();

    /// <summary>The host only: tells one farmhand's mod what the last finished save holds.</summary>
    void SendHostState(long playerId, HostState state);

    /// <summary>The stack in the selected toolbar slot, or null.</summary>
    SellCandidate? Held();

    /// <summary>
    /// Removes the held stack, if it is still that one, and reads the inventory
    /// back. False when nothing was removed (PLAT-3).
    /// </summary>
    bool TryTakeHeld(SellCandidate expected);

    /// <summary>The stack in an inventory slot, or null where the slot is empty or does not exist.</summary>
    SellCandidate? At(int slot);

    /// <summary>
    /// Removes the stack in a slot, if it is still that one, and reads the
    /// inventory back. False when nothing was removed (PLAT-3).
    /// </summary>
    bool TryTake(int slot, SellCandidate expected);

    /// <summary>Gives items and returns how many arrived, read back from the inventory.</summary>
    int Give(string nativeItemId, int quantity);

    /// <summary>How many of an item the inventory holds.</summary>
    int CountOf(string nativeItemId);

    /// <summary>
    /// Puts the adapter's data into the game being played. It reaches disk with
    /// the game's next save, and is gone if the player quits first.
    /// </summary>
    void WriteSaveData(AdapterSaveData data);

    /// <summary>Stores the vault address and link outside every save (AUTH-3).</summary>
    void WriteSettings(VaultSettings settings);

    /// <summary>
    /// Shows a link code, to stay on screen until the player has read it. It is
    /// not to be logged (AUTH-2).
    /// </summary>
    void ShowLinkCode(string code);

    /// <summary>Shows the player a short message.</summary>
    void Tell(string message);
}

/// <summary>What the host's mod tells a farmhand's.</summary>
/// <param name="OffReason">Why the farmhand's mod must stay off on this farm, or null.</param>
/// <param name="SavedKeys">The farmhand's sell box keys that the last finished save holds.</param>
/// <param name="SavedSessions">The farmhand's parcels that the last finished save holds, by checkout session.</param>
public record HostState(string? OffReason, IReadOnlyList<string> SavedKeys, IReadOnlyList<string> SavedSessions);

/// <summary>What the adapter keeps inside a save: with the farm for the host, with the farmer for a farmhand.</summary>
public record AdapterSaveData(IReadOnlyList<SellEntry> SellBox, IReadOnlyList<ParcelData>? Parcels = null);
