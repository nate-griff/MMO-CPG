namespace MmoCpg.Stardew.Core;

/// <summary>
/// Mods that can save the farm during the day, beside which this one turns
/// itself off (PLAT-1). It relies on a farm being saved only overnight.
/// </summary>
/// <remarks>
/// The list is here and not in the default <c>config.json</c>, because that file
/// is written on the first run and would never pick up a later addition.
/// </remarks>
public static class MidDaySaveMods
{
    public static readonly IReadOnlyCollection<string> Ids = new[]
    {
        // Quick Save: saves on a key press and loads that save again mid-day.
        "DLX.QuickSave",
        // QuickSave Automated: makes Quick Save save on a timer.
        "tbonehunter.QuickSaveAutomated",
        // Multi Save Checkpoint: a key press runs the game's own save mid-day.
        "NoobSama101.MultiSaveCheckpoint",
        // Its other edition, which saves through Quick Save.
        "NoobSama101.MultiSaveCheckpointQuickSaveEdition",
        // Save Anywhere, and Save Anywhere Redux under the same id. Abandoned.
        "Omegasis.SaveAnywhere",
    };
}
