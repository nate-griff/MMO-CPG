package dev.nategriff.mmocpg;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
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
 * {@code currentToken} are therefore {@code volatile}: every write from the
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
 * save, for the same JMM reason {@code state}/{@code currentToken} are
 * volatile rather than plain — this is not a new kind of risk, it is the
 * same one, just with the write and read sides swapped.
 *
 * <p>{@code shutdownNow()} in {@link #stopPolling} only *attempts* to
 * interrupt an in-flight poll task; it does not block until the task
 * terminates, and can't stop a task that already has its HTTP response in
 * hand and is about to write {@code state}/{@code currentToken}. {@code
 * generation} closes that gap: it's bumped every time {@link #stopPolling}
 * runs, and each poll task captures the generation it was started under, so
 * a task that's about to write shared state can notice its flow has since
 * been superseded (by {@link #unlink} or a re-entrant {@link #startLinking})
 * and skip the write instead of clobbering whatever the newer flow did.
 */
public class LinkManager {
    public enum State { NOT_LINKED, LINKING, LINKED }

    private record TokenFile(String token) {}

    private final Path tokenFilePath;
    private volatile String baseUrl;
    private final boolean useNamespacedCommands;
    private final Gson gson = new Gson();
    private volatile State state = State.NOT_LINKED;
    private volatile String currentToken;
    private volatile ScheduledExecutorService pollExecutor;
    private volatile int generation = 0;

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
     * not after. {@code baseUrl} and {@code currentToken} are two independent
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
            currentToken = parsed.token();
            state = State.LINKED;
            return Optional.of(currentToken);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public void saveToken(String token) throws IOException {
        Files.createDirectories(tokenFilePath.getParent());
        Files.writeString(tokenFilePath, gson.toJson(new TokenFile(token)));
        currentToken = token;
        state = State.LINKED;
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
        currentToken = null;
        state = State.NOT_LINKED;
    }

    public VaultApiClient buildClient() {
        return new VaultApiClient(baseUrl, currentToken);
    }

    private void stopPolling() {
        // Bump the generation first: any poll task from the outgoing flow
        // that's already past its interrupt checkpoint (e.g. it already has
        // the HTTP response and is about to call saveToken()) will see this
        // new value doesn't match what it captured at scheduling time and
        // bail out, rather than writing state/currentToken after this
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
     * Starts the link flow: requests a code, hands it to onCodeReady for
     * display, then polls every 3s on a daemon background thread until the
     * dashboard confirms it (onLinked) or the code expires/errors (onError).
     * All three callbacks fire on the polling thread, not the game thread —
     * Task 18's screen must marshal back to the render thread itself before
     * touching any Minecraft rendering state.
     *
     * <p>If a previous call's poll loop is still running (e.g. the linking
     * screen was closed and reopened, or a button was double-clicked), that
     * loop is shut down before this one starts — otherwise it would leak a
     * background thread polling forever (or until its own code's TTL-driven
     * 410 eventually stops it).
     */
    public void startLinking(Consumer<String> onCodeReady, Runnable onLinked, Consumer<Exception> onError) {
        stopPolling();
        // Captured after stopPolling() just bumped the counter above, so
        // this is the generation for the flow being started here. The
        // scheduled poll task below closes over this local (not the field),
        // so it keeps recognizing itself as current-at-scheduling-time even
        // if a later stopPolling() call bumps the field again.
        final int myGeneration = generation;

        state = State.LINKING;
        VaultApiClient unauthenticatedClient = new VaultApiClient(baseUrl, null);

        try {
            VaultApiClient.LinkStartResponse started = unauthenticatedClient.linkStart();
            onCodeReady.accept(started.code());

            ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mmocpg-link-poll");
                t.setDaemon(true);
                return t;
            });
            // Published only once linkStart() has already succeeded, so a
            // failed linkStart() (caught below) never leaves an idle,
            // never-shut-down executor sitting in this field.
            pollExecutor = executor;

            executor.scheduleAtFixedRate(() -> {
                try {
                    VaultApiClient.LinkPollResponse poll = unauthenticatedClient.linkPoll(started.code());
                    if ("pending".equals(poll.status())) {
                        return; // keep polling
                    }
                    if (poll.token() != null) {
                        if (myGeneration != generation) {
                            // This flow was superseded (unlink() or a
                            // re-entrant startLinking() already ran) between
                            // this task receiving its HTTP response and
                            // reaching this point. shutdownNow() couldn't
                            // stop us in time; don't resurrect stale state
                            // on top of whatever the newer flow already set.
                            return;
                        }
                        saveToken(poll.token());
                        // Shut down the executor this task itself belongs to
                        // (captured local), not whatever `pollExecutor`
                        // currently points to — if a re-entrant
                        // startLinking() call has already replaced the
                        // field, shutting down that field's current value
                        // here would wrongly tear down the NEW flow instead
                        // of this (finished) one.
                        executor.shutdown();
                        onLinked.run();
                    }
                } catch (VaultApiClient.VaultApiException e) {
                    if (e.statusCode == 410 || e.statusCode == 404) {
                        // 410: code expired or already claimed. 404: the
                        // code is unknown to the server outright (e.g. a DB
                        // reset mid-flow) — per the vault's Poll handler
                        // (vault/internal/api/adapterlink.go), a code that
                        // doesn't exist can never later start existing, so
                        // this is just as terminal as 410 even though the
                        // server doesn't use 410 for it. Anything else
                        // (e.g. a transient 5xx) falls through and keeps
                        // polling — don't surface every blip.
                        executor.shutdown();
                        if (myGeneration != generation) {
                            // Superseded, same as the success path above:
                            // don't overwrite whatever the newer flow set.
                            return;
                        }
                        state = State.NOT_LINKED;
                        onError.accept(e);
                    }
                } catch (Exception e) {
                    executor.shutdown();
                    if (myGeneration != generation) {
                        return;
                    }
                    state = State.NOT_LINKED;
                    onError.accept(e);
                }
            }, 3, 3, TimeUnit.SECONDS);
        } catch (Exception e) {
            state = State.NOT_LINKED;
            onError.accept(e);
        }
    }
}
