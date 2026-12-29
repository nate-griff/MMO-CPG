namespace MmoCpg.Stardew.Core;

/// <summary>
/// Everything the adapter needs from the game. The mod implements it with SMAPI,
/// and the tests with a fake. Call every member on the game thread only.
/// </summary>
public interface IGameWorld
{
    /// <summary>True in multiplayer and split-screen, which this version does not support.</summary>
    bool IsMultiplayer { get; }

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

/// <summary>What the adapter keeps inside a save.</summary>
public record AdapterSaveData(IReadOnlyList<SellEntry> SellBox, IReadOnlyList<ParcelData>? Parcels = null);
