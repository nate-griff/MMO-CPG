package dev.nategriff.mmocpg;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VaultApiClientTest {
    private HttpServer server;
    private VaultApiClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        client = new VaultApiClient("http://localhost:" + server.getAddress().getPort(), "test-token");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void respondJson(String path, String json) {
        server.createContext(path, exchange -> {
            byte[] body = json.getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
    }

    /**
     * A literal bodyless 2xx — {@code Content-Length: -1}, no bytes written at
     * all, matching {@code ShopTabTest}'s {@code acceptAt} helper. This is what
     * a reverse proxy returning an empty 200 (or a vault that restarted
     * mid-request and got fronted by a proxy default) actually produces on the
     * wire, as opposed to a hand-constructed {@code "null"} string standing in
     * for it.
     */
    private void respondBodyless(String path) {
        server.createContext(path, exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
    }

    @Test
    void linkStartParsesCodeAndExpiry() throws IOException, InterruptedException {
        respondJson("/api/adapter/link/start", "{\"code\":\"ABCD1234\",\"expiresAt\":\"2026-08-03T12:00:00Z\"}");
        VaultApiClient.LinkStartResponse resp = client.linkStart("id-1", "alex");
        assertEquals("ABCD1234", resp.code());
        assertEquals("2026-08-03T12:00:00Z", resp.expiresAt());
    }

    @Test
    void importItemsSendsBearerTokenAndParsesResult() throws IOException, InterruptedException {
        server.createContext("/api/players/me/items/import", exchange -> {
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            String requestBody = new String(exchange.getRequestBody().readAllBytes());
            assertTrue(requestBody.contains("\"nativeItemId\":\"minecraft:diamond_sword\""));
            assertTrue(requestBody.contains("\"quantity\":1"));
            assertTrue(requestBody.contains("\"currentDurability\":1561"));
            assertTrue(requestBody.contains("\"maxDurability\":1561"));
            assertTrue(requestBody.contains("\"id\":\"sharpness\""));
            assertTrue(requestBody.contains("\"level\":5"));

            byte[] body = "{\"imported\":[{\"id\":\"item-1\",\"subcategory\":\"Sword\",\"tier\":10,\"quantity\":1,\"vaultState\":\"Stored\",\"tags\":[\"enchant:sharpness:5\"]}],\"rejected\":[]}".getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        VaultApiClient.ImportResult result = client.importItems(List.of(
            new VaultApiClient.ImportItem("minecraft:diamond_sword", 1, 1561L, 1561L, List.of(new VaultApiClient.EnchantmentReport("sharpness", 5)))
        ));
        assertEquals(1, result.imported().size());
        assertEquals("Sword", result.imported().get(0).subcategory());
        assertTrue(result.rejected().isEmpty());
    }

    /**
     * The literal body the Go {@code SessionsHandler.Get} writes, not a
     * convenient approximation of it.
     *
     * <p>This shape has already produced one Critical bug: the tab originally read
     * items off {@code GET /api/players/me/sessions/active}, whose handler writes
     * only {@code {id, gameId, status}}, so Gson left {@code items()} null and the
     * whole claim path was unreachable. The two structural traps are that
     * {@code nativeItemId} and {@code durabilityFraction} sit on the *entry*
     * (Go's {@code sessionItemResponse}) while everything else sits one level down
     * under {@code item} (Go's {@code models.CanonicalItem}), and that
     * {@code durabilityFraction}/{@code material} are {@code omitempty} — a
     * shop-bought item genuinely arrives without them.
     */
    @Test
    void getSessionParsesNestedItemEnvelope() throws IOException, InterruptedException {
        respondJson("/api/sessions/session-1", """
            {
              "id": "session-1",
              "gameId": "minecraft",
              "status": "Active",
              "items": [
                {
                  "item": {
                    "id": "item-1",
                    "ownerId": "player-1",
                    "category": "Weapon",
                    "subcategory": "Sword",
                    "tier": 10,
                    "material": "Diamond",
                    "stats": {"power": 7, "durability": 0.5},
                    "quantity": 1,
                    "originGame": "minecraft",
                    "originItemId": "minecraft:diamond_sword",
                    "tags": ["enchant:sharpness:5", "enchant:unbreaking:3"],
                    "vaultState": "CheckedOut"
                  },
                  "nativeItemId": "minecraft:diamond_sword",
                  "durabilityFraction": 0.5
                },
                {
                  "item": {
                    "id": "item-2",
                    "ownerId": "player-1",
                    "category": "Resource",
                    "subcategory": "Coal",
                    "tier": 1,
                    "stats": {},
                    "quantity": 32,
                    "originGame": "shop",
                    "originItemId": "shop:Coal",
                    "tags": [],
                    "vaultState": "CheckedOut"
                  },
                  "nativeItemId": "minecraft:coal"
                }
              ]
            }
            """);

        VaultApiClient.SessionResponse resp = client.getSession("session-1");

        assertEquals("session-1", resp.id());
        assertEquals("minecraft", resp.gameId());
        assertEquals("Active", resp.status());
        assertEquals(2, resp.items().size());

        VaultApiClient.SessionItem sword = resp.items().get(0);
        assertEquals("minecraft:diamond_sword", sword.nativeItemId());
        assertEquals(0.5, sword.durabilityFraction());
        assertEquals(List.of("enchant:sharpness:5", "enchant:unbreaking:3"), sword.item().tags());
        assertEquals("item-1", sword.item().id());
        assertEquals("Sword", sword.item().subcategory());
        assertEquals("Diamond", sword.item().material());
        assertEquals(1, sword.item().quantity());
        assertEquals("CheckedOut", sword.item().vaultState());

        // The shop-bought stack: `material` and `durabilityFraction` are both
        // omitempty on the Go side, so both must survive as null rather than
        // throwing or defaulting to something buildGiveCommand would act on.
        VaultApiClient.SessionItem coal = resp.items().get(1);
        assertEquals("minecraft:coal", coal.nativeItemId());
        assertNull(coal.durabilityFraction());
        assertNull(coal.item().material());
        assertEquals(32, coal.item().quantity());
        assertTrue(coal.item().tags().isEmpty());
    }

    /**
     * The counterpart trap: the active-session lookup deliberately carries no
     * items, so anything reading {@code items()} off it sees null. That is why
     * {@code CheckoutTab.build} makes two calls.
     */
    @Test
    void getActiveSessionParsesIdWithoutItems() throws IOException, InterruptedException {
        respondJson("/api/players/me/sessions/active",
            "{\"id\":\"session-1\",\"gameId\":\"minecraft\",\"status\":\"Active\"}");

        VaultApiClient.SessionResponse resp = client.getActiveSession("minecraft");

        assertEquals("session-1", resp.id());
        assertEquals("minecraft", resp.gameId());
        assertEquals("Active", resp.status());
        assertNull(resp.items());
    }

    /**
     * {@code POST /api/games/{gameId}/eligibility} names the game in the path
     * and takes no request body at all — the Go handler
     * ({@code SessionsHandler.Eligibility}) never reads one, evaluating every
     * one of the caller's own {@code Stored} items server-side instead. The
     * dashboard's {@code getEligibility} posts with no {@code body} for the same
     * reason, and this pins that the mod agrees.
     */
    @Test
    void getEligibilityPostsAnEmptyBodyToTheGameScopedPath() throws IOException, InterruptedException {
        StringBuilder captured = new StringBuilder();
        server.createContext("/api/games/minecraft/eligibility", exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            captured.append(new String(exchange.getRequestBody().readAllBytes()));
            byte[] body = ("[{\"itemId\":\"item-1\",\"eligible\":true},"
                + "{\"itemId\":\"item-2\",\"eligible\":false,\"reason\":\"tier too high\"}]").getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        List<VaultApiClient.EligibilityResult> results = client.getEligibility("minecraft");

        assertEquals("", captured.toString());
        assertEquals(2, results.size());
        assertEquals("item-1", results.get(0).itemId());
        assertTrue(results.get(0).eligible());
        // `reason` carries `omitempty`, so an eligible verdict simply has no such key.
        assertNull(results.get(0).reason());
        assertFalse(results.get(1).eligible());
        assertEquals("tier too high", results.get(1).reason());
    }

    // ------------------------------------------------------------------
    // null/empty 2xx body handling (issue #73 part 1). `request()` returns
    // Gson's `null` for a literal-bodyless or literal-`null` 2xx body — a
    // reverse proxy returning an empty 200, or a vault restart mid-request,
    // both produce exactly this on the wire. Each array-returning method must
    // hand that back as an empty list, not `List.of(null)`'s
    // NullPointerException (which the caller's `catch (Exception e)` used to
    // swallow into a raw "...: null" status line instead of a clean empty
    // state).
    // ------------------------------------------------------------------

    @Test
    void getEligibilityReturnsEmptyListOnBodylessResponse() throws IOException, InterruptedException {
        respondBodyless("/api/games/minecraft/eligibility");
        assertEquals(List.of(), client.getEligibility("minecraft"));
    }

    @Test
    void getEligibilityReturnsEmptyListOnLiteralNullBody() throws IOException, InterruptedException {
        respondJson("/api/games/minecraft/eligibility", "null");
        assertEquals(List.of(), client.getEligibility("minecraft"));
    }

    @Test
    void getShopListingReturnsEmptyListOnBodylessResponse() throws IOException, InterruptedException {
        respondBodyless("/api/shop/minecraft");
        assertEquals(List.of(), client.getShopListing("minecraft"));
    }

    @Test
    void getShopListingReturnsEmptyListOnLiteralNullBody() throws IOException, InterruptedException {
        respondJson("/api/shop/minecraft", "null");
        assertEquals(List.of(), client.getShopListing("minecraft"));
    }

    @Test
    void getMyItemsReturnsEmptyListOnBodylessResponse() throws IOException, InterruptedException {
        respondBodyless("/api/players/me/items");
        assertEquals(List.of(), client.getMyItems());
    }

    @Test
    void getMyItemsReturnsEmptyListOnLiteralNullBody() throws IOException, InterruptedException {
        respondJson("/api/players/me/items", "null");
        assertEquals(List.of(), client.getMyItems());
    }

    @Test
    void reconcileSendsItemStatesWithZeroQuantity() throws IOException, InterruptedException {
        StringBuilder captured = new StringBuilder();
        server.createContext("/api/sessions/session-1/reconcile", exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            captured.append(new String(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        client.reconcile("session-1", List.of(new VaultApiClient.LiveItemState("item-1", null, 0L)), "claim-1");

        assertTrue(captured.toString().contains("\"itemId\":\"item-1\""));
        // 0, not omitted: the vault reads `quantity <= 0` as Consumed, and an
        // omitted quantity means "unchanged" instead.
        assertTrue(captured.toString().contains("\"quantity\":0"));
        assertTrue(captured.toString().contains("\"claimId\":\"claim-1\""));
    }

    @Test
    void claimSessionPostsTheClaimIdAndReportsAConflict() throws IOException, InterruptedException {
        StringBuilder captured = new StringBuilder();
        server.createContext("/api/sessions/session-1/claim", exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            captured.append(new String(exchange.getRequestBody().readAllBytes()));
            boolean first = captured.toString().equals("{\"claimId\":\"claim-1\"}");
            if (first) {
                byte[] body = "{\"claimed\":true}".getBytes();
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.sendResponseHeaders(409, -1);
            }
            exchange.close();
        });

        client.claimSession("session-1", "claim-1");

        assertEquals("{\"claimId\":\"claim-1\"}", captured.toString());
        VaultApiClient.VaultApiException ex = assertThrows(VaultApiClient.VaultApiException.class,
            () -> client.claimSession("session-1", "claim-2"));
        assertEquals(409, ex.statusCode);
    }

    @Test
    void claimSessionRefusesAnOlderVaultsWebPage() {
        server.createContext("/api/sessions/session-1/claim", exchange -> {
            byte[] body = "<!doctype html><html></html>".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        VaultApiClient.VaultApiException ex = assertThrows(VaultApiClient.VaultApiException.class,
            () -> client.claimSession("session-1", "claim-1"));
        assertEquals(404, ex.statusCode);
    }

    @Test
    void aTrailingSlashOnTheBaseUrlMakesNoDifference() throws IOException, InterruptedException {
        List<String> paths = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            byte[] body = "{\"balance\":5}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        String base = "http://localhost:" + server.getAddress().getPort();

        assertEquals(5, new VaultApiClient(base + "/", "test-token").getWallet().balance());
        assertEquals(5, new VaultApiClient(base + "/vault/ ", "test-token").getWallet().balance());

        assertEquals(List.of("/api/players/me/wallet", "/vault/api/players/me/wallet"), paths);
    }

    /** Calls that return nothing must not read an answer from something other than the vault as success. */
    @Test
    void aRedirectIsAFailureEvenWhenNoBodyIsExpected() {
        server.createContext("/api/shop/minecraft/sell-direct", exchange -> {
            exchange.getResponseHeaders().set("Location", "https://vault.example.com/");
            exchange.sendResponseHeaders(301, -1);
            exchange.close();
        });

        VaultApiClient.VaultApiException ex = assertThrows(VaultApiClient.VaultApiException.class,
            () -> client.sellDirectItem("minecraft", "minecraft:coal", 1));
        assertEquals(301, ex.statusCode);
        assertTrue(ex.getMessage().contains("redirects"), ex.getMessage());
    }

    @Test
    void aWebPageIsAFailureEvenWhenNoBodyIsExpected() {
        server.createContext("/api/sessions/session-1/", exchange -> {
            byte[] body = "<!doctype html><html></html>".getBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        VaultApiClient.VaultApiException ex = assertThrows(VaultApiClient.VaultApiException.class,
            () -> client.reconcile("session-1", List.of(), "claim-1"));
        assertTrue(ex.getMessage().contains("web page"), ex.getMessage());

        VaultApiClient.VaultApiException claim = assertThrows(VaultApiClient.VaultApiException.class,
            () -> client.claimSession("session-1", "claim-1"));
        assertEquals(404, claim.statusCode, "a vault without the claim route still reads as one that refused it");
    }

    @Test
    void linkStartThrowsVaultApiExceptionOnHttpError() {
        server.createContext("/api/adapter/link/start", exchange -> {
            byte[] body = "invalid or expired code".getBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(400, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        VaultApiClient.VaultApiException ex = assertThrows(VaultApiClient.VaultApiException.class,
            () -> client.linkStart("id-1", "alex"));
        assertEquals(400, ex.statusCode);
        assertTrue(ex.getMessage().contains("invalid or expired code"));
    }

    @Test
    void errorMessagesStayShortEnoughToDraw() {
        String page = "<html>" + "x".repeat(5000) + "</html>";
        VaultApiClient.VaultApiException web = new VaultApiClient.VaultApiException(502, page);
        assertEquals("vault API error 502: (web page)", web.getMessage());
        assertEquals(page, web.body);

        VaultApiClient.VaultApiException text = new VaultApiClient.VaultApiException(500, "y".repeat(5000));
        assertTrue(text.getMessage().length() < 250, text.getMessage());
    }

    // ------------------------------------------------------------------
    // HTTP/1.1 vs HTTP/2 client selection (issue #57). No real TLS server
    // here — ALPN negotiation is JDK/OS-level and out of scope for a unit
    // test; this only checks the constructor picked the version this class's
    // javadoc says it should for a given base URL scheme.
    // ------------------------------------------------------------------

    @Test
    void anHttpsBaseUrlSelectsHttp2() {
        assertEquals(java.net.http.HttpClient.Version.HTTP_2,
            new VaultApiClient("https://vault.example.com", "test-token").httpVersionForTests());
    }

    @Test
    void aPlainHttpBaseUrlSelectsHttp1_1() {
        // client itself, built in setUp with an http:// URL against the local
        // fake server, already exercises this — asserted here explicitly so
        // this file's own version-selection tests are self-contained.
        assertEquals(java.net.http.HttpClient.Version.HTTP_1_1, client.httpVersionForTests());
    }

    @Test
    void aNullBaseUrlFallsBackToHttp1_1() {
        assertEquals(java.net.http.HttpClient.Version.HTTP_1_1,
            new VaultApiClient(null, "test-token").httpVersionForTests());
    }

    /** Answers 500 once and then 200, recording the key each attempt carried. */
    private java.util.List<String> failOnce(boolean advertisesKeys) {
        java.util.List<String> keys = new java.util.concurrent.CopyOnWriteArrayList<>();
        server.createContext("/api/shop/minecraft/sell-direct", exchange -> {
            keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            int status = keys.size() == 1 ? 500 : 200;
            byte[] body = "{\"balance\":1}".getBytes();
            if (advertisesKeys) {
                exchange.getResponseHeaders().set("X-Request-Keys", "1");
            }
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        return keys;
    }

    @Test
    void aFailedSaleIsSentAgainUnderTheSameKey() throws Exception {
        long[] delays = VaultApiClient.retryDelaysMillis;
        VaultApiClient.retryDelaysMillis = new long[] {0, 0};
        try {
            java.util.List<String> keys = failOnce(true);

            client.sellDirectItem("minecraft", "minecraft:coal", 1);

            assertEquals(2, keys.size());
            assertEquals(keys.get(0), keys.get(1));
        } finally {
            VaultApiClient.retryDelaysMillis = delays;
        }
    }

    @Test
    void aVaultThatDoesNotKnowAboutKeysIsNotRetried() throws Exception {
        respondJson("/api/players/me/wallet", "{\"balance\":1}");
        client.getWallet(); // a success without the header forgets any earlier vault on this port
        java.util.List<String> keys = failOnce(false);

        assertThrows(VaultApiClient.VaultApiException.class,
            () -> client.sellDirectItem("minecraft", "minecraft:coal", 1));

        assertEquals(1, keys.size());
    }

    @Test
    void aFailedHoldIsSentAgainUnderTheSameKey() throws Exception {
        long[] delays = VaultApiClient.retryDelaysMillis;
        VaultApiClient.retryDelaysMillis = new long[] {0, 0};
        java.util.List<String> keys = new java.util.ArrayList<>();
        server.createContext("/api/players/me/items/import/hold", exchange -> {
            keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            byte[] body = "{\"held\":[],\"rejected\":[]}".getBytes();
            exchange.getResponseHeaders().set("X-Request-Keys", "1");
            exchange.sendResponseHeaders(keys.size() == 1 ? 500 : 200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        try {
            client.holdItem(new VaultApiClient.ImportItem("minecraft:coal", 1, null, null, java.util.List.of()));

            assertEquals(2, keys.size());
            assertEquals(keys.get(0), keys.get(1));
        } finally {
            VaultApiClient.retryDelaysMillis = delays;
        }
    }

    @Test
    void aVaultThatStallsInTheMiddleOfAnAnswerIsGivenUpOn() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/api/players/me/wallet", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        long usual = VaultApiClient.answerTimeoutMillis;
        VaultApiClient.answerTimeoutMillis = 500;
        try {
            assertThrows(HttpTimeoutException.class,
                () -> assertTimeoutPreemptively(Duration.ofSeconds(5), () -> client.getWallet()));
        } finally {
            VaultApiClient.answerTimeoutMillis = usual;
            release.countDown();
        }
    }

    @Test
    void anAnswerTooLongToBeTheVaultsIsNotRead() {
        respondJson("/api/players/me/wallet",
            " ".repeat(VaultApiClient.MAX_ANSWER_BYTES) + "{\"balance\":1}");

        IOException refused = assertThrows(IOException.class, () -> client.getWallet());

        assertTrue(refused.getMessage().contains("too long"), refused.getMessage());
    }

    @Test
    void aLongAnswerWithinTheLimitIsRead() throws IOException, InterruptedException {
        respondJson("/api/players/me/wallet", " ".repeat(1_000_000) + "{\"balance\":7}");

        assertEquals(7, client.getWallet().balance());
    }
}
