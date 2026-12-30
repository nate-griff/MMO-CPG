namespace MmoCpg.Stardew.Core;

/// <summary>
/// The groups the in-game shop is browsed by. An item the mod does not know, such
/// as one a vault's administrator added, is in <see cref="Other"/>.
/// </summary>
public static class ShopGroups
{
    public const string Other = "Other";

    /// <summary>The object ids of each group, without their "(O)".</summary>
    private static readonly Dictionary<string, string> Ids = new()
    {
        ["Crops"] =
            "24 190 192 284 Carrot 262 276 188 248 250 271 433 256 264 266 304 270 SummerSquash 830 272 274 " +
            "300 278 280 Broccoli ",
        ["Fruit"] =
            "252 400 254 258 260 268 282 398 Powdermelon 454 90 832 613 634 635 636 637 638 91 834 88 296 410 " +
            "396 406 414 ",
        ["Forage"] =
            "16 18 20 22 399 402 408 283 418 412 416 78 404 420 257 281 422 829 259 393 397 392 394 ",
        ["Fish"] =
            "129 131 147 145 137 700 142 141 702 132 136 138 146 706 701 708 151 150 705 156 154 734 164 Goby " +
            "140 144 267 130 148 699 704 707 796 269 798 837 838 143 149 158 698 155 161 165 795 799 836 162 " +
            "800 139 128 715 716 717 720 721 722 372 718 719 723 152 153 157 ",
        ["Animal goods"] =
            "176 180 174 182 442 305 184 186 436 438 440 444 446 430 ",
        ["Mining"] =
            "382 378 380 384 386 334 335 336 337 338 80 86 84 82 66 68 62 70 64 60 72 ",
        ["Building"] =
            "388 390 709 771 92 330 ",
        ["Seeds"] =
            "472 473 474 475 CarrotSeeds 476 477 478 745 273 480 481 482 484 485 486 487 302 " +
            "SummerSquashSeeds 831 488 489 299 491 492 493 494 301 BroccoliSeeds PowdermelonSeeds 802 833 483 " +
            "479 490 628 629 630 631 632 633 69 835 ",
    };

    private static readonly Dictionary<string, string> ById = Ids
        .SelectMany(group => group.Value
            .Split(' ', StringSplitOptions.RemoveEmptyEntries)
            .Select(id => (Id: "(O)" + id, Name: group.Key)))
        .ToDictionary(pair => pair.Id, pair => pair.Name);

    /// <summary>Every group, in the order the menu offers them.</summary>
    public static IReadOnlyList<string> Names { get; } =
        new[] { "Crops", "Fruit", "Forage", "Fish", "Animal goods", "Mining", "Building", "Seeds", Other };

    public static string Of(string nativeItemId) => ById.GetValueOrDefault(nativeItemId, Other);

    /// <summary>The groups that have something in this price list, in menu order.</summary>
    public static IReadOnlyList<string> Present(IReadOnlyList<ShopListing> shop)
    {
        var found = shop.Where(l => l.NativeItemId is not null).Select(l => Of(l.NativeItemId!)).ToHashSet();
        return Names.Where(found.Contains).ToList();
    }

    /// <summary>
    /// The group after or before this one among those in the price list, going
    /// round. Null stands for everything, and sits between the last and the first.
    /// </summary>
    public static string? Step(IReadOnlyList<ShopListing> shop, string? group, int by)
    {
        var choices = new List<string?> { null };
        choices.AddRange(Present(shop));
        var at = Math.Max(0, choices.IndexOf(group));
        return choices[(((at + by) % choices.Count) + choices.Count) % choices.Count];
    }
}
