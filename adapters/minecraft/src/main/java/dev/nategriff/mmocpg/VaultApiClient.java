package dev.nategriff.mmocpg;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Objects;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Thin HTTP wrapper around the vault's player-facing /api surface. Every
 * method is a direct 1:1 mapping to one of this plan's Go handlers (Tasks
 * 4, 7-9, 11) — see each method's matching route for the exact request/
 * response JSON shape.
 */
public class VaultApiClient {
    /**
     * Deliberately short. This budget was originally sized on the assumption
     * that the vault is a localhost process, so a TCP connect that has not
     * completed in this long is not "slow", it is stuck — and the old 10s
     * budget was long enough that a stuck connect looked to a player like the
     * game had hung rather than like a request had failed. Callers on the
     * render thread must still not block on this (see {@code ShopTab}), but
     * failing fast keeps any future recurrence visible instead of silent.
     *
     * <p>Issue #46 found that assumption does not hold for every deployment:
     * a live playtest ran the vault behind a reverse proxy on a real domain
     * (not localhost), with the captured traffic showing every request
     * carrying {@code Connection: close} — a fresh TCP (and, on the public
     * leg, TLS) handshake per request rather than the pooled connection this
     * class's {@code HTTP} field javadoc assumes. That report's exact
     * `"Sell failed: request timed out"` text was confirmed (by reproducing
     * the JDK's own exception locally) to come from {@link #REQUEST_TIMEOUT}
     * being exceeded, not this one, so this value was left alone — but the
     * same "not localhost" reality applies here too, and a future report
     * whose text is `"...: HTTP connect timed out"` instead should treat this
     * javadoc's premise as the first thing to revisit, not the last.
     */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    /**
     * The budget for a whole request/response round trip, applied via
     * {@link HttpRequest.Builder#timeout} in {@link #request}. Originally 15s,
     * under the same "the vault is a localhost process" assumption
     * {@link #CONNECT_TIMEOUT} documents. Issue #46's live report — row
     * Sell/Buy failing with the JDK's verbatim {@code HttpTimeoutException}
     * message, `"request timed out"` — was reproduced against a real,
     * non-localhost deployment: the vault behind a reverse proxy, with
     * {@code Connection: close} on every request (a fresh handshake each
     * time, not the reused connection this class otherwise assumes) and its
     * one SQLite connection ({@code SetMaxOpenConns(1)},
     * {@code cmd/vault/main.go:42}) occasionally shared with the 60s abandon
     * sweeper ({@code StartAbandonSweeper}, {@code cmd/vault/main.go:83}).
     * Neither this class's own fake-HTTP tests nor {@code ShopTabTest}'s
     * zero-latency fake executors can reproduce that real-network cost, so
     * this was widened rather than left tight against an assumption the
     * evidence no longer supports at the time — 15s was plausibly clipping
     * requests that were merely slow, not actually hung.
     *
     * <p>That 30s widening turned out to be the wrong lever: a follow-up live
     * report found the row Sell/Buy timeouts it was meant to fix were mostly
     * a symptom of a separate bug (row Sell being hardcoded to the vault-
     * stored-item endpoint regardless of where the item actually is — see
     * issue #57), not requests that were merely slow. Once that's what's
     * actually being waited on, a shorter ceiling is the right call: 10s is
     * still comfortably above a healthy round trip over the reverse-proxied,
     * no-keep-alive deployment issue #46 found, and {@code
     * ShopTab.dispatchTrade} still shows a pending status line and disables
     * the row the instant a trade is clicked (before this budget starts), so
     * a shorter ceiling costs nothing in terms of "no indication something is
     * happening" — only how long a genuinely stuck request takes to be
     * reported as failed.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private final String baseUrl;
    private final String bearerToken; // null before linking completes
    /**
     * Pinned to HTTP/1.1, used for every plain {@code http://} base URL. The
     * JDK client defaults to {@code Version.HTTP_2}, which over cleartext
     * means it opens the connection and attempts an h2c upgrade (an
     * {@code Upgrade: h2c} request, or prior knowledge) before falling back.
     * The vault itself is a stock Go {@code net/http} server, which serves
     * HTTP/1.1 only over cleartext — Go's HTTP/2 support is TLS/ALPN-gated
     * unless h2c is wired up explicitly, and {@code cmd/vault/main.go} does
     * not. So that negotiation can only ever fail against a direct,
     * unproxied connection, and pinning removes it from the connection setup
     * path entirely rather than leaving it as one more thing that can stall
     * a first request. See {@link #HTTP_2} for why a proxied, TLS-terminated
     * deployment does not share this reasoning.
     *
     * <p>Shared across every {@code VaultApiClient} instance rather than built
     * per-instance, for the same reason {@link #HTTP_2} is — see that field's
     * javadoc.
     */
    private static final HttpClient HTTP_1_1 = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(CONNECT_TIMEOUT)
        .build();

    /**
     * Used for every {@code https://} base URL, i.e. any deployment behind a
     * TLS-terminating reverse proxy — which issue #46's live testing
     * confirmed is the realistic Phase 1 shape, not the direct-to-{@code
     * localhost} one {@link #HTTP_1_1}'s reasoning was written against.
     * {@link #HTTP_1_1}'s h2c concern does not apply here: HTTP/2-over-TLS is
     * negotiated via ALPN during the TLS handshake itself, which every
     * mainstream reverse proxy (nginx, Caddy, Traefik) supports natively
     * regardless of what the vault's own Go server speaks on the proxy's
     * internal leg — the proxy, not the vault process, is what this
     * connection actually negotiates HTTP/2 with. {@code Version.HTTP_2} here
     * is a preference, not a hard requirement: the JDK client falls back to
     * HTTP/1.1 on its own if the far end does not negotiate {@code h2} during
     * the handshake, so this is safe to select even against a proxy that
     * turns out not to support it.
     *
     * <p>The practical win is multiplexing: HTTP/2 allows several requests
     * in flight over one connection rather than serializing behind
     * {@code Connection: close}'s per-request handshake (which issue #46's
     * captured traffic showed this deployment paying today). A slow request
     * from one tab's fetch no longer has to finish before a different tab's
     * own request can even open its connection — see issue #57, which
     * reported exactly that stacking as a visible symptom.
     *
     * <p>Both clients are {@code static} rather than built per-instance.
     * Callers like {@code LinkManager.buildClient()} and {@code
     * WalletHud.pollTick()} construct a fresh {@code VaultApiClient} on every
     * call specifically so the bearer token stays current (see those
     * classes' javadoc), but an {@code HttpClient} is a heavyweight object —
     * its own selector thread, executor, and connection pool — and carries
     * no per-instance state of its own (the token lives in the per-request
     * header below, not here), so there is nothing per-instance about it to
     * isolate. A real deployment only ever exercises one of these two static
     * clients, since {@link #baseUrl}'s scheme does not change mid-session;
     * the other sits idle at effectively no cost, the same tradeoff this
     * class already made for a single static client before this change.
     */
    private static final HttpClient HTTP_2 = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(CONNECT_TIMEOUT)
        .build();

    /** The longest answer read. A vault's own are far smaller; with no limit, one answer could fill the game's memory. */
    static final int MAX_ANSWER_BYTES = 4 * 1024 * 1024;

    private final Gson gson = new Gson();

    private static final String REQUEST_KEY_HEADER = "Idempotency-Key";
    private static final String REQUEST_KEYS_HEADER = "X-Request-Keys";

    /**
     * Base URLs of vaults seen to honour request keys. Only those are retried:
     * an older vault ignores the key and would act a second time.
     */
    private static final Set<String> VAULTS_WITH_REQUEST_KEYS = ConcurrentHashMap.newKeySet();

    /** The pause before each retry of a keyed request. Not final so tests need not wait. */
    static volatile long[] retryDelaysMillis = {1_000, 3_000};

    /** How long one call may take from start to the end of its answer. Not final so tests need not wait. */
    static volatile long answerTimeoutMillis = REQUEST_TIMEOUT.toMillis();

    /** Player id by vault and token, so it is known even while the vault is down. */
    private static final Map<String, String> PLAYER_IDS = new ConcurrentHashMap<>();

    /**
     * Resolved once per instance rather than re-checked per request: {@link
     * #baseUrl} does not change over an instance's lifetime, so which static
     * client to use is decided here and reused, not recomputed on every
     * {@link #request} call. Falls back to {@link #HTTP_1_1} for anything
     * that is not explicitly {@code https://} (including a malformed or
     * unset base URL), matching {@link #HTTP_1_1}'s existing role as this
     * class's safe default.
     */
    private final HttpClient http;

    private final Runnable onUnauthorized;

    /** Set only on a game server's client, which sends no player token. Never logged. */
    private final String serverSecret;
    /** The vault player a game server acts for, or null while none is linked. */
    private final String actingPlayerId;

    public VaultApiClient(String baseUrl, String bearerToken) {
        this(baseUrl, bearerToken, () -> { });
    }

    /** @param onUnauthorized run when the vault answers 401 to a request that carried the token */
    public VaultApiClient(String baseUrl, String bearerToken, Runnable onUnauthorized) {
        this(baseUrl, bearerToken, onUnauthorized, null, null);
    }

    /**
     * A game server's client. The vault lets it act for {@code playerId} only
     * while that player's approval of this server stands, and answers 403
     * otherwise. {@code playerId} may be null for the linking calls.
     */
    public static VaultApiClient forServer(String baseUrl, String secret, String playerId) {
        return new VaultApiClient(baseUrl, null, () -> { }, secret, playerId);
    }

    private VaultApiClient(
        String baseUrl, String bearerToken, Runnable onUnauthorized, String serverSecret, String actingPlayerId
    ) {
        this.onUnauthorized = onUnauthorized;
        this.baseUrl = baseUrl;
        this.bearerToken = bearerToken;
        this.serverSecret = serverSecret;
        this.actingPlayerId = actingPlayerId;
        this.http = baseUrl != null && baseUrl.startsWith("https://") ? HTTP_2 : HTTP_1_1;
    }

    public record LinkStartResponse(String code, @SerializedName("expiresAt") String expiresAt) {}
    public record LinkPollResponse(String status, String token, @SerializedName("playerId") String playerId) {}
    public record EnchantmentReport(String id, long level) {}
    public record ImportItem(
        @SerializedName("nativeItemId") String nativeItemId, long quantity,
        @SerializedName("currentDurability") Long currentDurability,
        @SerializedName("maxDurability") Long maxDurability,
        List<EnchantmentReport> enchantments
    ) {
        /** Equality of two scans of a stack, ignoring the order of its enchantments. */
        public boolean sameStackAs(ImportItem other) {
            return other != null
                && nativeItemId.equals(other.nativeItemId)
                && quantity == other.quantity
                && Objects.equals(currentDurability, other.currentDurability)
                && Objects.equals(maxDurability, other.maxDurability)
                && new HashSet<>(enchantments).equals(new HashSet<>(other.enchantments));
        }
    }
    /**
     * {@code nativeItemId} names the item in this game, for the screen's picture of
     * it. It is null where the answer did not come with one, such as from an older vault.
     */
    public record CanonicalItem(
        String id, String category, String subcategory, long tier,
        String material, List<String> tags, long quantity, @SerializedName("vaultState") String vaultState,
        @SerializedName("nativeItemId") String nativeItemId
    ) {
        public CanonicalItem(
            String id, String category, String subcategory, long tier,
            String material, List<String> tags, long quantity, String vaultState
        ) {
            this(id, category, subcategory, tier, material, tags, quantity, vaultState, null);
        }
    }
    public record WalletResponse(long balance) {}
    public record ImportRejection(@SerializedName("nativeItemId") String nativeItemId, String reason) {}
    public record ImportResult(List<CanonicalItem> imported, List<ImportRejection> rejected) {}
    /** One item's answer from {@link #previewImport}; {@code index} is its position in the request. */
    public record ImportVerdict(int index, @SerializedName("nativeItemId") String nativeItemId, boolean accepted, String reason) {}
    public record ImportPreview(List<ImportVerdict> results) {}
    public record HoldResult(List<CanonicalItem> held, List<ImportRejection> rejected) {}
    public record LiveItemState(
        @SerializedName("itemId") String itemId, Double durability, Long quantity, Boolean unconfirmed
    ) {
        public LiveItemState(String itemId, Double durability, Long quantity) {
            this(itemId, durability, quantity, null);
        }

        /**
         * An item that was sent into the game and never seen to arrive. The vault
         * Locks it, since returning it could duplicate it.
         */
        public static LiveItemState unconfirmedItem(String itemId) {
            return new LiveItemState(itemId, null, null, true);
        }
    }
    public record SessionItem(CanonicalItem item, @SerializedName("nativeItemId") String nativeItemId, @SerializedName("durabilityFraction") Double durabilityFraction) {}
    public record SessionResponse(String id, @SerializedName("gameId") String gameId, String status, List<SessionItem> items) {}
    /**
     * One item's checkout verdict from {@code POST /api/games/{gameId}/eligibility}.
     * Mirrors the Go handler's {@code eligibilityResult} exactly, including its
     * {@code reason,omitempty} — so {@code reason} is {@code null} whenever
     * {@code eligible} is true, and callers must not print it unguarded. The
     * dashboard's {@code EligibilityResult} in {@code api.ts} is the same shape.
     */
    public record EligibilityResult(@SerializedName("itemId") String itemId, boolean eligible, String reason) {}
    /**
     * {@code nativeItemId} is issue #57's addition: {@code omitempty} on the
     * Go side ({@code shopListingResponse} in {@code shop.go}) means this is
     * {@code null} whenever the vault's catalog has no reverse mapping for
     * the listing's subcategory, which {@code ShopTab}'s Inventory
     * sell-source mode has to treat as "can't filter the inventory scan for
     * this row" rather than a malformed response.
     */
    public record ShopListing(
        String category, String subcategory,
        @SerializedName("sellPrice") long sellPrice, @SerializedName("buyPrice") long buyPrice,
        @SerializedName("nativeItemId") String nativeItemId
    ) {}

    /** A new key for one import or trade. Every retry of it must reuse the same key. */
    public static String newRequestKey() {
        return UUID.randomUUID().toString();
    }

    public String baseUrl() {
        return baseUrl;
    }

    /**
     * Sends a request that changes the vault, under a key that lets it be sent
     * again. A lost answer or a server error is retried if the vault is known to
     * honour keys; a refusal is not.
     */
    private <T> T keyedRequest(String path, Object body, Class<T> responseType, String requestKey)
            throws IOException, InterruptedException {
        long[] delays = retryDelaysMillis;
        for (int attempt = 0; ; attempt++) {
            try {
                return request("POST", path, body, responseType, requestKey);
            } catch (VaultApiException e) {
                if (e.statusCode < 500 || !mayRetry(attempt, delays)) {
                    throw e;
                }
            } catch (IOException e) {
                if (!mayRetry(attempt, delays)) {
                    throw e;
                }
            }
            Thread.sleep(delays[attempt]);
        }
    }

    private boolean mayRetry(int attempt, long[] delays) {
        return attempt < delays.length && VAULTS_WITH_REQUEST_KEYS.contains(baseUrl);
    }

    private <T> T request(String method, String path, Object body, Class<T> responseType) throws IOException, InterruptedException {
        return request(method, path, body, responseType, null);
    }

    private <T> T request(String method, String path, Object body, Class<T> responseType, String requestKey)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint(path))
            .header("Content-Type", "application/json")
            .timeout(REQUEST_TIMEOUT);
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        } else if (serverSecret != null) {
            builder.header("Authorization", "Server " + serverSecret);
            if (actingPlayerId != null) {
                builder.header("X-Vault-Player", actingPlayerId);
            }
        }
        if (requestKey != null) {
            builder.header(REQUEST_KEY_HEADER, requestKey);
        }
        HttpRequest.BodyPublisher publisher = body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(gson.toJson(body));
        builder.method(method, publisher);

        // Issue #46's second pass: a live report of a single Sell timing out
        // against a freshly restarted, otherwise-idle vault remains genuinely
        // unexplained — dispatchTrade is already confirmed async, so this is
        // not a render-thread freeze, but an individual HTTP round trip
        // taking too long (or failing) for a reason nobody has pinned down
        // yet. This timing log is what would let the next live test that
        // hits it distinguish "slow but eventually answers" (a status code
        // logged after a long elapsed time) from "hangs with no response"
        // (the transport-failure branch below, at ~REQUEST_TIMEOUT) from
        // "fails fast with an unexpected error" (the transport-failure
        // branch at a short elapsed time) — none of which are
        // distinguishable from the exception message alone. debug, not info:
        // this fires on every single request this client makes, so it has to
        // cost nothing at the log level a player would normally run with.
        boolean expectsKeys = honoursRequestKeys();
        long startNanos = System.nanoTime();
        HttpResponse<String> resp;
        try {
            resp = send(builder.build());
        } catch (IOException | InterruptedException e) {
            Log.LOGGER.debug("vault {} {} failed after {}ms: {}",
                method, path, elapsedMillis(startNanos), e.toString());
            throw e;
        }
        Log.LOGGER.debug("vault {} {} -> {} in {}ms", method, path, resp.statusCode(), elapsedMillis(startNanos));

        boolean fromKeyedVault = resp.headers().firstValue(REQUEST_KEYS_HEADER).isPresent();
        if (fromKeyedVault) {
            VAULTS_WITH_REQUEST_KEYS.add(baseUrl);
        } else if (resp.statusCode() < 300) {
            // An error may come from a proxy, but a success without the header
            // is a vault that does not know about keys.
            VAULTS_WITH_REQUEST_KEYS.remove(baseUrl);
        }
        if (requestKey != null && expectsKeys && !fromKeyedVault
                && resp.statusCode() < 500 && resp.statusCode() != 401) {
            // A sign-in page or a proxy's own refusal is not the vault's
            // answer, so the request still counts as unanswered.
            throw new IOException("the answer (" + resp.statusCode() + ") did not come from the vault");
        }

        if (resp.statusCode() == 401 && bearerToken != null) {
            onUnauthorized.run();
        }
        if (resp.statusCode() >= 400) {
            throw new VaultApiException(resp.statusCode(), resp.body());
        }
        // Checked for every call, because one whose answer is not parsed would
        // otherwise take a redirect or a proxy's web page for success.
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new VaultApiException(resp.statusCode(),
                "the vault address redirects elsewhere; set it to the final address");
        }
        if (isWebPage(resp)) {
            throw new VaultApiException(resp.statusCode(), "the answer was a web page, not the vault");
        }
        if (responseType == Void.class) {
            return null;
        }
        return gson.fromJson(resp.body(), responseType);
    }

    /**
     * {@link HttpRequest.Builder#timeout} stops counting once the headers are
     * in, so a vault that stalls in the middle of an answer would be waited on
     * for ever. This limits the whole exchange.
     */
    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<String>> exchange =
            http.sendAsync(request,
                info -> new LimitedBody(HttpResponse.BodyHandlers.ofString().apply(info)));
        try {
            return exchange.get(answerTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("request timed out");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException cause) {
                throw cause;
            }
            throw new IOException(String.valueOf(e.getCause()), e.getCause());
        } finally {
            exchange.cancel(true);
        }
    }

    /** A base URL is often pasted with a trailing slash; doubling it would miss every API route. */
    /** Passes an answer on to be read, and gives up on one longer than {@link #MAX_ANSWER_BYTES}. */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<String> {
        private final HttpResponse.BodySubscriber<String> body;
        private Flow.Subscription subscription;
        private long received;
        private boolean tooLong;

        private LimitedBody(HttpResponse.BodySubscriber<String> body) {
            this.body = body;
        }

        @Override
        public CompletionStage<String> getBody() {
            return body.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (tooLong) {
                return;
            }
            for (ByteBuffer buffer : buffers) {
                received += buffer.remaining();
            }
            if (received > MAX_ANSWER_BYTES) {
                tooLong = true;
                body.onError(new IOException("the answer was too long to be the vault's"));
                subscription.cancel();
                return;
            }
            body.onNext(buffers);
        }

        @Override
        public void onError(Throwable error) {
            if (!tooLong) {
                body.onError(error);
            }
        }

        @Override
        public void onComplete() {
            if (!tooLong) {
                body.onComplete();
            }
        }
    }

    private URI endpoint(String path) {
        return URI.create(String.valueOf(baseUrl).trim().replaceAll("/+$", "") + path);
    }

    private static boolean isWebPage(HttpResponse<String> resp) {
        return resp.headers().firstValue("Content-Type")
            .map(type -> type.trim().toLowerCase(Locale.ROOT).startsWith("text/html"))
            .orElse(false);
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    public static class VaultApiException extends IOException {
        private static final int MAX_DISPLAY_LENGTH = 200;

        public final int statusCode;
        /**
         * The raw response body the vault sent alongside {@link #statusCode},
         * exposed as its own field (rather than forcing callers to
         * string-parse {@link #getMessage()}) so a caller that needs to tell
         * two same-status-code failures apart — e.g. {@code
         * CheckoutTab.closeSession} distinguishing the vault's two distinct
         * 409 causes on {@code Reconcile} — can inspect the body directly.
         * {@link #getMessage()} carries a shortened copy of it.
         */
        public final String body;
        public VaultApiException(int statusCode, String body) {
            super("vault API error " + statusCode + ": " + forDisplay(body));
            this.statusCode = statusCode;
            this.body = body;
        }

        /**
         * Whether this is the vault's final refusal of a close report: it gave
         * the session up, and nothing the report could settle is left. The
         * vault's other 409s are plain text, so the JSON tells them apart.
         */
        public boolean isAbandonedSession() {
            return statusCode == 409 && body != null && body.contains("\"error\":\"session was abandoned");
        }

        /** The message is drawn on screen, and a proxy in front of the vault can answer with a whole page. */
        private static String forDisplay(String body) {
            String text = String.valueOf(body).strip();
            if (text.startsWith("<")) {
                return "(web page)";
            }
            return text.length() <= MAX_DISPLAY_LENGTH ? text : text.substring(0, MAX_DISPLAY_LENGTH) + "...";
        }
    }

    /** The game account is only for the vault to show. A vault that does not know the fields ignores them. */
    public LinkStartResponse linkStart(String subjectId, String subjectName)
            throws IOException, InterruptedException {
        return request("POST", "/api/adapter/link/start", Map.of("subjectId", subjectId, "subjectName", subjectName),
            LinkStartResponse.class);
    }

    /**
     * POST with a JSON body, not GET with a query parameter (issue #72 item
     * 3c) — {@code code} is a bearer-equivalent credential (redeemable for a
     * full adapter token once the vault's Poll handler sees it Confirmed;
     * see {@code adapterlink.go}'s {@code generateLinkCode} doc comment), so
     * it belongs in a decoded body the way {@link #importItems}/
     * {@link #createSession} already pass theirs via {@code Map.of(...)},
     * not a URL where it would land in access logs, proxy logs, and browser
     * history.
     */
    public LinkPollResponse linkPoll(String code) throws IOException, InterruptedException {
        return request("POST", "/api/adapter/link/poll", Map.of("code", code), LinkPollResponse.class);
    }

    /** The account a one-time code is for, as the approval page shows it. */
    public LinkStartResponse serverLinkStart(String subjectId, String subjectName)
            throws IOException, InterruptedException {
        return request("POST", "/api/server/link/start", Map.of("subjectId", subjectId, "subjectName", subjectName),
            LinkStartResponse.class);
    }

    /** The approving player's id, or null while the code waits. Answers 404 or 410 once it is of no use. */
    public String serverLinkPoll(String code) throws IOException, InterruptedException {
        ServerPlayerResponse answer =
            request("POST", "/api/server/link/poll", Map.of("code", code), ServerPlayerResponse.class);
        return answer == null ? null : answer.playerId();
    }

    /** The vault player who approved this server for a game account. Answers 404 if none has. */
    public ServerPlayerResponse serverPlayer(String subjectId) throws IOException, InterruptedException {
        return request("GET", "/api/server/players/" + subjectId, null, ServerPlayerResponse.class);
    }

    public record ServerPlayerResponse(@SerializedName("playerId") String playerId, String username) {}

    public ImportResult importItems(List<ImportItem> items) throws IOException, InterruptedException {
        return importItems(items, newRequestKey());
    }

    /** Sending the same key again never imports a second time. */
    public ImportResult importItems(List<ImportItem> items, String requestKey) throws IOException, InterruptedException {
        return keyedRequest("/api/players/me/items/import", Map.of("gameId", "minecraft", "items", items),
            ImportResult.class, requestKey);
    }

    private record Me(String id) {
    }

    /** Whether this vault's last answers showed that it honours request keys. */
    public boolean honoursRequestKeys() {
        return VAULTS_WITH_REQUEST_KEYS.contains(baseUrl);
    }

    /** The linked player's id, or null if it cannot be found out right now. */
    public String playerId() throws InterruptedException {
        String known = PLAYER_IDS.get(baseUrl + " " + bearerToken);
        return known != null ? known : refreshPlayerId();
    }

    /** As {@link #playerId}, but always asks the vault. */
    public String refreshPlayerId() throws InterruptedException {
        try {
            Me me = request("GET", "/api/players/me", null, Me.class);
            if (me != null && me.id() != null) {
                PLAYER_IDS.put(baseUrl + " " + bearerToken, me.id());
                return me.id();
            }
        } catch (IOException | JsonParseException e) {
            Log.LOGGER.debug("could not read the linked player", e);
        }
        return null;
    }

    /**
     * Asks the vault which of these items {@link #importItems} would accept,
     * without writing anything (issue #118). Called before any stack is removed
     * from the inventory. A vault too old to have this route answers 404.
     */
    public ImportPreview previewImport(List<ImportItem> items) throws IOException, InterruptedException {
        return request("POST", "/api/players/me/items/import/preview", Map.of("gameId", "minecraft", "items", items), ImportPreview.class);
    }

    /**
     * Records an item as Locked: it may have left the game, but the mod could
     * not confirm it. It cannot be used or sold, and pays nothing, until an
     * admin returns or discards it. A vault too old to have this route answers
     * 404. Sent under a request key, so a retry after a lost answer does not
     * lock a second item.
     */
    public HoldResult holdItem(ImportItem item) throws IOException, InterruptedException {
        return keyedRequest("/api/players/me/items/import/hold",
            Map.of("gameId", "minecraft", "items", List.of(item)), HoldResult.class, newRequestKey());
    }

    /**
     * Asks the vault which of this player's {@code Stored} items may be checked
     * out into {@code gameId}.
     *
     * <p>No request body, deliberately: the game is named in the path and the
     * handler evaluates every one of the caller's own {@code Stored} items
     * itself, reading nothing from the body. {@code dashboard/src/api.ts}'s
     * {@code getEligibility} posts with no {@code body} for the same reason, and
     * this stays byte-for-byte the same request so the two clients cannot drift.
     *
     * <p>The list is the vault's opinion at one moment, not a reservation.
     * {@link #createSession} re-validates every id server-side inside its own
     * transaction, so a verdict that has gone stale by the time the player
     * presses the button comes back as a 400 rather than a bad checkout.
     */
    public List<EligibilityResult> getEligibility(String gameId) throws IOException, InterruptedException {
        EligibilityResult[] result = request("POST", "/api/games/" + gameId + "/eligibility", null, EligibilityResult[].class);
        return result == null ? List.of() : List.of(result);
    }

    public SessionResponse createSession(String gameId, List<String> itemIds) throws IOException, InterruptedException {
        return request("POST", "/api/sessions", Map.of("gameId", gameId, "itemIds", itemIds), SessionResponse.class);
    }

    public SessionResponse getSession(String sessionId) throws IOException, InterruptedException {
        return request("GET", "/api/sessions/" + sessionId, null, SessionResponse.class);
    }

    public SessionResponse getActiveSession(String gameId) throws IOException, InterruptedException {
        return request("GET", "/api/players/me/sessions/active?gameId=" + gameId, null, SessionResponse.class);
    }

    /**
     * Keeps a session alive. If it was claimed with a different {@code claimId},
     * the vault answers 409 and changes nothing. An unclaimed session, and a
     * vault older than this field, ignore it.
     */
    public void heartbeat(String sessionId, List<LiveItemState> states, String claimId) throws IOException, InterruptedException {
        request("POST", "/api/sessions/" + sessionId + "/heartbeat", Map.of("items", states, "claimId", claimId), Void.class);
    }

    /**
     * Makes this game client the only one that may give out and reconcile the
     * session's items. Also counts as a heartbeat, and may be repeated with the
     * same {@code claimId}. Answers 409 if another client has claimed the
     * session, and 404 if it is not Active or the vault predates this route.
     */
    public void claimSession(String sessionId, String claimId) throws IOException, InterruptedException {
        ClaimResponse response;
        try {
            response = request("POST", "/api/sessions/" + sessionId + "/claim", Map.of("claimId", claimId),
                ClaimResponse.class);
        } catch (JsonParseException e) {
            response = null;
        } catch (VaultApiException e) {
            if (e.statusCode < 200 || e.statusCode >= 300) {
                throw e;
            }
            response = null;
        }
        // A vault without this route can answer 200 with its web page, so only
        // an explicit confirmation counts.
        if (response == null || !response.claimed()) {
            throw new VaultApiException(404, "the vault did not confirm the claim");
        }
    }

    private record ClaimResponse(boolean claimed) {
    }

    /**
     * Closes a session. If it was claimed with a different {@code claimId}, the
     * vault answers 409 and changes nothing. An unclaimed session ignores it.
     * {@code null} means this process has not claimed the session: the vault
     * then closes it only if nobody has.
     */
    public void reconcile(String sessionId, List<LiveItemState> states, String claimId) throws IOException, InterruptedException {
        request("POST", "/api/sessions/" + sessionId + "/reconcile",
            claimId == null ? Map.of("items", states) : Map.of("items", states, "claimId", claimId), Void.class);
    }

    public List<ShopListing> getShopListing(String gameId) throws IOException, InterruptedException {
        ShopListing[] result = request("GET", "/api/shop/" + gameId, null, ShopListing[].class);
        return result == null ? List.of() : List.of(result);
    }

    public WalletResponse getWallet() throws IOException, InterruptedException {
        return request("GET", "/api/players/me/wallet", null, WalletResponse.class);
    }

    public List<CanonicalItem> getMyItems() throws IOException, InterruptedException {
        CanonicalItem[] result = request("GET", "/api/players/me/items?gameId=minecraft", null, CanonicalItem[].class);
        return result == null ? List.of() : List.of(result);
    }

    public void buyShopItem(String gameId, String subcategory, long quantity) throws IOException, InterruptedException {
        buyShopItem(gameId, subcategory, quantity, newRequestKey());
    }

    /** Sending the same key again never buys a second time. */
    public void buyShopItem(String gameId, String subcategory, long quantity, String requestKey)
            throws IOException, InterruptedException {
        keyedRequest("/api/shop/" + gameId + "/buy", Map.of("subcategory", subcategory, "quantity", quantity),
            Void.class, requestKey);
    }

    public void sellShopItem(String gameId, String subcategory, long quantity) throws IOException, InterruptedException {
        sellShopItem(gameId, subcategory, quantity, newRequestKey());
    }

    /** Sending the same key again never sells a second time. */
    public void sellShopItem(String gameId, String subcategory, long quantity, String requestKey)
            throws IOException, InterruptedException {
        keyedRequest("/api/shop/" + gameId + "/sell", Map.of("subcategory", subcategory, "quantity", quantity),
            Void.class, requestKey);
    }

    /**
     * Sells a stack the player is physically holding, without it ever having
     * been imported. Named the way the game names it — the vault resolves the
     * native item id to a shop subcategory itself, via the same catalog lookup
     * the import endpoint uses, so the mod never has to know or duplicate that
     * mapping.
     *
     * <p>{@code Void} rather than the balance the endpoint actually returns:
     * the only caller ({@code ShopTab}'s inventory run) needs to know whether
     * a given stack sold, because that is what decides whether it may destroy
     * the physical item, and it walks a whole inventory — the intermediate
     * balances are noise. A caller that wants the balance reads it from
     * {@link #getWallet()} the way {@code WalletHud} does. Same shape
     * {@link #sellShopItem} already takes, for the same reason.
     *
     * <p>Rejections come back as a {@link VaultApiException} with
     * {@code statusCode == 400} (an unmapped item, or one whose subcategory
     * the shop does not price); anything else means the vault itself is
     * unhealthy. Callers are expected to treat those two very differently.
     */
    public void sellDirectItem(String gameId, String nativeItemId, long quantity) throws IOException, InterruptedException {
        sellDirectItem(gameId, nativeItemId, quantity, newRequestKey());
    }

    /** Sending the same key again never pays a second time. */
    public void sellDirectItem(String gameId, String nativeItemId, long quantity, String requestKey)
            throws IOException, InterruptedException {
        keyedRequest("/api/shop/" + gameId + "/sell-direct",
            Map.of("nativeItemId", nativeItemId, "quantity", quantity), Void.class, requestKey);
    }

    /** Package-private for {@code VaultApiClientTest}, to check the http/https version selection without a live TLS server. */
    HttpClient.Version httpVersionForTests() {
        return http.version();
    }
}
