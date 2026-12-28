package dev.nategriff.mmocpg;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Pattern;

/** Questions asked about a vault's base URL. */
public final class VaultAddress {
    private static final Pattern LOOPBACK_IPV4 = Pattern.compile("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");

    private VaultAddress() {
    }

    /**
     * Whether two base URLs name the same vault. Scheme and host ignore case,
     * and a default port or a trailing slash makes no difference.
     */
    public static boolean sameVault(String first, String second) {
        return normalise(first).equals(normalise(second));
    }

    /** Whether requests to this URL cross a network unencrypted: plain http to another machine. */
    public static boolean sendsUnencrypted(String url) {
        URI uri = parse(url);
        if (uri == null || !"http".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return !(host.equals("localhost") || host.endsWith(".localhost") || host.equals("[::1]")
            || LOOPBACK_IPV4.matcher(host).matches());
    }

    private static String normalise(String url) {
        URI uri = parse(url);
        if (uri == null) {
            return String.valueOf(url).trim();
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port == -1) {
            port = scheme.equals("https") ? 443 : 80;
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath().replaceAll("/+$", "");
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + ":" + port + path;
    }

    private static URI parse(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = new URI(url.trim());
            return uri.getScheme() == null || uri.getHost() == null ? null : uri;
        } catch (URISyntaxException e) {
            return null;
        }
    }
}
