using System.Net;

namespace MmoCpg.Stardew.Core;

/// <summary>Rules about vault addresses. They match the Minecraft adapter's.</summary>
public static class VaultAddress
{
    /// <summary>
    /// Whether two base URLs name the same vault. Scheme and host ignore case,
    /// and a default port or a trailing slash makes no difference.
    /// </summary>
    public static bool Same(string? first, string? second) =>
        first is not null && second is not null && Normalise(first) == Normalise(second);

    /// <summary>Whether requests to this URL cross a network unencrypted: plain http to another machine.</summary>
    public static bool SendsUnencrypted(string? url)
    {
        if (!Uri.TryCreate(url?.Trim(), UriKind.Absolute, out var uri) || uri.Scheme != Uri.UriSchemeHttp)
        {
            return false;
        }
        var host = uri.Host.TrimEnd('.');
        if (host.Equals("localhost", StringComparison.OrdinalIgnoreCase)
            || host.EndsWith(".localhost", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }
        return !(IPAddress.TryParse(host.Trim('[', ']'), out var address) && IPAddress.IsLoopback(address));
    }

    private static string Normalise(string url)
    {
        if (!Uri.TryCreate(url.Trim(), UriKind.Absolute, out var uri) || uri.Host.Length == 0)
        {
            return url.Trim();
        }
        return $"{uri.Scheme}://{uri.Host.ToLowerInvariant()}:{uri.Port}{uri.AbsolutePath.TrimEnd('/')}";
    }
}
