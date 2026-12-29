using System.Text.Json.Serialization;

namespace MmoCpg.Stardew.Core;

/// <summary>An answer that carries nothing but success.</summary>
public record VaultAck;

public record LinkCode(string Code, string ExpiresAt);

/// <summary>A token, the account it is for, and the address that issued it.</summary>
public record LinkGrant(string Token, string PlayerId, string BaseUrl);

public record ShopListing(string Category, string Subcategory, long SellPrice, long BuyPrice, string? NativeItemId);

public record VaultItem(string Id, string Category, string Subcategory, long Quantity, string OriginGame, string VaultState);

public record Wallet(long Balance);

/// <summary>Whether a listed mid-day save mod is still refused. Anything but false means it is.</summary>
public record ModSetting(string? Id, bool? Blocked);

/// <summary>The listed mods a vault's administrator has unblocked, and the address that said so.</summary>
public record ModAnswer(string BaseUrl, IReadOnlyList<string> Unblocked);

public record SessionItem(VaultItem Item, string NativeItemId);

/// <summary>A checkout session. <see cref="Items"/> is null on the answer to creating one.</summary>
public record VaultSession(string Id, string GameId, string Status, IReadOnlyList<SessionItem>? Items);

/// <summary>
/// One item in a heartbeat or a close. A null quantity is not sent: on a
/// heartbeat that leaves the item unchanged, but on a close it returns all of it
/// to the vault (CON-3).
/// </summary>
public record LiveItem(
    string ItemId,
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] long? Quantity = null,
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)] bool Unconfirmed = false);
