package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.VaultApiClient.EnchantmentReport;
import dev.nategriff.mmocpg.net.Protocol.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SellDirectFlowTest {
    private static final String SELL = "/api/shop/minecraft/sell-direct";
    private static final List<SlotPick> COAL = List.of(new SlotPick(3, "minecraft:coal", 7));

    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final FakePort port = new FakePort(events);
    private FakeVault vault;

    @BeforeEach
    void setUp() throws IOException {
        vault = new FakeVault(events);
        vault.on("/api/shop/minecraft", 200,
            "[{\"category\":\"Material\",\"subcategory\":\"Coal\",\"sellPrice\":2,\"buyPrice\":5,\"nativeItemId\":\"minecraft:coal\"}]");
        vault.on(SELL, 200, "{\"balance\":24}");
        port.put(3, "minecraft:coal", 7);
    }

    @AfterEach
    void tearDown() {
        vault.close();
    }

    private FlowResult run(List<SlotPick> picks) throws InterruptedException {
        return new SellDirectFlow(vault.client(FakeVault.PLAYER), FakeVault.PLAYER).run(port, picks);
    }

    @Test
    void theStackIsTakenAndSavedBeforeItIsSold() throws InterruptedException {
        assertEquals(Result.OK, run(COAL).result());
        assertEquals(List.of("minecraft", "remove", "record", "save", "sell-direct", "drop"), events);
        assertTrue(port.slots.isEmpty());
        assertTrue(port.journal.isEmpty());
    }

    @Test
    void whatTheShopDoesNotBuyIsNotTaken() throws InterruptedException {
        port.put(4, "minecraft:dirt", 7);
        assertEquals(Result.REFUSED, run(List.of(new SlotPick(4, "minecraft:dirt", 7))).result());
        assertTrue(port.slots.containsKey(4));
        assertTrue(vault.to(SELL).isEmpty());
    }

    @Test
    void anEnchantedStackIsNotSold() throws InterruptedException {
        port.put(3, "minecraft:coal", 7, List.of(new EnchantmentReport("sharpness", 3)), true);
        assertEquals(Result.REFUSED, run(COAL).result());
        assertTrue(port.slots.containsKey(3));
        assertTrue(vault.to(SELL).isEmpty());
    }

    @Test
    void anUnconfirmedSaveReturnsTheStackAndSellsNothing() throws InterruptedException {
        port.saves = false;
        assertEquals(Result.REFUSED, run(COAL).result());
        assertTrue(port.slots.containsKey(3));
        assertTrue(port.journal.isEmpty());
        assertTrue(vault.to(SELL).isEmpty());
    }

    @Test
    void anUnansweredSaleIsSentAgainUnderTheSameKey() throws InterruptedException {
        vault.on(SELL, 503, "busy");
        assertEquals(Result.UNRESOLVED, run(COAL).result());
        assertEquals(1, port.journal.size());

        vault.on(SELL, 200, "{\"balance\":24}");
        new PendingSender(vault.url(), vault::client).resend(port);
        assertTrue(port.journal.isEmpty());
        assertEquals(1, vault.to(SELL).stream().map(FakeVault.Call::key).distinct().count());
    }

    @Test
    void aSaleOverTheSellingLimitIsKeptForLater() throws InterruptedException {
        vault.on(SELL, 429, "selling limit reached");
        FlowResult result = run(COAL);
        assertEquals(Result.UNRESOLVED, result.result());
        assertTrue(result.lines().get(0).contains("not taking"), result.lines().toString());
        assertEquals(1, port.journal.size());
    }

    @Test
    void aPlayerWithoutALinkSellsNothing() throws InterruptedException {
        vault.on("/api/players/me/wallet", 403, "forbidden");
        FlowResult result = run(COAL);
        assertEquals(Result.REFUSED, result.result());
        assertEquals(List.of(Text.LINK_AGAIN), result.lines());
        assertTrue(port.slots.containsKey(3));
    }
}
