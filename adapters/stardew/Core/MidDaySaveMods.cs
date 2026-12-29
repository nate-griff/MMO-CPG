namespace MmoCpg.Stardew.Core;

/// <summary>A mod that can save the farm during the day.</summary>
/// <param name="Id">Its SMAPI id. Compare without regard to case.</param>
/// <param name="Name">The name players know it by.</param>
/// <param name="Reason">One line on how it saves during the day, fit to show a player.</param>
public sealed record MidDaySaveMod(string Id, string Name, string Reason);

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
    public static readonly IReadOnlyList<MidDaySaveMod> All = new MidDaySaveMod[]
    {
        new("DLX.QuickSave", "Quick Save",
            "Saves during the day on a key press, and can load that save again."),
        new("tbonehunter.QuickSaveAutomated", "QuickSave Automated",
            "Makes Quick Save save on a timer during the day."),
        new("NoobSama101.MultiSaveCheckpoint", "Multi Save Checkpoint (Standard)",
            "Runs the game's own save during the day on a key press."),
        new("NoobSama101.MultiSaveCheckpointQuickSaveEdition", "Multi Save Checkpoint (QuickSave Edition)",
            "Makes checkpoints with Quick Save, which saves during the day."),
        new("Omegasis.SaveAnywhere", "Save Anywhere (and Redux)",
            "Saves at almost any time without going to bed."),
    };
}
