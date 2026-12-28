package dev.nategriff.mmocpg.net;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestGateTest {
    private final UUID player = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final AtomicLong now = new AtomicLong();
    private final RequestGate gate = new RequestGate(now::get);

    @Test
    void onePlayerRunsOneActionAtATime() {
        assertTrue(gate.tryBegin(player, 1, true));
        assertEquals(RequestGate.Decision.BUSY, gate.begin(player, 2, true));
        gate.end(player, true);
        assertTrue(gate.tryBegin(player, 3, true));
    }

    @Test
    void anotherPlayerIsNotHeldUp() {
        assertTrue(gate.tryBegin(player, 1, true));
        assertTrue(gate.tryBegin(other, 1, true));
    }

    @Test
    void aRepeatedRequestIsIgnored() {
        assertTrue(gate.tryBegin(player, 1, true));
        assertEquals(RequestGate.Decision.REPEATED, gate.begin(player, 1, true));
        gate.end(player, true);
        assertEquals(RequestGate.Decision.REPEATED, gate.begin(player, 1, true));
        assertEquals(RequestGate.Decision.REPEATED, gate.begin(player, 1, false));
        assertEquals(RequestGate.Decision.REPEATED, gate.begin(player, 0, false));
        assertEquals(RequestGate.Decision.REPEATED, gate.begin(player, -5, true));
    }

    @Test
    void theSixthReadWithinASecondIsRefused() {
        for (int id = 1; id <= 5; id++) {
            assertTrue(gate.tryBegin(player, id, false));
            gate.end(player, false);
        }
        assertEquals(RequestGate.Decision.TOO_FAST, gate.begin(player, 6, false));
        assertTrue(gate.tryBegin(player, 7, true), "reads do not hold up an action");
        now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertTrue(gate.tryBegin(player, 8, false));
    }

    @Test
    void readsThatNeverEndDoNotPileUp() {
        for (int id = 1; id <= 5; id++) {
            assertTrue(gate.tryBegin(player, id, false));
        }
        now.addAndGet(TimeUnit.SECONDS.toNanos(10));
        assertFalse(gate.tryBegin(player, 6, false));
        gate.end(player, false);
        assertTrue(gate.tryBegin(player, 7, false));
    }

    @Test
    void theFourthHelloWithinTenSecondsIsIgnored() {
        for (int hello = 1; hello <= 3; hello++) {
            assertTrue(gate.tryHello(player));
        }
        assertFalse(gate.tryHello(player));
        assertTrue(gate.tryHello(other), "another player is not held up");
        now.addAndGet(TimeUnit.SECONDS.toNanos(10) - 1);
        assertFalse(gate.tryHello(player));
        now.addAndGet(1);
        assertTrue(gate.tryHello(player));
    }

    @Test
    void helloAndRequestsAreCountedApartAndForgottenOnDisconnect() {
        for (int hello = 1; hello <= 3; hello++) {
            assertTrue(gate.tryHello(player));
        }
        assertTrue(gate.tryBegin(player, 1, false), "hellos do not use up reads");
        assertTrue(gate.tryBegin(player, 2, true), "or hold up an action");
        gate.disconnected(player);
        assertTrue(gate.tryHello(player));
    }

    @Test
    void backgroundWorkWaitsForARunningActionEvenAfterADisconnect() {
        assertTrue(gate.tryBegin(player, 1, true));
        assertFalse(gate.tryBeginBackground(player));
        gate.disconnected(player);
        assertFalse(gate.tryBeginBackground(player));
        assertFalse(gate.tryBegin(player, 1, true), "the player is back, but the old action still runs");
        gate.end(player, true);
        assertTrue(gate.tryBeginBackground(player));
        assertEquals(RequestGate.Decision.BUSY, gate.begin(player, 2, true));
        gate.end(player, true);
        assertTrue(gate.tryBegin(player, 3, true));
    }

    @Test
    void aRestartedClientCountsFromOneAgain() {
        assertTrue(gate.tryBegin(player, 9, false));
        gate.disconnected(player);
        assertTrue(gate.tryBegin(player, 1, false));
    }
}
