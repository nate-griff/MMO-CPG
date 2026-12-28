package dev.nategriff.mmocpg;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Asks a server that runs this mod to do the vault work. While such a server is
 * connected the client makes no vault call and sends no item command of its own;
 * it only says what the player wants and shows what the server answers.
 *
 * <p>Everything but {@link #active()} belongs to the render thread.
 */
public final class ServerGateway {
    static final long TIMEOUT_MILLIS = 30_000;
    /** A server that has nothing new to say about a link does not answer, so the button comes back by itself. */
    static final long LINK_WAIT_MILLIS = 10_000;
    public static final String UPDATE_THE_MOD =
        "This server's vault needs another version of the MMO CPG mod. Update the mod to use it.";
    /** For the screens that work without the server, should one be reached here. */
    public static final String USE_SERVER = "This server handles the vault itself. Close this screen and open it again.";
    static final String NO_ANSWER =
        "The server has not answered yet, so this may still go through. Check before you try it again.";

    /** Where the messages go. */
    public interface Channel {
        /** What stands for the current connection, or null while there is none. */
        Object connection();

        /** Whether the connected server takes requests. */
        boolean isOpen();

        void send(CustomPacketPayload payload);
    }

    /** Runs a task on the render thread after a delay. */
    public interface Timer {
        void after(long millis, Runnable task);
    }

    public record Stack(int slot, String nativeItemId, long count) {}
    public record Stacks(List<Stack> stacks) {}
    public record Items(List<String> itemIds) {}
    public record Session(String sessionId) {}
    public record Trade(String subcategory, long quantity) {}
    public record Nothing() {}

    private record Lines(List<String> lines) {}

    private static volatile ServerGateway current = new ServerGateway(new Channel() {
        @Override
        public Object connection() {
            return Minecraft.getInstance().getConnection();
        }

        @Override
        public boolean isOpen() {
            return ClientPlayNetworking.canSend(Payloads.Request.TYPE);
        }

        @Override
        public void send(CustomPacketPayload payload) {
            ClientPlayNetworking.send(payload);
        }
    }, (millis, task) -> CompletableFuture
        .delayedExecutor(millis, TimeUnit.MILLISECONDS, late -> Minecraft.getInstance().execute(late)).execute(task));

    private final Gson gson = new Gson();
    private final Channel channel;
    private final Timer timer;

    /**
     * Read by the background loops too. Stays true until the first tick after the
     * connection has ended, so that a disconnect handler still sees which kind it was.
     */
    private volatile boolean active;
    private Object connection;
    private int lastRequestId;
    private final Map<Integer, CompletableFuture<Payloads.Response>> waiting = new HashMap<>();
    /** Actions that timed out here. The server may still answer them. */
    private final Map<Integer, Op> late = new HashMap<>();
    private Payloads.Status status;
    private Payloads.LinkCode linkCode;
    private boolean askingForCode;
    private int linkAttempt;

    private Op acting;
    private List<String> report = List.of();
    private List<String> afterRetry = List.of();
    private boolean unresolved;
    private int version;

    public ServerGateway(Channel channel, Timer timer) {
        this.channel = channel;
        this.timer = timer;
    }

    public static ServerGateway get() {
        return current;
    }

    /** Whether the connected server does the vault work. Safe on any thread. */
    public static boolean active() {
        return current.active;
    }

    public static void useForTests(ServerGateway gateway) {
        current = gateway;
    }

    static void start() {
        Payloads.register();
        ClientPlayNetworking.registerGlobalReceiver(Payloads.Status.TYPE, (payload, context) -> current.onStatus(payload));
        ClientPlayNetworking.registerGlobalReceiver(Payloads.LinkCode.TYPE, (payload, context) -> current.onLinkCode(payload));
        ClientPlayNetworking.registerGlobalReceiver(Payloads.Response.TYPE, (payload, context) -> current.onResponse(payload));
        ClientTickEvents.START_CLIENT_TICK.register(client -> current.tick());
    }

    // ---- The connection ----

    void tick() {
        // Not from the disconnect event: that comes on a network thread when a connection
        // breaks, and the game can drop what it was asked to run on the render thread then.
        if (active && channel.connection() != connection) {
            disconnected();
        }
        if (!active && channel.isOpen()) {
            active = true;
            connection = channel.connection();
            version++;
            channel.send(new Payloads.Hello(Protocol.VERSION));
        }
    }

    /** The server settles what was still running, and says so nowhere, so nothing of it may stay on screen. */
    private void disconnected() {
        active = false;
        connection = null;
        lastRequestId = 0;
        late.clear();
        status = null;
        linkCode = null;
        askingForCode = false;
        List<CompletableFuture<Payloads.Response>> unanswered = new ArrayList<>(waiting.values());
        waiting.clear();
        unanswered.forEach(answer -> answer.complete(own(Result.UNRESOLVED, NO_ANSWER)));
        acting = null;
        report = List.of();
        afterRetry = List.of();
        unresolved = false;
        version++;
    }

    void onStatus(Payloads.Status update) {
        Payloads.Status before = status;
        status = update;
        if (update.linked()) {
            linkCode = null;
        }
        if (update.linked() || !update.problem().isEmpty()) {
            askingForCode = false;
        }
        // Not for a new balance: a rebuilt screen forgets what the player ticked.
        if (before == null || before.protocol() != update.protocol() || before.linked() != update.linked()
                || !before.problem().equals(update.problem())) {
            version++;
        }
    }

    void onLinkCode(Payloads.LinkCode code) {
        linkCode = code;
        askingForCode = false;
        version++;
    }

    void onResponse(Payloads.Response response) {
        CompletableFuture<Payloads.Response> answer = waiting.remove(response.requestId());
        if (answer != null) {
            answer.complete(response);
            return;
        }
        Op op = late.remove(response.requestId());
        if (op == Op.RETRY) {
            afterRetry = linesOf(response);
            version++;
        } else if (op != null) {
            report = linesOf(response);
            unresolved = response.result() == Result.UNRESOLVED;
            version++;
        }
    }

    // ---- What the screens show ----

    /** Goes up whenever a screen has to be built again. */
    public int version() {
        return version;
    }

    /** What the server last said, or null before it has. */
    public Payloads.Status status() {
        return status;
    }

    public boolean outOfDate() {
        return status != null && status.protocol() != Protocol.VERSION;
    }

    /** The balance the server last sent, or null if there is none to show. */
    public Long balance() {
        return status != null && status.linked() && !outOfDate() ? status.balance() : null;
    }

    /** The code to enter on the dashboard, or null if there is none that still works. */
    public Payloads.LinkCode linkCode() {
        return linkCode == null || System.currentTimeMillis() >= linkCode.expiresAt() ? null : linkCode;
    }

    public boolean askingForCode() {
        return askingForCode;
    }

    /** The action the server is working on, or null. */
    public Op acting() {
        return acting;
    }

    /** What the last action did, one line for each thing, until {@link #dismissReport}. */
    public List<String> report() {
        List<String> lines = new ArrayList<>(report);
        lines.addAll(afterRetry);
        return lines;
    }

    /** Whether the last action may have happened without the server knowing. Nothing else starts until that is checked. */
    public boolean unresolved() {
        return unresolved;
    }

    public void dismissReport() {
        if (acting == null && !unresolved) {
            report = List.of();
            afterRetry = List.of();
            version++;
        }
    }

    // ---- Asking ----

    public void requestLink() {
        if (!active || outOfDate() || askingForCode) {
            return;
        }
        askingForCode = true;
        linkCode = null;
        int attempt = ++linkAttempt;
        version++;
        channel.send(new Payloads.Link());
        timer.after(LINK_WAIT_MILLIS, () -> {
            if (askingForCode && attempt == linkAttempt) {
                askingForCode = false;
                version++;
            }
        });
    }

    /** Sends one request. The answer comes on the render thread, as {@code UNRESOLVED} if the server gives none. */
    public CompletableFuture<Payloads.Response> send(Op op, Object args) {
        if (!active) {
            return CompletableFuture.completedFuture(own(Result.REFUSED, "You are not on a server with a vault."));
        }
        if (outOfDate()) {
            return CompletableFuture.completedFuture(own(Result.REFUSED, UPDATE_THE_MOD));
        }
        String argsJson = gson.toJson(args);
        if (argsJson.length() > Payloads.MAX_ARGS_LENGTH) {
            return CompletableFuture.completedFuture(own(Result.REFUSED, "That is too much at once. Choose fewer items."));
        }
        int id = ++lastRequestId;
        CompletableFuture<Payloads.Response> answer = new CompletableFuture<>();
        waiting.put(id, answer);
        channel.send(new Payloads.Request(id, op, argsJson));
        timer.after(TIMEOUT_MILLIS, () -> {
            // The same id may be in use again on a later connection.
            if (waiting.remove(id, answer)) {
                if (op.isAction()) {
                    late.put(id, op);
                }
                answer.complete(own(Result.UNRESOLVED, NO_ANSWER));
            }
        });
        return answer;
    }

    /** Starts an action whose outcome {@link #report} then holds. Does nothing while one runs or is unresolved. */
    public void act(Op op, Object args) {
        if (acting != null || unresolved) {
            return;
        }
        report = List.of();
        afterRetry = List.of();
        run(op, args);
    }

    /** Has the server look again at what it still owes the vault. Never repeats the action itself. */
    public void checkAgain() {
        if (acting == null) {
            afterRetry = List.of();
            run(Op.RETRY, new Nothing());
        }
    }

    private void run(Op op, Object args) {
        acting = op;
        version++;
        send(op, args).thenAccept(response -> finish(op, response));
    }

    private void finish(Op op, Payloads.Response response) {
        if (acting != op) {
            // The connection has ended.
            return;
        }
        acting = null;
        version++;
        boolean answered = response.requestId() != 0;
        if (op == Op.RETRY) {
            afterRetry = linesOf(response);
            // The server refuses while the first action still runs, and answers UNRESOLVED
            // while a trade is still without an answer from the vault.
            if (answered && (response.result() == Result.OK || response.result() == Result.PARTIAL)) {
                unresolved = false;
            }
            return;
        }
        unresolved = response.result() == Result.UNRESOLVED;
        // The checkout itself is what comes on screen next.
        report = op == Op.CHECKOUT_START && response.result() == Result.OK ? List.of() : linesOf(response);
    }

    /** An answer made here, without a request id of the server's. */
    private static Payloads.Response own(Result result, String message) {
        return new Payloads.Response(0, result, "", message);
    }

    private List<String> linesOf(Payloads.Response response) {
        try {
            Lines lines = response.json().startsWith("{\"lines\"") ? gson.fromJson(response.json(), Lines.class) : null;
            if (lines != null && lines.lines() != null && !lines.lines().isEmpty()) {
                return List.copyOf(lines.lines());
            }
        } catch (JsonParseException | NullPointerException e) {
            MmoCpgMod.LOGGER.debug("an answer without readable lines", e);
        }
        return List.of(response.message().isEmpty() ? "The server gave no details." : response.message());
    }
}
