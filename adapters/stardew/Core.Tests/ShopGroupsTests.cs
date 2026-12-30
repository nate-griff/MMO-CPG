using Xunit;

namespace MmoCpg.Stardew.Core.Tests;

public sealed class ShopGroupsTests
{
    private static ShopListing Listing(string? nativeItemId) => new("Material", "Any", 1, 2, nativeItemId);

    [Theory]
    [InlineData("(O)24", "Crops")]
    [InlineData("(O)613", "Fruit")]
    [InlineData("(O)404", "Forage")]
    [InlineData("(O)139", "Fish")]
    [InlineData("(O)176", "Animal goods")]
    [InlineData("(O)386", "Mining")]
    [InlineData("(O)388", "Building")]
    [InlineData("(O)472", "Seeds")]
    [InlineData("(O)999999", ShopGroups.Other)]
    [InlineData("24", ShopGroups.Other)]
    public void AnItemIsInItsGroup(string nativeItemId, string group) => Assert.Equal(group, ShopGroups.Of(nativeItemId));

    [Fact]
    public void OnlyGroupsWithSomethingForSaleAreOffered()
    {
        var shop = new[] { Listing("(O)472"), Listing("(O)24"), Listing("mod:thing"), Listing(null) };

        Assert.Equal(new[] { "Crops", "Seeds", ShopGroups.Other }, ShopGroups.Present(shop));
    }

    [Fact]
    public void SteppingGoesRoundThroughEverything()
    {
        var shop = new[] { Listing("(O)24"), Listing("(O)472") };

        Assert.Equal("Crops", ShopGroups.Step(shop, null, 1));
        Assert.Equal("Seeds", ShopGroups.Step(shop, "Crops", 1));
        Assert.Null(ShopGroups.Step(shop, "Seeds", 1));
        Assert.Equal("Seeds", ShopGroups.Step(shop, null, -1));
        // A group that has left the price list is treated as everything.
        Assert.Equal("Crops", ShopGroups.Step(shop, "Fish", 1));
        Assert.Null(ShopGroups.Step(Array.Empty<ShopListing>(), null, 1));
    }
}
