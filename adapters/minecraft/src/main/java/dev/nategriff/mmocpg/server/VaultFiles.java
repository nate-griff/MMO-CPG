package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.Log;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/** A server's open claims and trades, which have to outlive it. */
record VaultFiles(ClaimFile claims, TradeFile trades) {
    /** Empty if either file cannot be read, and then the server offers no vault. */
    static Optional<VaultFiles> load(Path dir, String vaultUrl) {
        ClaimFile claims;
        try {
            claims = new ClaimFile(dir.resolve("claims.json"));
        } catch (IOException e) {
            // Going on as if it were empty could settle a claim wrongly.
            Log.LOGGER.error("Could not read this server's open claims, so it offers no vault. Repair the file, "
                + "or remove it: an admin of the vault then has to settle the items of any claim it held.", e);
            return Optional.empty();
        }
        try {
            return Optional.of(new VaultFiles(claims, new TradeFile(dir.resolve("trades.json"), vaultUrl)));
        } catch (IOException e) {
            // Going on as if it were empty could let a trade be made twice.
            Log.LOGGER.error("Could not read this server's open trades, so it offers no vault. Repair the file, "
                + "or remove it: players then have to check their balance for a trade it held.", e);
            return Optional.empty();
        }
    }
}
