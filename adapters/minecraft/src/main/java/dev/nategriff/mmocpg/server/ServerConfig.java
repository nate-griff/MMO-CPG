package dev.nategriff.mmocpg.server;

import com.google.gson.Gson;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.VaultAddress;
import dev.nategriff.mmocpg.VaultConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A server's vault, from {@code config/mmocpg/server.json}. Read once, at start.
 *
 * @param secret           the credential the vault's admin page showed once
 * @param allowOfflineMode for a server behind a proxy that forwards real identities
 * @param dashboardUrl     where players enter a link code, if that is not {@code vaultUrl}
 */
public record ServerConfig(String vaultUrl, String secret, boolean allowOfflineMode, String dashboardUrl) {
    static final String FILE_NAME = "server.json";
    private static final Pattern SECRET = Pattern.compile("[0-9a-fA-F]{64}");

    private record ConfigFile(
        String vaultUrl, String secret, Boolean allowOfflineMode,
        String dashboardUrl
    ) {}

    public ServerConfig(String vaultUrl, String secret, boolean allowOfflineMode) {
        this(vaultUrl, secret, allowOfflineMode, vaultUrl);
    }

    /** The server's settings, or empty if the file is missing or unusable. The log says which. */
    public static Optional<ServerConfig> load(Path configDir) {
        Path file = configDir.resolve("mmocpg").resolve(FILE_NAME);
        if (!Files.exists(file)) {
            Log.LOGGER.info("No {}, so this server offers no vault", file);
            return Optional.empty();
        }
        ConfigFile read;
        try {
            read = new Gson().fromJson(Files.readString(file), ConfigFile.class);
        } catch (Exception e) {
            // Without the exception's text, which can quote the file and so the secret.
            Log.LOGGER.error("Could not read {} ({}), so this server offers no vault", file, e.getClass().getSimpleName());
            return Optional.empty();
        }
        if (read == null || !VaultConfig.isValidBaseUrl(read.vaultUrl())) {
            Log.LOGGER.error("{} has no valid \"vaultUrl\", so this server offers no vault", file);
            return Optional.empty();
        }
        if (read.secret() == null || !SECRET.matcher(read.secret().trim()).matches()) {
            Log.LOGGER.error("{} has no valid \"secret\", so this server offers no vault", file);
            return Optional.empty();
        }
        String vaultUrl = read.vaultUrl().trim();
        if (VaultAddress.sendsUnencrypted(vaultUrl)) {
            Log.LOGGER.warn("{} is plain http to another machine: anyone on the way can read this server's vault secret. Use https.",
                vaultUrl);
        }
        String dashboardUrl = VaultConfig.isValidBaseUrl(read.dashboardUrl()) ? read.dashboardUrl().trim() : vaultUrl;
        return Optional.of(new ServerConfig(vaultUrl, read.secret().trim(),
            Boolean.TRUE.equals(read.allowOfflineMode()), dashboardUrl));
    }

    /**
     * Whether players here are who they say they are. Without Mojang's check anyone
     * can join under any name, and so would reach that player's vault.
     */
    public boolean trustsIdentities(boolean serverChecksAccounts) {
        return serverChecksAccounts || allowOfflineMode;
    }

    @Override
    public String toString() {
        return "ServerConfig[vaultUrl=" + vaultUrl + ", allowOfflineMode=" + allowOfflineMode
            + ", dashboardUrl=" + dashboardUrl + "]";
    }
}
