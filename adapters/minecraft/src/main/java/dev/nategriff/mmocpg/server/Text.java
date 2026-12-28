package dev.nategriff.mmocpg.server;

/** Wording shared by the flows. */
final class Text {
    static final String LINK_AGAIN = "Link your vault to this server first.";
    static final String NO_VAULT = "The vault cannot be reached right now.";
    private static final int MAX_LENGTH = 200;

    private Text() {}

    static String itemName(String nativeItemId) {
        return shorten(String.valueOf(nativeItemId).replaceFirst("^minecraft:", "").replace('_', ' '));
    }

    static String shorten(String text) {
        String stripped = text.strip();
        return stripped.length() <= MAX_LENGTH ? stripped : stripped.substring(0, MAX_LENGTH) + "...";
    }
}
