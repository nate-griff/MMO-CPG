package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.net.Protocol.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradeFlowTest {
    private static final String BUY = "/api/shop/minecraft/buy";
    private static final String SELL = "/api/shop/minecraft/sell";
    private static final UUID SUBJECT = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final String VAULT_URL = "https://vault.example";
    @TempDir
    Path dir;
    private TradeFile open;
    private FakeVault vault;
    private TradeFlow flow;

    @BeforeEach
    void setUp() throws IOException {
        vault = new FakeVault(new ArrayList<>());
        open = new TradeFile(path(), VAULT_URL);
        flow = flowFor(FakeVault.PLAYER);
    }

    private Path path() {
        return dir.resolve("mmocpg").resolve("trades.json");
    }

    /** As a server that has just started again finds it. */
    private void restart() throws IOException {
        open = new TradeFile(path(), VAULT_URL);
    }

    /** The server builds a new flow for every request, over the same open trades. */
    private TradeFlow flowFor(String playerId) {
        return new TradeFlow(vault.client(playerId), playerId, SUBJECT, open);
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

    @Test
    void nothingElseTradesWhileATradeIsUnanswered() throws InterruptedException {
        vault.on(BUY, 503, "busy");
        flow.buy("Coal", 2);
        int calls = vault.calls.size();
        TradeFlow next = flowFor(FakeVault.PLAYER);
        assertEquals(Result.UNRESOLVED, next.buy("Coal", 2).result());
        assertEquals(Result.UNRESOLVED, next.sell("Coal", 1).result());
        assertEquals(calls, vault.calls.size());
    }

    @Test
    void checkingAgainAsksAboutTheSameTrade() throws InterruptedException {
        vault.on(BUY, call -> FakeVault.NO_ANSWER);
        flow.buy("Coal", 2);
        assertEquals(Result.UNRESOLVED, flowFor(FakeVault.PLAYER).settle().orElseThrow().result());
        assertTrue(flow.isOpen());

        vault.on(BUY, 200, "{\"balance\":5}");
        assertEquals(Result.OK, flowFor(FakeVault.PLAYER).settle().orElseThrow().result());
        assertFalse(flow.isOpen());
        assertTrue(flowFor(FakeVault.PLAYER).settle().isEmpty());
        assertEquals(1, vault.to(BUY).stream().map(FakeVault.Call::key).distinct().count());

        flow.buy("Coal", 2);
        assertNotEquals(vault.to(BUY).get(0).key(), vault.to(BUY).get(vault.to(BUY).size() - 1).key());
    }

    @Test
    void aRefusalSettlesAnOpenTradeButBeingToldToSlowDownDoesNot() throws InterruptedException {
        vault.on(SELL, 503, "busy");
        flow.sell("Coal", 2);
        vault.on(SELL, 429, "slow down");
        assertEquals(Result.UNRESOLVED, flow.settle().orElseThrow().result());
        assertTrue(flow.isOpen());
        vault.on(SELL, 400, "insufficient quantity in vault");
        assertEquals(Result.REFUSED, flow.settle().orElseThrow().result());
        assertFalse(flow.isOpen());
    }

    @Test
    void anOpenTradeIsNeverSentForAnotherAccount() throws InterruptedException {
        vault.on(BUY, 503, "busy");
        flow.buy("Coal", 2);
        int calls = vault.calls.size();
        TradeFlow other = flowFor("player-2");
        assertEquals(Result.REFUSED, other.settle().orElseThrow().result());
        assertFalse(other.isOpen());
        assertEquals(calls, vault.calls.size());
    }

    @Test
    void anUnansweredTradeIsStillOpenAfterARestart() throws InterruptedException, IOException {
        vault.on(BUY, 503, "busy");
        flow.buy("Coal", 2);
        int calls = vault.calls.size();
        restart();

        TradeFlow next = flowFor(FakeVault.PLAYER);
        assertEquals(Result.UNRESOLVED, next.buy("Coal", 2).result());
        assertEquals(calls, vault.calls.size());
        vault.on(BUY, 200, "{\"balance\":5}");
        assertEquals(Result.OK, next.settle().orElseThrow().result());
        assertEquals(1, vault.to(BUY).stream().map(FakeVault.Call::key).distinct().count());

        restart();
        assertFalse(flowFor(FakeVault.PLAYER).isOpen());
    }

    @Test
    void aTradeIsOnDiskBeforeItIsSent() throws InterruptedException {
        List<Boolean> saved = new ArrayList<>();
        vault.on(BUY, call -> {
            try {
                saved.add(new TradeFile(path(), VAULT_URL).get(SUBJECT).isPresent());
            } catch (IOException e) {
                saved.add(false);
            }
            return new FakeVault.Answer(200, "{\"balance\":5}");
        });
        flow.buy("Coal", 2);
        assertEquals(List.of(true), saved);
        assertFalse(flow.isOpen());
    }

    @Test
    void aTradeThatCannotBeSavedIsNotSent() throws InterruptedException, IOException {
        // A directory in the way of the temporary file.
        Files.createDirectories(path().resolveSibling("trades.json.tmp").resolve("in-the-way"));
        assertEquals(Result.REFUSED, flow.buy("Coal", 2).result());
        assertTrue(vault.to(BUY).isEmpty());
        assertFalse(flow.isOpen());
    }

    @Test
    void aTradeSavedForAnotherVaultIsNotSentToThisOne() throws InterruptedException, IOException {
        vault.on(BUY, 503, "busy");
        flow.buy("Coal", 2);
        assertTrue(new TradeFile(path(), "https://other.example").get(SUBJECT).isEmpty());
        assertTrue(new TradeFile(path(), VAULT_URL).get(SUBJECT).isPresent());
    }

    @Test
    void aDamagedFileIsNotTakenForAnEmptyOne() throws IOException {
        Files.createDirectories(path().getParent());
        for (String damaged : new String[] {"", "{", "{\"trades\":[null]}", "{\"trades\":[{}]}"}) {
            Files.writeString(path(), damaged);
            assertThrows(IOException.class, () -> new TradeFile(path(), VAULT_URL), damaged);
        }
    }
}
