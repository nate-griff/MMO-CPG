package dev.nategriff.mmocpg.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.nategriff.mmocpg.RetryDelays;
import dev.nategriff.mmocpg.VaultApiClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** A vault that answers what a test tells it to, and remembers what it was asked. */
final class FakeVault implements AutoCloseable {
    static final String SECRET = "ab".repeat(32);
    static final String PLAYER = "player-1";

    record Call(String path, String key, String auth, String player, String body) {}

    /** Answers with nothing: the connection just ends. */
    static final Answer NO_ANSWER = new Answer(-1, "");

    record Answer(int status, String body) {}

    private final HttpServer server;
    private final Map<String, Function<Call, Answer>> routes = new ConcurrentHashMap<>();
    /** Every call but the reads, in order. Shared with the fake inventory, to check the order of both. */
    final List<String> events;
    final List<Call> calls = new CopyOnWriteArrayList<>();

    FakeVault(List<String> events) throws IOException {
        this.events = events;
        RetryDelays.none();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/", this::handle);
        server.start();
        on("/api/players/me/wallet", 200, "{\"balance\":10}");
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        Call call = new Call(path, exchange.getRequestHeaders().getFirst("Idempotency-Key"),
            exchange.getRequestHeaders().getFirst("Authorization"),
            exchange.getRequestHeaders().getFirst("X-Vault-Player"),
            new String(exchange.getRequestBody().readAllBytes()));
        calls.add(call);
        if (!path.endsWith("/wallet")) {
            events.add(path.substring(path.lastIndexOf('/') + 1));
        }
        Function<Call, Answer> route = routes.get(path);
        Answer answer = route == null ? new Answer(404, "no such route") : route.apply(call);
        if (answer == NO_ANSWER) {
            exchange.close();
            return;
        }
        byte[] body = answer.body().getBytes();
        exchange.getResponseHeaders().set("X-Request-Keys", "1");
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
        exchange.close();
    }

    void on(String path, int status, String body) {
        on(path, call -> new Answer(status, body));
    }

    void on(String path, Function<Call, Answer> route) {
        routes.put(path, route);
    }

    /** The calls to one route. */
    List<Call> to(String path) {
        return calls.stream().filter(call -> call.path().equals(path)).toList();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    VaultApiClient client(String playerId) {
        return VaultApiClient.forServer(url(), SECRET, playerId);
    }

    @Override
    public void close() {
        server.stop(0);
        RetryDelays.restore();
    }
}
