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
 * {@link #buildClient()} are expected to be called from a different thread
 * (the render/game thread, per Task 18's screen). {@code state} and
 * {@code currentToken} are therefore {@code volatile}: every write from the
 * poll thread (e.g. inside {@link #saveToken}) must become visible to a
 * caller on the render thread without requiring its own synchronization.
 * Plain (non-volatile) fields would give the JMM no happens-before edge
 * between those two threads, so a render-thread read could observe a stale
 * value indefinitely on some JVMs/architectures — not just "eventually see
 * it a little late". {@code pollExecutor} is volatile for the same reason:
 * {@link #startLinking} and {@link #unlink} may run on the render thread
 * while a previous poll loop's own background thread is still winding down.
 */
public class LinkManager {
    public enum State { NOT_LINKED, LINKING, LINKED }

    private record TokenFile(String token) {}

    private final Path tokenFilePath;
    private final String baseUrl;
    private final Gson gson = new Gson();
    private volatile State state = State.NOT_LINKED;
    private volatile String currentToken;
    private volatile ScheduledExecutorService pollExecutor;

    public LinkManager(Path configDir, String baseUrl) {
        this.tokenFilePath = configDir.resolve("mmocpg").resolve("adapter-token.json");
        this.baseUrl = baseUrl;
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
                        state = State.NOT_LINKED;
                        onError.accept(e);
                    }
                } catch (Exception e) {
                    executor.shutdown();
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
