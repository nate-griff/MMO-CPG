package dev.nategriff.mmocpg.server;

import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.VaultApiClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Answers each route with one fixed body, and keeps the last thing it was sent there. */
final class TestVault implements AutoCloseable {
    static final String PLAYER = "player-1";

    private final HttpServer server;
    private final Map<String, String> answers;
    final Map<String, String> received = new ConcurrentHashMap<>();

    TestVault(Map<String, String> answers) throws IOException {
        this.answers = answers;
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            received.put(path, new String(exchange.getRequestBody().readAllBytes()));
            byte[] body = answers.getOrDefault(path, "no such route").getBytes();
            exchange.getResponseHeaders().set("X-Request-Keys", "1");
            exchange.sendResponseHeaders(answers.containsKey(path) ? 200 : 404, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    VaultApiClient client(String playerId) {
        return VaultApiClient.forServer(url(), "ab".repeat(32), playerId);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
