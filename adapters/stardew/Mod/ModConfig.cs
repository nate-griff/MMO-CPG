using StardewModdingAPI;

namespace MmoCpg.Stardew;

/// <summary>The mod's <c>config.json</c>.</summary>
public sealed class ModConfig
{
    /// <summary>Where the vault is (NET-1).</summary>
    public string VaultUrl { get; set; } = "http://localhost:8080";

    /// <summary>Opens the mod's menu.</summary>
    public SButton MenuKey { get; set; } = SButton.F8;

    /// <summary>
    /// Ids of mods that save during the day, beside which this mod turns itself
    /// off (PLAT-1). Which mods belong here is not decided, so it starts empty.
    /// </summary>
    public List<string> RefuseBesideMods { get; set; } = new();

    /// <summary>
    /// Watches play and writes a PASS or FAIL report of the hand-run checks. On
    /// while the mod is a test build.
    /// </summary>
    public bool Checker { get; set; } = true;
}
