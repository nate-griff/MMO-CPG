package dev.nategriff.mmocpg;

/** Lets tests in other packages skip the pause before a retry. */
public final class RetryDelays {
    private static final long[] USUAL = VaultApiClient.retryDelaysMillis;

    private RetryDelays() {}

    public static void none() {
        VaultApiClient.retryDelaysMillis = new long[] {0, 0};
    }

    public static void restore() {
        VaultApiClient.retryDelaysMillis = USUAL;
    }
}
