package dev.nategriff.mmocpg;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void linkStartParsesCodeAndExpiry() throws IOException, InterruptedException {
        respondJson("/api/adapter/link/start", "{\"code\":\"ABCD1234\",\"expiresAt\":\"2026-08-03T12:00:00Z\"}");
        VaultApiClient.LinkStartResponse resp = client.linkStart();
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

        VaultApiClient.VaultApiException ex = assertThrows(VaultApiClient.VaultApiException.class, client::linkStart);
        assertEquals(400, ex.statusCode);
        assertTrue(ex.getMessage().contains("invalid or expired code"));
    }
}
