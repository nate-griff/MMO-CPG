package dev.nategriff.mmocpg;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Owns the device-code link flow and the resulting adapter token's on-disk
 * persistence. Everything here is plain Java except the config directory
 * path — no rendering, no game-thread concerns, so screens (Task 18) just
 * call this and react to its callbacks.
 *
 * <p><b>Threading contract:</b> {@link #startLinking} runs its poll loop on
 * a background daemon thread and fires {@code onCodeReady}/{@code onLinked}/
 * {@code onError} from that thread. {@link #getState()} and
 * {@link #buildClient()} are called from more than one thread — not just the
 * render thread, despite what an earlier version of this paragraph claimed.
 * The render thread calls both (via {@code VaultScreen}), but so does every
 * background poll loop this mod has grown since: {@code WalletHud}'s 5s
 * balance poll and {@code CheckoutSessionKeeper}'s 60s heartbeat and
 * disconnect-time reconcile each run on their own daemon thread and call
 * {@link #buildClient()} from it, none of them the render thread and no two
 * of them the same thread as each other. {@code state} and
 * {@code credential} are therefore {@code volatile}: every write from the
 * poll thread (e.g. inside {@link #saveToken}) must become visible to a
 * caller on any of those other threads without requiring its own
 * synchronization. Plain (non-volatile) fields would give the JMM no
 * happens-before edge between those threads, so a read could observe a stale
 * value indefinitely on some JVMs/architectures — not just "eventually see
 * it a little late". {@code pollExecutor} is volatile for the same reason:
 * {@link #startLinking} and {@link #unlink} may run on the render thread
 * while a previous poll loop's own background thread is still winding down.
 *
 * <p>{@code baseUrl} (issue #47) is volatile for the mirror-image version of
 * that same reasoning. It used to be {@code final}, set once at construction
 * and read only by {@link #buildClient()}, so there was nothing to
 * synchronize. Now {@link #setBaseUrl} lets the title-screen settings screen
 * change it after construction — and that screen's own write happens on the
 * render thread, while {@link #buildClient()}'s reads happen on whichever of
 * the threads above calls it. A plain field would let, say, the wallet-poll
 * thread go on building clients against the old URL indefinitely after a
 * save, for the same JMM reason {@code state}/{@code credential} are
 * volatile rather than plain — this is not a new kind of risk, it is the
 * same one, just with the write and read sides swapped.
 *
 * <p>{@code shutdownNow()} in {@link #stopPolling} only *attempts* to
 * interrupt an in-flight poll task; it does not block until the task
 * terminates, and can't stop a task that already has its HTTP response in
 * hand and is about to write {@code state}/{@code credential}. {@code
 * generation} closes that gap: it's bumped every time {@link #stopPolling}
 * runs, and each poll task captures the generation it was started under, so
 * a task that's about to write shared state can notice its flow has since
 * been superseded (by {@link #unlink} or a re-entrant {@link #startLinking})
 * and skip the write instead of clobbering whatever the newer flow did.
 */
public class LinkManager {
    public enum State { NOT_LINKED, LINKING, LINKED }

    /** {@code vaultUrl} is null in a file written before tokens were tied to the vault that issued them. */
    private record TokenFile(String token, String vaultUrl) {}

    /** One object, so a token can never be read paired with another vault's address. */
    private record Credential(String token, String vaultUrl) {}

    private final Path tokenFilePath;
    private volatile String baseUrl;
    private final boolean useNamespacedCommands;
    private final Gson gson = new Gson();
    private volatile State state = State.NOT_LINKED;
    private volatile Credential credential;
    private volatile boolean linkRejected;
    private volatile ScheduledExecutorService pollExecutor;
    private volatile int generation = 0;
    /** When the code now being polled stops working, in milliseconds since 1970. */
    volatile long linkExpiresAt = Long.MAX_VALUE;

    /** Equivalent to {@link #LinkManager(Path, String, boolean)} with {@code useNamespacedCommands} false. */
    public LinkManager(Path configDir, String baseUrl) {
        this(configDir, baseUrl, false);
    }

    public LinkManager(Path configDir, String baseUrl, boolean useNamespacedCommands) {
        this.tokenFilePath = configDir.resolve("mmocpg").resolve("adapter-token.json");
        this.baseUrl = baseUrl;
        this.useNamespacedCommands = useNamespacedCommands;
    }

    /** See {@link VaultConfig#load}'s javadoc for what this flag means and when to set it. */
    public boolean useNamespacedCommands() {
        return useNamespacedCommands;
    }

    /** The URL every {@link VaultApiClient} built by {@link #buildClient()} currently targets. */
    public String baseUrl() {
        return baseUrl;
    }

    /**
     * Points this {@code LinkManager} at a different vault, effective for
     * every {@link VaultApiClient} {@link #buildClient()} builds from now on
     * — no new {@code LinkManager} required. Does not touch
     * {@code vault-config.json}; the caller (the issue #47 settings screen)
     * is responsible for persisting the change via {@link VaultConfig#save}
     * as well, so the new URL survives a restart too.
     *
     * <p>When {@code newBaseUrl} actually differs from the current one, this
     * also calls {@link #unlink()} — <b>before</b> updating {@link #baseUrl},
     * not after. {@code baseUrl} and {@code credential} are two independent
     * {@code volatile} fields with no atomicity between them, so a concurrent
     * {@link #buildClient()} call from one of the background poll threads
     * (see the class javadoc) can interleave with this method at any point.
     * Clearing the token first means the only pairing such a call could ever
     * observe mid-transition is the *old* URL with *no* token — an
     * unauthenticated request to the vault this session is leaving, which is
     * harmless — rather than the *new* URL with the *old* vault's token,
     * which is the pairing this method exists to prevent in the first place.
     * A bearer token issued by one vault authenticates nothing against a
     * different one, so carrying it forward across a URL change would either
     * silently fail every request or — worse — be silently accepted by a
     * different vault that happens to issue tokens in a format this one
     * can't distinguish. Bundling the unlink into the setter rather than
     * leaving it to the caller means that invariant can't be forgotten by
     * whatever calls this next, the same way {@link #unlink()} itself always
     * stops any in-flight poll loop rather than trusting each caller to
     * remember to.
     *
     * <p>Re-saving the same URL — the player opens the settings screen and
     * hits Save without changing anything — is deliberately a no-op instead:
     * it would be a strange surprise for confirming your own settings to log
     * you out of a vault you're still correctly linked to.
     *
     * @throws IllegalArgumentException if {@code newBaseUrl} is null or blank
     */
    public void setBaseUrl(String newBaseUrl) {
        if (newBaseUrl == null || newBaseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must not be blank");
        }
        if (newBaseUrl.equals(this.baseUrl)) {
            return;
        }
        unlink();
        this.baseUrl = newBaseUrl;
    }

    public State getState() {
        return state;
    }

    /** Whether the vault turned down the saved token since it was last linked. */
    public boolean linkRejected() {
        return linkRejected;
    }

    /**
     * Loads the saved token, if it was issued by the vault this session is
     * pointed at. {@code vault-config.json} can be edited by hand, so the
     * address is checked here and not only when the settings screen changes it.
     * A token for another vault stays on disk and works again if the address
     * is put back.
     */
    public Optional<String> loadSavedToken() {
        if (!Files.exists(tokenFilePath)) {
            return Optional.empty();
        }
        try {
            String json = Files.readString(tokenFilePath);
            TokenFile parsed = gson.fromJson(json, TokenFile.class);
            if (parsed == null || parsed.token() == null || parsed.token().isBlank()) {
                return Optional.empty();
            }
            String url = baseUrl;
            String issuedBy = parsed.vaultUrl();
            if (issuedBy == null) {
                // An older file does not say which vault issued it. The one
                // configured now is the one it has been sent to all along.
                issuedBy = url;
                try {
                    writeTokenFile(parsed.token(), issuedBy);
                } catch (IOException e) {
                    MmoCpgMod.LOGGER.warn("could not record which vault issued the saved token", e);
                }
            }
            if (!VaultAddress.sameVault(issuedBy, url)) {
                credential = null;
                state = State.NOT_LINKED;
                return Optional.empty();
            }
            credential = new Credential(parsed.token(), issuedBy);
            state = State.LINKED;
            return Optional.of(parsed.token());
        } catch (IOException | JsonParseException e) {
            // A damaged file means linking again, not a game that cannot start.
            MmoCpgMod.LOGGER.warn("could not read the saved token; link the vault again", e);
            return Optional.empty();
        }
    }

    public void saveToken(String token) throws IOException {
        saveToken(token, baseUrl);
    }

    private void saveToken(String token, String issuedBy) throws IOException {
        writeTokenFile(token, issuedBy);
        credential = new Credential(token, issuedBy);
        linkRejected = false;
        state = State.LINKED;
    }

    private void writeTokenFile(String token, String issuedBy) throws IOException {
        Files.createDirectories(tokenFilePath.getParent());
        Path temporary = tokenFilePath.resolveSibling(tokenFilePath.getFileName() + ".tmp");
        Files.writeString(temporary, gson.toJson(new TokenFile(token, issuedBy)));
        Files.move(temporary, tokenFilePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * The vault answered 401 to {@code token}: it was revoked, or went unused
     * too long. Dropping back to not linked is what puts the Link button back
     * on screen. The file is left alone, so a 401 from something in front of
     * the vault costs nothing once the game restarts.
     */
    private void tokenRejected(String token) {
        Credential current = credential;
        if (current == null || !current.token().equals(token)) {
            return;
        }
        credential = null;
        linkRejected = true;
        if (state == State.LINKED) {
            state = State.NOT_LINKED;
        }
    }

    public void unlink() {
        // Stop any in-flight poll loop first. Without this, a link flow that
        // was mid-poll when unlink() was called could still succeed shortly
        // after and call saveToken(), silently flipping state back to LINKED
        // right after the caller thought it reset to NOT_LINKED.
        stopPolling();

        try {
            Files.deleteIfExists(tokenFilePath);
        } catch (IOException ignored) {
            // Best-effort: state still flips to NOT_LINKED even if the file delete fails.
        }
        credential = null;
        linkRejected = false;
        state = State.NOT_LINKED;
    }

    /** A client for the configured vault, carrying the token only if that vault issued it. */
    public VaultApiClient buildClient() {
        String url = baseUrl;
        Credential current = credential;
        if (current == null || !VaultAddress.sameVault(current.vaultUrl(), url)) {
            return new VaultApiClient(url, null);
        }
        String token = current.token();
        return new VaultApiClient(url, token, () -> tokenRejected(token));
    }

    private void stopPolling() {
        // Bump the generation first: any poll task from the outgoing flow
        // that's already past its interrupt checkpoint (e.g. it already has
        // the HTTP response and is about to call saveToken()) will see this
        // new value doesn't match what it captured at scheduling time and
        // bail out, rather than writing state/credential after this
        // method's caller has already moved on. shutdownNow() below only
        // interrupts; it can't guarantee the task hasn't already passed its
        // last interruptible point.
        generation++;
        ScheduledExecutorService existing = pollExecutor;
        if (existing != null && !existing.isTerminated()) {
            existing.shutdownNow();
        }
    }

    /**
     * Starts the link flow: asks the vault for a code, hands it to onCodeReady
     * for display, then polls every 3s until the dashboard confirms it
     * (onLinked) or the code expires/errors (onError). Returns at once: the
     * request and the polling both run on a daemon background thread, so a
     * slow vault never stalls the game. All three callbacks fire on that
     * thread, not the game thread.
     *
     * <p>If a previous call's flow is still running (e.g. the linking screen
     * was closed and reopened), it is shut down before this one starts.
     *
     * @param subject     the game account's id, which the vault shows beside the link
     * @param subjectName the game account's name, shown the same way
     */
    public void startLinking(
        UUID subject, String subjectName,
        Consumer<String> onCodeReady, Runnable onLinked, Consumer<Exception> onError
    ) {
        stopPolling();
        // Captured after stopPolling() just bumped the counter above, so
        // this is the generation for the flow being started here.
        final int myGeneration = generation;

        state = State.LINKING;
        String vaultUrl = baseUrl;
        VaultApiClient unauthenticatedClient = new VaultApiClient(vaultUrl, null);

        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mmocpg-link-poll");
            t.setDaemon(true);
            return t;
        });
        pollExecutor = executor;

        executor.execute(() -> {
            try {
                VaultApiClient.LinkStartResponse started =
                    unauthenticatedClient.linkStart(subject.toString(), subjectName);
                if (myGeneration != generation) {
                    executor.shutdown();
                    return;
                }
                onCodeReady.accept(started.code());
                linkExpiresAt = expiryOf(started.expiresAt());
                executor.scheduleAtFixedRate(
                    () -> pollOnce(executor, unauthenticatedClient, vaultUrl, started.code(), myGeneration,
                        onLinked, onError),
                    3, 3, TimeUnit.SECONDS);
            } catch (Exception e) {
                // Includes the interrupt and the rejected schedule that a
                // newer flow or unlink() causes; both are superseded here.
                fail(executor, myGeneration, onError, e);
            }
        });
    }

    /** The vault's expiry in milliseconds since 1970, or the ten minutes a code lasts if it cannot be read. */
    private static long expiryOf(String expiresAt) {
        try {
            return OffsetDateTime.parse(expiresAt).toInstant().toEpochMilli();
        } catch (DateTimeParseException | NullPointerException e) {
            return System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(10);
        }
    }

    void pollOnce(
        ScheduledExecutorService executor,
        VaultApiClient client,
        String vaultUrl,
        String code,
        int myGeneration,
        Runnable onLinked,
        Consumer<Exception> onError
    ) {
        try {
            VaultApiClient.LinkPollResponse poll = client.linkPoll(code);
            if ("pending".equals(poll.status())) {
                return; // keep polling
            }
            if (poll.token() != null) {
                if (myGeneration != generation) {
                    // This flow was superseded (unlink() or a re-entrant
                    // startLinking() already ran) between this task receiving
                    // its HTTP response and reaching this point.
                    // shutdownNow() couldn't stop us in time; don't
                    // resurrect stale state on top of the newer flow's.
                    return;
                }
                saveToken(poll.token(), vaultUrl);
                // Shut down the executor this task itself belongs to, not
                // whatever pollExecutor currently points to: a re-entrant
                // startLinking() may already have replaced the field.
                executor.shutdown();
                onLinked.run();
            }
        } catch (VaultApiClient.VaultApiException e) {
            // 410: code expired or already claimed. 404: the code is unknown
            // to the server outright (e.g. a DB reset mid-flow), which can
            // never later start existing, so it is just as terminal. Anything
            // else (e.g. a transient 5xx) keeps polling until the code expires.
            if (e.statusCode == 410 || e.statusCode == 404 || System.currentTimeMillis() >= linkExpiresAt) {
                fail(executor, myGeneration, onError, e);
            }
        } catch (IOException e) {
            // A timeout or a dropped connection says nothing about the code,
            // which the player may be entering right now.
            if (System.currentTimeMillis() >= linkExpiresAt) {
                fail(executor, myGeneration, onError, e);
            }
        } catch (Exception e) {
            fail(executor, myGeneration, onError, e);
        }
    }

    /** Ends a flow with an error, unless a newer flow or unlink() has already taken over. */
    private void fail(
        ScheduledExecutorService executor, int myGeneration, Consumer<Exception> onError, Exception e
    ) {
        executor.shutdown();
        if (myGeneration != generation) {
            return;
        }
        state = State.NOT_LINKED;
        onError.accept(e);
    }
}
