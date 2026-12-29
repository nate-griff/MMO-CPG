namespace MmoCpg.Stardew.Core;

/// <summary>
/// The vault address and the link to it. The mod keeps this in SMAPI's global
/// data, never in a save (AUTH-3).
/// </summary>
public class VaultSettings
{
    public string BaseUrl { get; set; } = "http://localhost:8080";
    public string? Token { get; set; }

    /// <summary>The address <see cref="Token"/> was issued by.</summary>
    public string? TokenBaseUrl { get; set; }

    public string? PlayerId { get; set; }

    /// <summary>
    /// The last answer about unblocked mods, kept so that it still holds while
    /// the vault cannot be reached.
    /// </summary>
    public ModAnswer? Mods { get; set; }

    /// <summary>Warn the player before they link when this is true (AUTH-5).</summary>
    public bool SendsUnencrypted => VaultAddress.SendsUnencrypted(BaseUrl);

    /// <summary>The linked account, or null when there is none for the current address.</summary>
    public VaultIdentity? Identity =>
        Token is not null && PlayerId is not null && VaultAddress.Same(BaseUrl, TokenBaseUrl)
            ? new VaultIdentity(BaseUrl, PlayerId)
            : null;

    /// <summary>
    /// Whether the vault at the current address has unblocked this mod. Never
    /// having heard from that vault means no.
    /// </summary>
    public bool IsUnblocked(string modId) =>
        Mods is { } answer && VaultAddress.Same(BaseUrl, answer.BaseUrl)
        && answer.Unblocked.Contains(modId, StringComparer.OrdinalIgnoreCase);

    public void Link(LinkGrant grant)
    {
        Token = grant.Token;
        TokenBaseUrl = grant.BaseUrl;
        PlayerId = grant.PlayerId;
    }

    /// <summary>
    /// Forgets a token that belongs to another address, however the address
    /// came to change (AUTH-4). Changing the address back does not restore it.
    /// </summary>
    public void DropStaleToken()
    {
        if (Token is not null && !VaultAddress.Same(BaseUrl, TokenBaseUrl))
        {
            Token = null;
            TokenBaseUrl = null;
            PlayerId = null;
        }
    }
}

/// <summary>
/// Which vault and which account something was made with. Sale entries and
/// delivery records keep one, and are sent only while it still matches, so that
/// nothing waiting for one account is ever sent to another.
/// </summary>
public record VaultIdentity(string BaseUrl, string PlayerId)
{
    public bool Matches(VaultIdentity? other) =>
        other is not null && PlayerId == other.PlayerId && VaultAddress.Same(BaseUrl, other.BaseUrl);
}
