package dev.nategriff.mmocpg;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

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
     * evidence no longer supports — 15s was plausibly clipping requests that
     * were merely slow, not actually hung. This does not turn a real hang
     * into a longer freeze: {@code ShopTab.dispatchTrade} already shows a
     * pending status line and disables the row the instant a trade is
     * clicked (before this budget starts), so the player is never left with
     * <em>no</em> indication something is happening while it runs — just a
     * longer window before a genuinely stuck request is reported as failed.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final String baseUrl;
    private final String bearerToken; // null before linking completes
    /**
     * Pinned to HTTP/1.1. The JDK client defaults to {@code Version.HTTP_2},
     * which over a plain {@code http://} origin means it opens the connection
     * and attempts an h2c upgrade (an {@code Upgrade: h2c} request, or prior
     * knowledge) before falling back. The vault is a stock Go {@code net/http}
     * server, which serves HTTP/1.1 only over cleartext — Go's HTTP/2 support
     * is TLS/ALPN-gated unless h2c is wired up explicitly, and
     * {@code cmd/vault/main.go} does not. So that negotiation can only ever
     * fail, and pinning removes it from the connection setup path entirely
     * rather than leaving it as one more thing that can stall a first request.
     *
     * <p>Shared across every {@code VaultApiClient} instance rather than built
     * per-instance. Callers like {@code LinkManager.buildClient()} and
     * {@code WalletHud.pollTick()} construct a fresh {@code VaultApiClient}
     * on every call specifically so the bearer token stays current (see
     * those classes' javadoc), but an {@code HttpClient} is a heavyweight
     * object — its own selector thread, executor, and connection pool — and
     * carries no per-instance state of its own (the token lives in the
     * per-request header below, not here), so there is nothing per-instance
     * about it to isolate. Making it {@code static} lets repeated
     * reconstruction stay cheap and lets consecutive requests to the same
     * host reuse a pooled connection instead of paying for a fresh TCP
     * handshake every time.
     */
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(CONNECT_TIMEOUT)
        .build();
    private final Gson gson = new Gson();

    public VaultApiClient(String baseUrl, String bearerToken) {
        this.baseUrl = baseUrl;
        this.bearerToken = bearerToken;
    }

    public record LinkStartResponse(String code, @SerializedName("expiresAt") String expiresAt) {}
    public record LinkPollResponse(String status, String token, @SerializedName("playerId") String playerId) {}
    public record EnchantmentReport(String id, long level) {}
    public record ImportItem(
        @SerializedName("nativeItemId") String nativeItemId, long quantity,
        @SerializedName("currentDurability") Long currentDurability,
        @SerializedName("maxDurability") Long maxDurability,
        List<EnchantmentReport> enchantments
    ) {}
    public record CanonicalItem(
        String id, String category, String subcategory, long tier,
        String material, List<String> tags, long quantity, @SerializedName("vaultState") String vaultState
    ) {}
    public record WalletResponse(long balance) {}
    public record ImportRejection(@SerializedName("nativeItemId") String nativeItemId, String reason) {}
    public record ImportResult(List<CanonicalItem> imported, List<ImportRejection> rejected) {}
    public record LiveItemState(@SerializedName("itemId") String itemId, Double durability, Long quantity) {}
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
    public record ShopListing(String category, String subcategory, @SerializedName("sellPrice") long sellPrice, @SerializedName("buyPrice") long buyPrice) {}

    private <T> T request(String method, String path, Object body, Class<T> responseType) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .header("Content-Type", "application/json")
            .timeout(REQUEST_TIMEOUT);
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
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
        long startNanos = System.nanoTime();
        HttpResponse<String> resp;
        try {
            resp = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            MmoCpgMod.LOGGER.debug("vault {} {} failed after {}ms: {}",
                method, path, elapsedMillis(startNanos), e.toString());
            throw e;
        }
        MmoCpgMod.LOGGER.debug("vault {} {} -> {} in {}ms", method, path, resp.statusCode(), elapsedMillis(startNanos));

        if (resp.statusCode() >= 400) {
            throw new VaultApiException(resp.statusCode(), resp.body());
        }
        if (responseType == Void.class) {
            return null;
        }
        return gson.fromJson(resp.body(), responseType);
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    public static class VaultApiException extends IOException {
        public final int statusCode;
        public VaultApiException(int statusCode, String body) {
            super("vault API error " + statusCode + ": " + body);
            this.statusCode = statusCode;
        }
    }

    public LinkStartResponse linkStart() throws IOException, InterruptedException {
        return request("POST", "/api/adapter/link/start", null, LinkStartResponse.class);
    }

    public LinkPollResponse linkPoll(String code) throws IOException, InterruptedException {
        return request("GET", "/api/adapter/link/poll?code=" + code, null, LinkPollResponse.class);
    }

    public ImportResult importItems(List<ImportItem> items) throws IOException, InterruptedException {
        return request("POST", "/api/players/me/items/import", Map.of("gameId", "minecraft", "items", items), ImportResult.class);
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
        return List.of(result);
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

    public void heartbeat(String sessionId, List<LiveItemState> states) throws IOException, InterruptedException {
        request("POST", "/api/sessions/" + sessionId + "/heartbeat", Map.of("items", states), Void.class);
    }

    public void reconcile(String sessionId, List<LiveItemState> states) throws IOException, InterruptedException {
        request("POST", "/api/sessions/" + sessionId + "/reconcile", Map.of("items", states), Void.class);
    }

    public List<ShopListing> getShopListing(String gameId) throws IOException, InterruptedException {
        ShopListing[] result = request("GET", "/api/shop/" + gameId, null, ShopListing[].class);
        return List.of(result);
    }

    public WalletResponse getWallet() throws IOException, InterruptedException {
        return request("GET", "/api/players/me/wallet", null, WalletResponse.class);
    }

    public List<CanonicalItem> getMyItems() throws IOException, InterruptedException {
        CanonicalItem[] result = request("GET", "/api/players/me/items", null, CanonicalItem[].class);
        return List.of(result);
    }

    public void buyShopItem(String gameId, String subcategory, long quantity) throws IOException, InterruptedException {
        request("POST", "/api/shop/" + gameId + "/buy", Map.of("subcategory", subcategory, "quantity", quantity), Void.class);
    }

    public void sellShopItem(String gameId, String subcategory, long quantity) throws IOException, InterruptedException {
        request("POST", "/api/shop/" + gameId + "/sell", Map.of("subcategory", subcategory, "quantity", quantity), Void.class);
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
        request("POST", "/api/shop/" + gameId + "/sell-direct", Map.of("nativeItemId", nativeItemId, "quantity", quantity), Void.class);
    }
}
