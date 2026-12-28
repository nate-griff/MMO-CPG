package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.net.Protocol.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradeFlowTest {
    private static final String BUY = "/api/shop/minecraft/buy";
    private static final String SELL = "/api/shop/minecraft/sell";
    private FakeVault vault;
    private TradeFlow flow;

    @BeforeEach
    void setUp() throws IOException {
        vault = new FakeVault(new ArrayList<>());
        flow = new TradeFlow(vault.client(FakeVault.PLAYER));
    }

    @AfterEach
    void tearDown() {
        vault.close();
    }

    @Test
    void buysAndSells() throws InterruptedException {
        vault.on(BUY, 200, "{\"balance\":5}");
        vault.on(SELL, 200, "{\"balance\":9}");
        assertEquals(Result.OK, flow.buy("Coal", 2).result());
        assertEquals(Result.OK, flow.sell("Coal", 1).result());
        assertTrue(vault.to(BUY).get(0).body().contains("\"quantity\":2"));
    }

    @Test
    void anUnansweredTradeIsTriedThreeTimesUnderOneKey() throws InterruptedException {
        vault.on(BUY, 503, "busy");
        assertEquals(Result.UNRESOLVED, flow.buy("Coal", 2).result());
        assertEquals(3, vault.to(BUY).size());
        assertEquals(1, vault.to(BUY).stream().map(FakeVault.Call::key).distinct().count());
    }

    @Test
    void aRefusalIsPassedOn() throws InterruptedException {
        vault.on(SELL, 400, "insufficient quantity in vault");
        FlowResult result = flow.sell("Coal", 2);
        assertEquals(Result.REFUSED, result.result());
        assertTrue(result.lines().get(0).contains("insufficient quantity"));
    }

    @Test
    void nonsenseIsRefusedWithoutACall() throws InterruptedException {
        assertEquals(Result.REFUSED, flow.buy(null, 1).result());
        assertEquals(Result.REFUSED, flow.buy("Coal", 0).result());
        assertEquals(Result.REFUSED, flow.sell("Coal", -3).result());
        assertTrue(vault.calls.isEmpty());
    }

    @Test
    void anUnreachableVaultIsNotAskedToTrade() throws InterruptedException {
        vault.on("/api/players/me/wallet", call -> FakeVault.NO_ANSWER);
        assertEquals(Result.REFUSED, flow.buy("Coal", 1).result());
        assertTrue(vault.to(BUY).isEmpty());
    }
}
