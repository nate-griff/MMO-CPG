package dev.nategriff.mmocpg;

import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.List;

/** A server with the mod, as the client sees it. Close it to go back to a client without one. */
public final class ServerMode implements AutoCloseable {
    public final List<CustomPacketPayload> sent = new ArrayList<>();
    public final List<Runnable> timers = new ArrayList<>();
    boolean open = true;
    Object connection = new Object();
    public final ServerGateway gateway = new ServerGateway(new ServerGateway.Channel() {
        @Override
        public Object connection() {
            return connection;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void send(CustomPacketPayload payload) {
            sent.add(payload);
        }
    }, (millis, task) -> timers.add(task));

    private ServerMode() {}

    /** Connected and greeted. */
    public static ServerMode enter() {
        ServerMode mode = new ServerMode();
        ServerGateway.useForTests(mode.gateway);
        mode.gateway.tick();
        return mode;
    }

    public void status(int protocol, boolean linked, long balance, String problem) {
        gateway.onStatus(new Payloads.Status(protocol, "Server", linked, "alex", balance, problem));
    }

    public void linked(long balance) {
        status(Protocol.VERSION, true, balance, "");
    }

    public List<Payloads.Request> requests() {
        return sent.stream().filter(Payloads.Request.class::isInstance).map(Payloads.Request.class::cast).toList();
    }

    public Payloads.Request last() {
        return requests().get(requests().size() - 1);
    }

    public void answer(Payloads.Request request, Result result, String json, String message) {
        gateway.onResponse(new Payloads.Response(request.requestId(), result, json, message));
    }

    public void answerLast(Op expected, Result result, String json, String message) {
        if (last().op() != expected) {
            throw new AssertionError("the last request was " + last().op());
        }
        answer(last(), result, json, message);
    }

    /** Lets every wait that is running end. */
    public void timeOut() {
        List<Runnable> due = List.copyOf(timers);
        timers.clear();
        due.forEach(Runnable::run);
    }

    public void leave() {
        open = false;
        connection = null;
        gateway.tick();
    }

    @Override
    public void close() {
        open = false;
        ServerGateway.useForTests(new ServerMode().closed());
    }

    private ServerGateway closed() {
        open = false;
        return gateway;
    }
}
