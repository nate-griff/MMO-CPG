package dev.nategriff.mmocpg.server;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import dev.nategriff.mmocpg.net.RequestGate;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Everything a game server does for its players' vaults: links, status, requests and
 * recovery. It names no game classes, so the Fabric mod and the Paper plugin share it.
 * A player is whoever their connection belongs to; no message says who it is about.
 * Vault calls run off the server thread, and everything that touches an inventory
 * runs on it.
 *
 * @param <C> one player's connection, as the game server names it. A new join gets another.
 */
final class VaultService<C> {
    private static final long SETTLE_SECONDS = 60;
    private static final long STATUS_SECONDS = 30;
    private static final long LINK_POLL_SECONDS = 3;
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    private static final String UPDATE_THE_MOD = "Update the MMO CPG mod to use this server's vault.";
    private static final String NO_IDENTITY = "This server does not check accounts, so it cannot use your vault.";

    /** What a request's {@code argsJson} may hold. Every op reads only its own. */
    private record Args(
        String sessionId, List<String> itemIds, List<SlotPick> stacks, String subcategory, Long quantity
    ) {}

    private record Lines(List<String> lines) {}

    private record Linked(String playerId, String username) {}

    /** The answer to one request, before it is addressed. */
    private record Reply(Result result, String json, String message) {
        static Reply refused(String message) {
            return new Reply(Result.REFUSED, "", message);
        }
    }

    private final Gson gson = new Gson();
    private final GameHost<C> host;
    private final ServerConfig config;
    private final PendingSender sender;
    private final ClaimFlow claimFlow;
    private final LinkFlow linkFlow;
    private final RequestGate gate = new RequestGate();
    /** Kept on disk, so that a player who comes back, also after a restart, cannot repeat one unawares. */
    private final TradeFile openTrades;
    /**
     * A thread for each request, so that one player's long import does not make
     * the others wait. The {@link RequestGate} bounds what each player can start.
     */
    private final ExecutorService vaultPool =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("mmocpg-vault-", 0).factory());
    private final ScheduledExecutorService settling = Executors.newSingleThreadScheduledExecutor(daemon("mmocpg-settle"));
    private final ScheduledExecutorService statuses = Executors.newSingleThreadScheduledExecutor(daemon("mmocpg-status"));

    /** Connections whose client speaks this protocol version. */
    private final Map<UUID, C> greeted = new ConcurrentHashMap<>();
    private final Map<UUID, Linked> links = new ConcurrentHashMap<>();
    private final Map<UUID, Payloads.Status> lastStatus = new ConcurrentHashMap<>();
    /** Codes still waiting. The empty marker stands for one being asked for. */
    private final Map<UUID, Payloads.LinkCode> linkCodes = new ConcurrentHashMap<>();
    private static final Payloads.LinkCode ASKING = new Payloads.LinkCode("", "", 0);

    VaultService(GameHost<C> host, ServerConfig config, ClaimFile claims, TradeFile trades) {
        this.host = host;
        this.config = config;
        this.openTrades = trades;
        this.sender = new PendingSender(config.vaultUrl(), this::clientFor);
        this.claimFlow = new ClaimFlow(config.vaultUrl(), this::clientFor, claims, System::currentTimeMillis);
        this.linkFlow = new LinkFlow(clientFor(null), config.dashboardUrl());
    }

    private static ThreadFactory daemon(String name) {
        return task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    void start() {
        if (!trusted()) {
            Log.LOGGER.warn("This server is in offline mode, so it refuses all vault actions. "
                + "Set allowOfflineMode in {} only if a proxy in front of it checks accounts.", ServerConfig.FILE_NAME);
        }
        settling.scheduleWithFixedDelay(guarded("settle", this::settleAll), SETTLE_SECONDS, SETTLE_SECONDS, TimeUnit.SECONDS);
        statuses.scheduleWithFixedDelay(guarded("status", this::refreshAll), STATUS_SECONDS, STATUS_SECONDS, TimeUnit.SECONDS);
    }

    /** Starts nothing new. What is still open is in the players' data and settled after the restart. */
    void stop() {
        vaultPool.shutdown();
        settling.shutdownNow();
        statuses.shutdownNow();
    }

    private boolean trusted() {
        return config.trustsIdentities(host.checksAccounts());
    }

    private VaultApiClient clientFor(String playerId) {
        return VaultApiClient.forServer(config.vaultUrl(), config.secret(), playerId);
    }

    // ---- Events and messages, on the server thread ----

    void joined(C player) {
        submit(settling, "settle", () -> settle(player));
    }

    void left(C connection) {
        UUID id = host.id(connection);
        gate.disconnected(id);
        greeted.remove(id, connection);
        lastStatus.remove(id);
        linkCodes.remove(id);
        links.remove(id);
    }

    void hello(C player, Payloads.Hello hello) {
        UUID id = host.id(player);
        if (!gate.tryHello(id)) {
            return;
        }
        if (hello.protocol() != Protocol.VERSION) {
            greeted.remove(id);
            send(player, new Payloads.Status(Protocol.VERSION, host.serverName(), false, "", 0, UPDATE_THE_MOD));
            return;
        }
        greeted.put(id, player);
        lastStatus.remove(id);
        submit(statuses, "status", () -> refresh(id, player));
    }

    /** Whether this connection has said hello, so that it gets statuses and may send requests. */
    boolean greeted(C player) {
        return greeted.get(host.id(player)) == player;
    }

    void link(C player) {
        UUID id = host.id(player);
        if (greeted.get(id) != player || !trusted()) {
            return;
        }
        Payloads.LinkCode running = linkCodes.putIfAbsent(id, ASKING);
        if (running != null) {
            if (running != ASKING) {
                send(player, running);
            }
            return;
        }
        String name = host.name(player);
        submit(statuses, "link", () -> startLink(id, name, player));
    }

    void request(C connection, Payloads.Request request) {
        UUID id = host.id(connection);
        Consumer<Reply> done = reply -> respond(connection, request, reply);
        if (greeted.get(id) != connection) {
            done.accept(Reply.refused(UPDATE_THE_MOD));
            return;
        }
        if (!trusted()) {
            done.accept(Reply.refused(NO_IDENTITY));
            return;
        }
        if (request.op() == Op.UNKNOWN) {
            done.accept(Reply.refused("This server does not know that request."));
            return;
        }
        run(connection, request, false, done);
    }

    /**
     * A request from a screen the server draws itself, for a player without the mod.
     * It passes the same checks as one from the mod. {@code done} is called once, on
     * any thread.
     */
    void ask(C connection, Op op, String argsJson, Consumer<Payloads.Response> done) {
        Payloads.Request request = new Payloads.Request(0, op, argsJson);
        Consumer<Reply> answered =
            reply -> done.accept(new Payloads.Response(0, reply.result(), reply.json(), reply.message()));
        if (!trusted()) {
            answered.accept(Reply.refused(NO_IDENTITY));
            return;
        }
        run(connection, request, true, answered);
    }

    private void run(C connection, Payloads.Request request, boolean local, Consumer<Reply> done) {
        UUID id = host.id(connection);
        boolean action = request.op().isAction();
        switch (local ? gate.beginLocal(id, action) : gate.begin(id, request.requestId(), action)) {
            case STARTED -> { }
            case REPEATED -> {
                return;
            }
            case BUSY -> {
                done.accept(Reply.refused("Another vault action of yours is still running. Try again in a moment."));
                return;
            }
            case TOO_FAST -> {
                done.accept(Reply.refused("Too many requests. Try again in a moment."));
                return;
            }
        }
        InventoryPort port = host.inventory(connection);
        try {
            vaultPool.execute(() -> {
                Reply reply;
                try {
                    reply = answer(port, request);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    reply = new Reply(Result.UNRESOLVED, "", "The server is stopping.");
                } catch (RuntimeException e) {
                    Log.LOGGER.error("a vault request ({}) failed", request.op(), e);
                    reply = new Reply(Result.UNRESOLVED, "", "Something went wrong on this server.");
                } finally {
                    gate.end(id, action);
                }
                done.accept(reply);
                if (action) {
                    submit(statuses, "status", () -> refresh(id, connection));
                }
            });
        } catch (RejectedExecutionException e) {
            gate.end(id, action);
        }
    }

    // ---- Requests, on a vault thread ----

    private Reply answer(InventoryPort port, Payloads.Request request) throws InterruptedException {
        Args args;
        try {
            JsonObject object = gson.fromJson(request.argsJson(), JsonObject.class);
            args = gson.fromJson(object == null ? new JsonObject() : object, Args.class);
        } catch (JsonParseException e) {
            return Reply.refused("That request makes no sense to this server.");
        }

        Linked linked;
        try {
            linked = findLink(port.subject());
        } catch (IOException | JsonParseException e) {
            return Reply.refused(Text.NO_VAULT);
        }
        if (linked == null) {
            return Reply.refused(Text.LINK_AGAIN);
        }
        VaultApiClient client = clientFor(linked.playerId());
        return switch (request.op()) {
            case IMPORT -> reply(new ImportFlow(client, linked.playerId()).run(port, args.stacks()));
            case SELL_DIRECT -> reply(new SellDirectFlow(client, linked.playerId()).run(port, args.stacks()));
            case BUY -> reply(trades(client, linked, port).buy(args.subcategory(), quantity(args)));
            case SELL -> reply(trades(client, linked, port).sell(args.subcategory(), quantity(args)));
            case CLAIM -> isSessionId(args.sessionId())
                ? reply(claimFlow.run(port, linked.playerId(), args.sessionId()))
                : Reply.refused("That request makes no sense to this server.");
            case CHECKOUT_START -> startCheckout(client, args);
            case RETRY -> reply(retry(port, trades(client, linked, port)));
            default -> read(port.subject(), client, request.op(), args);
        };
    }

    private TradeFlow trades(VaultApiClient client, Linked linked, InventoryPort port) {
        return new TradeFlow(client, linked.playerId(), port.subject(), openTrades);
    }

    private static long quantity(Args args) {
        return args.quantity() == null ? 0 : args.quantity();
    }

    private Reply reply(FlowResult flow) {
        return new Reply(flow.result(), gson.toJson(new Lines(flow.lines())), String.join("\n", flow.lines()));
    }

    /** Reads answer with the vault's own shapes, so the client parses them as it does today. */
    private Reply read(UUID subject, VaultApiClient client, Op op, Args args) throws InterruptedException {
        try {
            Object found = switch (op) {
                case VAULT_ITEMS -> client.getMyItems();
                case ELIGIBILITY -> client.getEligibility(PendingSender.GAME_ID);
                case SHOP_LIST -> client.getShopListing(PendingSender.GAME_ID);
                case ACTIVE_SESSION -> activeSession(client);
                case SESSION -> isSessionId(args.sessionId()) ? client.getSession(args.sessionId()) : null;
                default -> null;
            };
            String json = found == null ? "" : gson.toJson(found);
            if (json.length() > Payloads.MAX_JSON_LENGTH) {
                return Reply.refused("Your vault holds too much to list here. Use the dashboard.");
            }
            return found != null || op == Op.ACTIVE_SESSION
                ? new Reply(Result.OK, json, "")
                : Reply.refused("That request makes no sense to this server.");
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 403 && op != Op.SESSION) {
                links.remove(subject);
                return Reply.refused(Text.LINK_AGAIN);
            }
            return Reply.refused(e.statusCode < 500 ? "The vault refused (" + Text.shorten(e.body) + ")." : Text.NO_VAULT);
        } catch (IOException | JsonParseException e) {
            return Reply.refused(Text.NO_VAULT);
        }
    }

    /** The active session with its items, or null if there is none. */
    private static VaultApiClient.SessionResponse activeSession(VaultApiClient client)
            throws IOException, InterruptedException {
        VaultApiClient.SessionResponse active;
        try {
            active = client.getActiveSession(PendingSender.GAME_ID);
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 404) {
                return null;
            }
            throw e;
        }
        return active == null || active.id() == null ? null : client.getSession(active.id());
    }

    private Reply startCheckout(VaultApiClient client, Args args) throws InterruptedException {
        if (args.itemIds() == null || args.itemIds().isEmpty() || args.itemIds().contains(null)) {
            return Reply.refused("Nothing was chosen.");
        }
        try {
            VaultApiClient.SessionResponse session = client.createSession(PendingSender.GAME_ID, args.itemIds());
            return new Reply(Result.OK, gson.toJson(session), "Checked out.");
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode >= 400 && e.statusCode < 500) {
                return Reply.refused(switch (e.statusCode) {
                    case 403 -> Text.LINK_AGAIN;
                    case 409 -> "You already have a checkout. Claim it first.";
                    default -> "The vault refused (" + Text.shorten(e.body) + ").";
                });
            }
        } catch (IOException | JsonParseException e) {
            // Falls through: the session may exist, and the client then finds it with ACTIVE_SESSION.
        }
        return new Reply(Result.UNRESOLVED, "", "The vault has not answered. Look again before you retry.");
    }

    /**
     * The player asked for what the sweep does, and about an unanswered trade,
     * which only they can ask about. Their action slot is held already.
     *
     * <p>Unresolved only while the trade still is: repeating it could trade
     * twice. What else waits has left the inventory, so it cannot be sent again,
     * and may wait long, for instance for room in the vault.
     */
    private FlowResult retry(InventoryPort port, TradeFlow trades) throws InterruptedException {
        List<String> lines = new ArrayList<>();
        trades.settle().ifPresent(trade -> lines.addAll(trade.lines()));
        lines.addAll(settleOpen(port));
        if (lines.isEmpty()) {
            lines.add("Nothing is waiting for the vault.");
        }
        return new FlowResult(trades.isOpen() ? Result.UNRESOLVED : Result.OK, List.copyOf(lines));
    }

    static boolean isSessionId(String sessionId) {
        return sessionId != null && SESSION_ID.matcher(sessionId).matches();
    }

    // ---- Settling what is still open ----

    private List<String> settleOpen(InventoryPort port) throws InterruptedException {
        List<String> lines = new ArrayList<>(claimFlow.recover(port));
        lines.addAll(sender.resend(port));
        return lines;
    }

    private void settle(C player) throws InterruptedException {
        UUID id = host.id(player);
        if (!trusted() || !gate.tryBeginBackground(id)) {
            return;
        }
        try {
            settleOpen(host.inventory(player));
        } finally {
            gate.end(id, true);
        }
    }

    private void settleAll() throws InterruptedException {
        claimFlow.heartbeat();
        Set<UUID> claiming = claimFlow.subjects();
        for (C player : onServerThread(() -> host.withOpenWork(claiming))) {
            settle(player);
            claiming.remove(host.id(player));
        }
        for (UUID offline : claiming) {
            if (gate.tryBeginBackground(offline)) {
                try {
                    claimFlow.recoverOffline(offline);
                } finally {
                    gate.end(offline, true);
                }
            }
        }
    }

    private <T> T onServerThread(Supplier<T> work) {
        return CompletableFuture.supplyAsync(work, host.serverThread()).join();
    }

    // ---- Links and status, on the status thread ----

    /** The vault player who approved this server for a player here, or null. */
    private Linked findLink(UUID subject) throws IOException, InterruptedException {
        Linked known = links.get(subject);
        if (known != null) {
            return known;
        }
        try {
            VaultApiClient.ServerPlayerResponse found = clientFor(null).serverPlayer(subject.toString());
            if (found == null || found.playerId() == null) {
                throw new IOException("the vault named no player");
            }
            Linked linked = new Linked(found.playerId(), found.username() == null ? "" : found.username());
            links.put(subject, linked);
            return linked;
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 404) {
                return null;
            }
            throw e;
        }
    }

    private void startLink(UUID id, String name, C connection) throws InterruptedException {
        try {
            Payloads.LinkCode code = linkFlow.start(id, name);
            // Gone if the player left meanwhile.
            if (linkCodes.replace(id, ASKING, code)) {
                send(connection, code);
                schedulePoll(id, connection, code);
            }
        } catch (IOException | JsonParseException e) {
            linkCodes.remove(id, ASKING);
            boolean tooMany = e instanceof VaultApiClient.VaultApiException refused && refused.statusCode == 429;
            pushStatus(id, connection, statusOf(links.get(id), 0,
                tooMany ? "Too many link codes. Wait a few minutes." : Text.NO_VAULT));
        }
    }

    private void schedulePoll(UUID id, C connection, Payloads.LinkCode code) {
        try {
            statuses.schedule(guarded("link", () -> pollLink(id, connection, code)), LINK_POLL_SECONDS, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            Log.LOGGER.debug("stopping, so no more link checks");
        }
    }

    private void pollLink(UUID id, C connection, Payloads.LinkCode code)
            throws InterruptedException {
        if (linkCodes.get(id) != code) {
            return;
        }
        LinkFlow.Progress progress = linkFlow.poll(code);
        if (progress == LinkFlow.Progress.WAITING) {
            schedulePoll(id, connection, code);
            return;
        }
        linkCodes.remove(id, code);
        // Asked again rather than taken from the poll, and also after an expiry: the
        // answer that said "linked" may be the one that got lost.
        links.remove(id);
        lastStatus.remove(id);
        refresh(id, connection);
    }

    private void refreshAll() throws InterruptedException {
        for (Map.Entry<UUID, C> entry : greeted.entrySet()) {
            refresh(entry.getKey(), entry.getValue());
        }
    }

    private void refresh(UUID id, C connection) throws InterruptedException {
        if (!trusted()) {
            pushStatus(id, connection, statusOf(null, 0, NO_IDENTITY));
            return;
        }
        Linked linked = null;
        try {
            linked = findLink(id);
            if (linked == null) {
                pushStatus(id, connection, statusOf(null, 0, ""));
                return;
            }
            VaultApiClient.WalletResponse wallet = clientFor(linked.playerId()).getWallet();
            if (wallet == null) {
                throw new IOException("the vault gave no balance");
            }
            pushStatus(id, connection, statusOf(linked, wallet.balance(), ""));
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 403) {
                links.remove(id);
                pushStatus(id, connection, statusOf(null, 0, Text.LINK_AGAIN));
                return;
            }
            if (e.statusCode == 401) {
                Log.LOGGER.error("The vault does not accept this server's secret. Check {}.", ServerConfig.FILE_NAME);
            }
            pushStatus(id, connection, unreachable(id, linked));
        } catch (IOException | JsonParseException e) {
            pushStatus(id, connection, unreachable(id, linked));
        }
    }

    /** Keeps the last known balance on screen. */
    private Payloads.Status unreachable(UUID id, Linked linked) {
        Payloads.Status last = lastStatus.get(id);
        return statusOf(linked, last == null ? 0 : last.balance(), Text.NO_VAULT);
    }

    private Payloads.Status statusOf(Linked linked, long balance, String problem) {
        return new Payloads.Status(Protocol.VERSION, host.serverName(), linked != null,
            linked == null ? "" : linked.username(), balance, problem);
    }

    private void pushStatus(UUID id, C connection, Payloads.Status status) {
        if (greeted.get(id) == connection && !status.equals(lastStatus.put(id, status))) {
            send(connection, status);
        }
    }

    // ---- Sending ----

    private void respond(C connection, Payloads.Request request, Reply reply) {
        send(connection, new Payloads.Response(request.requestId(), reply.result(), reply.json(), reply.message()));
    }

    /**
     * To the connection that asked. Request ids start again on the next one, so an
     * answer that arrives late must not reach it.
     */
    private void send(C connection, Record message) {
        host.send(connection, message);
    }

    private interface Task {
        void run() throws InterruptedException;
    }

    private static void submit(ExecutorService executor, String name, Task task) {
        try {
            executor.execute(guarded(name, task));
        } catch (RejectedExecutionException e) {
            Log.LOGGER.debug("stopping, so {} did not run", name);
        }
    }

    /** A task that throws would otherwise end its schedule for good. */
    private static Runnable guarded(String name, Task task) {
        return () -> {
            try {
                task.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                Log.LOGGER.error("vault {} failed", name, e);
            }
        };
    }
}
