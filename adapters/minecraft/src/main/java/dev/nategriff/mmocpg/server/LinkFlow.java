package dev.nategriff.mmocpg.server;

import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.net.Payloads;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Gets a one-time code for a player and waits for them to approve this server with it. */
final class LinkFlow {
    private static final Duration DEFAULT_LIFETIME = Duration.ofMinutes(10);

    enum Progress { WAITING, LINKED, OVER }

    private final VaultApiClient client;
    private final String dashboardUrl;

    /** @param client a server client that acts for nobody */
    LinkFlow(VaultApiClient client, String dashboardUrl) {
        this.client = client;
        this.dashboardUrl = dashboardUrl;
    }

    Payloads.LinkCode start(UUID subject, String subjectName) throws IOException, InterruptedException {
        VaultApiClient.LinkStartResponse started = client.serverLinkStart(subject.toString(), subjectName);
        if (started == null || started.code() == null || started.code().isBlank()) {
            throw new IOException("the vault gave no code");
        }
        return new Payloads.LinkCode(started.code(), dashboardUrl, expiry(started.expiresAt()));
    }

    Progress poll(Payloads.LinkCode code) throws InterruptedException {
        if (System.currentTimeMillis() >= code.expiresAt()) {
            return Progress.OVER;
        }
        try {
            return client.serverLinkPoll(code.code()) == null ? Progress.WAITING : Progress.LINKED;
        } catch (VaultApiClient.VaultApiException e) {
            return e.statusCode == 404 || e.statusCode == 410 ? Progress.OVER : Progress.WAITING;
        } catch (IOException | JsonParseException e) {
            Log.LOGGER.debug("no answer about a link code", e);
            return Progress.WAITING;
        }
    }

    private static long expiry(String expiresAt) {
        try {
            return OffsetDateTime.parse(expiresAt).toInstant().toEpochMilli();
        } catch (DateTimeException | NullPointerException e) {
            return Instant.now().plus(DEFAULT_LIFETIME).toEpochMilli();
        }
    }
}
