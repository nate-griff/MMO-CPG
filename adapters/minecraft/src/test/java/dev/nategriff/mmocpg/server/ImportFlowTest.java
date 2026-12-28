package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.net.Protocol.Result;
import dev.nategriff.mmocpg.net.RequestGate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImportFlowTest {
    private static final String PREVIEW = "/api/players/me/items/import/preview";
    private static final String IMPORT = "/api/players/me/items/import";
    private static final String IMPORTED = "{\"imported\":[{\"id\":\"i1\"}],\"rejected\":[]}";
    private static final List<SlotPick> COAL = List.of(new SlotPick(3, "minecraft:coal", 7));

    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final FakePort port = new FakePort(events);
    private FakeVault vault;

    @BeforeEach
    void setUp() throws IOException {
        vault = new FakeVault(events);
        accept(1);
        vault.on(IMPORT, 200, IMPORTED);
        port.put(3, "minecraft:coal", 7);
    }

    @AfterEach
    void tearDown() {
        vault.close();
    }

    private void accept(int stacks) {
        List<String> verdicts = new ArrayList<>();
        for (int i = 0; i < stacks; i++) {
            verdicts.add("{\"index\":" + i + ",\"accepted\":true}");
        }
        vault.on(PREVIEW, 200, "{\"results\":[" + String.join(",", verdicts) + "]}");
    }

    private FlowResult run(List<SlotPick> picks) throws InterruptedException {
        return new ImportFlow(vault.client(FakeVault.PLAYER), FakeVault.PLAYER).run(port, picks);
    }

    private PendingSender sender(String vaultUrl) {
        return new PendingSender(vaultUrl, vault::client);
    }

    private void assertNothingTaken() {
        assertTrue(port.slots.containsKey(3));
        assertFalse(events.contains("remove"));
        assertTrue(port.journal.isEmpty());
        assertTrue(vault.to(IMPORT).isEmpty());
    }

    @Test
    void theStackIsTakenAndSavedBeforeTheVaultIsTold() throws InterruptedException {
        FlowResult result = run(COAL);

        assertEquals(Result.OK, result.result());
        assertEquals(List.of("preview", "remove", "record", "save", "import", "drop"), events);
        assertTrue(port.slots.isEmpty());
        assertTrue(port.journal.isEmpty());
        FakeVault.Call sent = vault.to(IMPORT).get(0);
        assertEquals("Server " + FakeVault.SECRET, sent.auth());
        assertEquals(FakeVault.PLAYER, sent.player());
    }

    @Test
    void aStackTheVaultWouldRefuseIsNotTaken() throws InterruptedException {
        vault.on(PREVIEW, 200, "{\"results\":[{\"index\":0,\"accepted\":false,\"reason\":\"unsupported item\"}]}");
        FlowResult result = run(COAL);
        assertEquals(Result.REFUSED, result.result());
        assertTrue(result.lines().get(0).contains("unsupported item"));
        assertNothingTaken();
    }

    @Test
    void anUnansweredPreviewTakesNothing() throws InterruptedException {
        vault.on(PREVIEW, call -> FakeVault.NO_ANSWER);
        assertEquals(Result.REFUSED, run(COAL).result());
        assertNothingTaken();
    }

    @Test
    void aPlayerWhoLeavesDiesOrChangesModeAfterThePreviewKeepsTheStack() throws InterruptedException {
        vault.on(PREVIEW, call -> {
            port.canAct = false;
            return new FakeVault.Answer(200, "{\"results\":[{\"index\":0,\"accepted\":true}]}");
        });
        assertEquals(Result.REFUSED, run(COAL).result());
        assertNothingTaken();
    }

    @Test
    void aSlotThatChangedAfterThePreviewIsLeftAlone() throws InterruptedException {
        vault.on(PREVIEW, call -> {
            port.put(3, "minecraft:coal", 6);
            return new FakeVault.Answer(200, "{\"results\":[{\"index\":0,\"accepted\":true}]}");
        });
        assertEquals(Result.REFUSED, run(COAL).result());
        assertNothingTaken();
    }

    @Test
    void aSlotThatDoesNotHoldWhatTheClientSawIsLeftAlone() throws InterruptedException {
        assertEquals(Result.REFUSED, run(List.of(new SlotPick(3, "minecraft:coal", 64))).result());
        assertEquals(Result.REFUSED, run(List.of(new SlotPick(3, "minecraft:diamond", 7))).result());
        assertNothingTaken();
        assertTrue(vault.to(PREVIEW).isEmpty());
    }

    @Test
    void aStackWithDataTheVaultCannotKeepIsLeftAlone() throws InterruptedException {
        port.put(3, "minecraft:coal", 7, List.of(), false);
        assertEquals(Result.REFUSED, run(COAL).result());
        assertNothingTaken();
    }

    @Test
    void slotsThatDoNotExistAndRepeatedSlotsAreRefused() throws InterruptedException {
        assertEquals(Result.REFUSED, run(List.of(new SlotPick(-1, "minecraft:coal", 7))).result());
        assertEquals(Result.REFUSED, run(List.of(new SlotPick(999, "minecraft:coal", 7))).result());
        assertEquals(Result.REFUSED, run(List.of(COAL.get(0), COAL.get(0))).result());
        assertEquals(Result.REFUSED, run(null).result());
        assertEquals(Result.REFUSED, run(Collections.singletonList(null)).result());
        assertEquals(Result.REFUSED, run(List.of(new SlotPick(3, null, 7))).result());
        assertNothingTaken();
    }

    @Test
    void anUnconfirmedSaveReturnsTheStackAndSendsNothing() throws InterruptedException {
        port.saves = false;
        FlowResult result = run(COAL);
        assertEquals(Result.REFUSED, result.result());
        assertTrue(port.slots.containsKey(3));
        assertTrue(port.journal.isEmpty());

        port.saves = true;
        sender(vault.url()).resend(port);
        assertTrue(vault.to(IMPORT).isEmpty());
    }

    @Test
    void anUnansweredImportIsSentAgainWithTheSameKeyAndBody() throws InterruptedException {
        vault.on(IMPORT, 503, "busy");
        FlowResult result = run(COAL);
        assertEquals(Result.UNRESOLVED, result.result());
        assertTrue(port.slots.isEmpty());
        assertEquals(1, port.journal.size());

        vault.on(IMPORT, 200, IMPORTED);
        sender(vault.url()).resend(port);
        assertTrue(port.journal.isEmpty());
        List<FakeVault.Call> sent = vault.to(IMPORT);
        assertEquals(1, sent.stream().map(FakeVault.Call::key).distinct().count());
        assertEquals(1, sent.stream().map(FakeVault.Call::body).distinct().count());
        assertTrue(sent.size() >= 2);
    }

    @Test
    void anEntryForAnotherVaultIsKeptAndNotSent() throws InterruptedException {
        vault.on(IMPORT, 503, "busy");
        run(COAL);
        vault.calls.clear();
        sender("http://localhost:1").resend(port);
        assertEquals(1, port.journal.size());
        assertTrue(vault.calls.isEmpty());
    }

    @Test
    void anEntryGoesOutAsThePlayerItWasMadeFor() throws InterruptedException {
        vault.on(IMPORT, 403, "forbidden");
        FlowResult result = run(COAL);
        assertEquals(Result.UNRESOLVED, result.result());
        assertTrue(result.lines().get(0).contains("Link"));
        assertEquals(1, port.journal.size());

        vault.on("/api/players/me/wallet", 403, "forbidden");
        vault.calls.clear();
        sender(vault.url()).resend(port);
        assertEquals(1, port.journal.size());
        assertTrue(vault.calls.stream().allMatch(call -> FakeVault.PLAYER.equals(call.player())));
        assertTrue(vault.to(IMPORT).isEmpty());
    }

    @Test
    void aResendWhileTheStackIsBeingTakenWaitsForTheFlow() throws InterruptedException {
        RequestGate gate = new RequestGate();
        assertTrue(gate.tryBegin(port.subject, 1, true));
        port.saves = false;
        AtomicReference<Boolean> resent = new AtomicReference<>();
        port.duringSave = () -> resent.compareAndSet(null, gate.tryBeginBackground(port.subject));

        run(COAL);
        assertEquals(false, resent.get());
        gate.end(port.subject, true);

        assertTrue(gate.tryBeginBackground(port.subject));
        sender(vault.url()).resend(port);
        assertTrue(vault.to(IMPORT).isEmpty(), "a stack that was returned must never be sent");
    }

    @Test
    void aFullVaultKeepsTheEntryForLater() throws InterruptedException {
        vault.on(IMPORT, 200, "{\"imported\":[],\"rejected\":[{\"nativeItemId\":\"minecraft:coal\",\"reason\":\"vault full\"}]}");
        assertEquals(Result.UNRESOLVED, run(COAL).result());
        assertEquals(1, port.journal.size());

        vault.on(IMPORT, 200, IMPORTED);
        sender(vault.url()).resend(port);
        assertTrue(port.journal.isEmpty());
    }

    @Test
    void aFinalRefusalDropsTheEntryAndNamesTheItem() throws InterruptedException {
        for (int status : new int[] {400, 409}) {
            port.put(3, "minecraft:coal", 7);
            vault.on(IMPORT, status, "no");
            FlowResult result = run(COAL);
            assertEquals(Result.REFUSED, result.result());
            assertTrue(result.lines().get(0).contains("coal x7"), result.lines().toString());
            assertTrue(port.journal.isEmpty());
        }
    }

    @Test
    void anAnswerThatConfirmsNothingKeepsTheEntry() throws InterruptedException {
        for (String body : new String[] {"", "{}", "null", "not json"}) {
            port.journal = new ArrayList<>();
            port.put(3, "minecraft:coal", 7);
            vault.on(IMPORT, 200, body);
            assertEquals(Result.UNRESOLVED, run(COAL).result(), body);
            assertEquals(1, port.journal.size(), body);
        }
    }

    @Test
    void theRunStopsAtTheFirstStackThatStaysOpen() throws InterruptedException {
        port.put(4, "minecraft:coal", 1);
        port.put(5, "minecraft:coal", 2);
        accept(3);
        vault.on(IMPORT, call -> call.body().contains("\"quantity\":7")
            ? new FakeVault.Answer(200, IMPORTED) : new FakeVault.Answer(503, "busy"));
        FlowResult result = run(List.of(COAL.get(0), new SlotPick(4, "minecraft:coal", 1), new SlotPick(5, "minecraft:coal", 2)));
        assertEquals(Result.PARTIAL, result.result());
        assertEquals(1, port.journal.size());
        assertTrue(port.slots.containsKey(5));
    }
}
