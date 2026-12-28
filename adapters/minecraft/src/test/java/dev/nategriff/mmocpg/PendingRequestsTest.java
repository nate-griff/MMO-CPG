package dev.nategriff.mmocpg;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PendingRequestsTest {
    private static final VaultApiClient.ImportItem COAL =
        new VaultApiClient.ImportItem("minecraft:coal", 8, null, null, null);
    private static final String IMPORT = "/api/players/me/items/import";
    private static final String SELL = "/api/shop/minecraft/sell-direct";

    @TempDir
    Path dir;

    private HttpServer server;
    private VaultApiClient client;
    private long[] delays;
    private final List<String> keys = new ArrayList<>();
    private volatile String playerId = "player-1";
    private volatile boolean keyedVault = true;

    @BeforeEach
    void setUp() throws IOException {
        delays = VaultApiClient.retryDelaysMillis;
        VaultApiClient.retryDelaysMillis = new long[] {0, 0};
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.start();
        server.createContext("/api/players/me", exchange -> {
            byte[] body = ("{\"id\":\"" + playerId + "\"}").getBytes(StandardCharsets.UTF_8);
            if (keyedVault) {
                exchange.getResponseHeaders().set("X-Request-Keys", "1");
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        client = client("token");
    }

    @AfterEach
    void tearDown() {
        VaultApiClient.retryDelaysMillis = delays;
        server.stop(0);
    }

    private VaultApiClient client(String token) {
        return new VaultApiClient("http://localhost:" + server.getAddress().getPort(), token);
    }

    private void answer(String path, int status, String json) {
        server.createContext(path, exchange -> {
            synchronized (keys) {
                keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            }
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("X-Request-Keys", "1");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
    }

    private PendingRequests keptSale(String key) throws Exception {
        PendingRequests pending = new PendingRequests(dir);
        pending.keep(client, PendingRequests.Kind.SELL, COAL, key);
        pending.release(key);
        return pending;
    }

    @Test
    void aKeptRequestSurvivesARestartAndIsSentUnderTheSameKey() throws Exception {
        keptSale("key-1");
        PendingRequests reloaded = new PendingRequests(dir);
        answer(SELL, 200, "{\"balance\":280}");

        reloaded.resend(client);

        assertEquals(List.of("key-1"), keys);
        assertEquals(0, reloaded.waitingCount());
        assertEquals(0, new PendingRequests(dir).waitingCount());
    }

    @Test
    void aServerErrorKeepsTheRequest() throws Exception {
        PendingRequests pending = keptSale("key-1");
        answer(SELL, 500, "failed");

        pending.resend(client);

        assertEquals(1, pending.waitingCount());
        assertEquals(List.of("key-1", "key-1", "key-1"), keys);
    }

    @Test
    void aRefusalEndsTheRequest() throws Exception {
        PendingRequests pending = keptSale("key-1");
        answer(SELL, 400, "item not sellable");

        pending.resend(client);

        assertEquals(0, pending.waitingCount());
    }

    @Test
    void anImportWaitsForRoomInAFullVault() throws Exception {
        PendingRequests pending = new PendingRequests(dir);
        pending.keep(client, PendingRequests.Kind.IMPORT, COAL, "key-1");
        pending.release("key-1");
        answer(IMPORT, 200,
            "{\"imported\":[],\"rejected\":[{\"nativeItemId\":\"minecraft:coal\",\"reason\":\"vault full\"}]}");

        pending.resend(client);

        assertEquals(1, pending.waitingCount());
    }

    @Test
    void anotherPlayersRequestIsNotSent() throws Exception {
        PendingRequests pending = keptSale("key-1");
        answer(SELL, 200, "{\"balance\":280}");
        playerId = "player-2";

        pending.resend(client("another-token"));

        assertTrue(keys.isEmpty());
        assertEquals(1, pending.waitingCount());
    }

    @Test
    void aRequestStillBeingSentIsLeftAlone() throws Exception {
        PendingRequests pending = new PendingRequests(dir);
        pending.keep(client, PendingRequests.Kind.SELL, COAL, "key-1");
        answer(SELL, 200, "{\"balance\":280}");

        pending.resend(client);

        assertTrue(keys.isEmpty());
    }

    @Test
    void nothingIsKeptForAVaultThatDoesNotKnowAboutKeys() throws Exception {
        keyedVault = false;
        client.refreshPlayerId();
        PendingRequests pending = new PendingRequests(dir);

        pending.keep(client, PendingRequests.Kind.SELL, COAL, "key-1");

        assertEquals(false, pending.release("key-1"));
    }

    @Test
    void nothingIsResentToAVaultThatNoLongerKnowsAboutKeys() throws Exception {
        PendingRequests pending = keptSale("key-1");
        answer(SELL, 200, "{\"balance\":280}");
        keyedVault = false;

        pending.resend(client);

        assertTrue(keys.isEmpty());
        assertEquals(1, pending.waitingCount());
    }

    @Test
    void anAnswerThatIsNotFromTheVaultDoesNotEndTheRequest() throws Exception {
        PendingRequests pending = keptSale("key-1");
        server.createContext(SELL, exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        pending.resend(client);

        assertEquals(1, pending.waitingCount());
    }

    @Test
    void anUnreadableFileIsKeptAside() throws Exception {
        Files.writeString(dir.resolve(PendingRequests.STORAGE_FILE_NAME), "{not json");

        PendingRequests pending = new PendingRequests(dir);

        assertEquals(0, pending.waitingCount());
        assertTrue(Files.exists(dir.resolve(PendingRequests.STORAGE_FILE_NAME + ".unreadable")));
    }
}
