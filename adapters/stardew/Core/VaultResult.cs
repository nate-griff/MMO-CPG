namespace MmoCpg.Stardew.Core;

/// <summary>What a vault call came to.</summary>
public enum VaultOutcome
{
    Ok,
    /// <summary>202: a link code nobody has confirmed yet.</summary>
    Pending,
    /// <summary>400: the vault did nothing.</summary>
    Refused,
    /// <summary>404 or 410.</summary>
    NotFound,
    Conflict,
    Unauthorized,
    /// <summary>
    /// Anything else, including an answer that did not come from the vault. The
    /// vault may or may not have acted.
    /// </summary>
    NoAnswer,
}

/// <param name="Outcome">What happened.</param>
/// <param name="Value">Set on <see cref="VaultOutcome.Ok"/>, and on a conflict that names a session.</param>
/// <param name="Message">The vault's text for a refusal or conflict, if it sent any.</param>
public record VaultResult<T>(VaultOutcome Outcome, T? Value, string? Message = null);
