package dev.nategriff.mmocpg;

import dev.nategriff.mmocpg.ServerGateway.Nothing;
import dev.nategriff.mmocpg.ServerGateway.Trade;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerGatewayTest {
    private static final Trade ONE_COAL = new Trade("Coal", 1);

    private ServerMode mode;
    private ServerGateway gateway;

    @BeforeEach
    void setUp() {
        mode = ServerMode.enter();
        gateway = mode.gateway;
    }

    @AfterEach
    void tearDown() {
        mode.close();
    }

    @Test
    void greetsTheServerOnceBeforeAnythingElse() {
        gateway.tick();
        gateway.send(Op.VAULT_ITEMS, new Nothing());
        assertEquals(List.of(new Payloads.Hello(Protocol.VERSION), new Payloads.Request(1, Op.VAULT_ITEMS, "{}")), mode.sent);
    }

    @Test
    void aServerWithoutTheModIsAskedNothing() {
        ServerGateway plain = new ServerGateway(new ServerGateway.Channel() {
            @Override
            public Object connection() {
                return this;
            }

            @Override
            public boolean isOpen() {
                return false;
            }

            @Override
            public void send(net.minecraft.network.protocol.common.custom.CustomPacketPayload payload) {
                throw new AssertionError("sent " + payload);
            }
        }, (millis, task) -> { });
        ServerGateway.useForTests(plain);
        plain.tick();
        assertFalse(ServerGateway.active());
        assertEquals(Result.REFUSED, plain.send(Op.BUY, ONE_COAL).join().result());
        plain.requestLink();
    }

    @Test
    void answersGoToTheRequestTheyBelongTo() {
        CompletableFuture<Payloads.Response> first = gateway.send(Op.VAULT_ITEMS, new Nothing());
        CompletableFuture<Payloads.Response> second = gateway.send(Op.SHOP_LIST, new Nothing());
        mode.answer(mode.requests().get(1), Result.OK, "[2]", "");
        assertFalse(first.isDone());
        assertEquals("[2]", second.join().json());
        mode.answer(mode.requests().get(0), Result.OK, "[1]", "");
        assertEquals("[1]", first.join().json());
    }

    @Test
    void noAnswerIsUnresolved() {
        CompletableFuture<Payloads.Response> answer = gateway.send(Op.VAULT_ITEMS, new Nothing());
        mode.timeOut();
        assertEquals(Result.UNRESOLVED, answer.join().result());
    }

    @Test
    void anotherProtocolVersionRefusesEverythingAndSendsNothing() {
        mode.status(Protocol.VERSION + 1, false, 0, "");
        mode.sent.clear();
        for (Op op : Op.values()) {
            Payloads.Response answer = gateway.send(op, new Nothing()).join();
            assertEquals(Result.REFUSED, answer.result());
            assertEquals(ServerGateway.UPDATE_THE_MOD, answer.message());
        }
        gateway.act(Op.BUY, ONE_COAL);
        gateway.requestLink();
        assertEquals(List.of(), mode.sent);
        assertTrue(ServerGateway.active(), "it must not fall back to commands");
    }

    @Test
    void oneActionAtATime() {
        gateway.act(Op.BUY, ONE_COAL);
        gateway.act(Op.BUY, ONE_COAL);
        assertEquals(1, mode.requests().size());
        assertEquals(Op.BUY, gateway.acting());
        assertEquals("{\"subcategory\":\"Coal\",\"quantity\":1}", mode.last().argsJson());
    }

    @Test
    void everyLineOfAnOutcomeIsKept() {
        gateway.act(Op.IMPORT, new Nothing());
        mode.answerLast(Op.IMPORT, Result.PARTIAL, "{\"lines\":[\"one\",\"two\"]}", "one\ntwo");
        assertEquals(List.of("one", "two"), gateway.report());
        assertFalse(gateway.unresolved());
        gateway.dismissReport();
        assertEquals(List.of(), gateway.report());
    }

    @Test
    void anUnresolvedActionCannotBeRepeatedBeforeTheServerHasLooked() {
        gateway.act(Op.BUY, ONE_COAL);
        mode.timeOut();
        assertEquals(List.of(ServerGateway.NO_ANSWER), gateway.report());
        gateway.dismissReport();
        gateway.act(Op.BUY, ONE_COAL);
        assertEquals(1, mode.requests().size(), "nothing may be sent twice");
        assertTrue(gateway.unresolved());

        gateway.checkAgain();
        mode.answerLast(Op.RETRY, Result.REFUSED, "", "Another vault action of yours is still running.");
        assertTrue(gateway.unresolved(), "the first one still runs");

        gateway.checkAgain();
        mode.answerLast(Op.RETRY, Result.OK, "{\"lines\":[\"Nothing is waiting for the vault.\"]}", "");
        assertFalse(gateway.unresolved());
        assertEquals(List.of(ServerGateway.NO_ANSWER, "Nothing is waiting for the vault."), gateway.report());
    }

    @Test
    void checkingAgainWithoutAnAnswerSettlesNothing() {
        gateway.act(Op.BUY, ONE_COAL);
        mode.timeOut();
        gateway.checkAgain();
        mode.timeOut();
        assertTrue(gateway.unresolved());
    }

    @Test
    void checkingAgainStaysLockedWhileTheTradeHasNoAnswer() {
        gateway.act(Op.BUY, ONE_COAL);
        mode.answerLast(Op.BUY, Result.UNRESOLVED, "{\"lines\":[\"No answer.\"]}", "");
        gateway.checkAgain();
        mode.answerLast(Op.RETRY, Result.UNRESOLVED, "{\"lines\":[\"Still no answer.\"]}", "");
        assertTrue(gateway.unresolved());
        int sent = mode.requests().size();
        gateway.act(Op.BUY, ONE_COAL);
        assertEquals(sent, mode.requests().size(), "nothing may be sent twice");
    }

    @Test
    void aLateAnswerSaysWhatBecameOfTheAction() {
        gateway.act(Op.IMPORT, new Nothing());
        Payloads.Request slow = mode.last();
        mode.timeOut();
        gateway.checkAgain();
        mode.answer(slow, Result.OK, "{\"lines\":[\"Stored coal x7.\"]}", "");
        assertFalse(gateway.unresolved());
        mode.answerLast(Op.RETRY, Result.REFUSED, "", "Busy.");
        assertFalse(gateway.unresolved());
        assertEquals(List.of("Stored coal x7.", "Busy."), gateway.report());
    }

    @Test
    void anotherConnectionStartsAfresh() {
        mode.linked(12);
        gateway.act(Op.IMPORT, new Nothing());
        mode.leave();
        assertFalse(ServerGateway.active());
        assertNull(gateway.acting());
        assertNull(gateway.status());
        assertEquals(List.of(), gateway.report());

        mode.open = true;
        mode.connection = new Object();
        gateway.tick();
        mode.sent.clear();
        CompletableFuture<Payloads.Response> answer = gateway.send(Op.VAULT_ITEMS, new Nothing());
        assertEquals(1, mode.last().requestId(), "ids count from 1 on each connection");
        // The wait of the old connection's request 1 ends now.
        mode.timers.remove(0).run();
        assertFalse(answer.isDone());
    }

    @Test
    void aConnectionThatFollowsAtOnceIsGreetedToo() {
        gateway.act(Op.IMPORT, new Nothing());
        mode.sent.clear();
        mode.connection = new Object();
        gateway.tick();
        assertNull(gateway.acting());
        assertEquals(List.of(new Payloads.Hello(Protocol.VERSION)), mode.sent);
    }

    @Test
    void aNewBalanceDoesNotRebuildTheScreen() {
        mode.linked(12);
        int version = gateway.version();
        mode.linked(13);
        assertEquals(version, gateway.version());
        assertEquals(13L, gateway.balance());
        mode.status(Protocol.VERSION, false, 0, "");
        assertTrue(gateway.version() > version);
        assertNull(gateway.balance());
    }

    @Test
    void aLinkCodeIsShownUntilItExpiresOrIsUsed() {
        gateway.requestLink();
        gateway.requestLink();
        assertEquals(1, mode.sent.stream().filter(Payloads.Link.class::isInstance).count());
        assertTrue(gateway.askingForCode());
        gateway.onLinkCode(new Payloads.LinkCode("AB12", "https://vault.example", System.currentTimeMillis() - 1));
        assertNull(gateway.linkCode());
        assertFalse(gateway.askingForCode());
        gateway.onLinkCode(new Payloads.LinkCode("AB12", "https://vault.example", System.currentTimeMillis() + 60_000));
        assertNotNull(gateway.linkCode());
        mode.linked(0);
        assertNull(gateway.linkCode());
    }

    @Test
    void aLinkThatIsNotAnsweredCanBeAskedForAgain() {
        gateway.requestLink();
        mode.timeOut();
        assertFalse(gateway.askingForCode());
    }

    @Test
    void tooManyItemsAtOnceAreNotSent() {
        mode.sent.clear();
        ServerGateway.Items items = new ServerGateway.Items(java.util.Collections.nCopies(500, "x".repeat(36)));
        assertEquals(Result.REFUSED, gateway.send(Op.CHECKOUT_START, items).join().result());
        assertEquals(List.of(), mode.sent);
    }
}
