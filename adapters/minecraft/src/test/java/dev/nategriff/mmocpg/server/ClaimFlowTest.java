package dev.nategriff.mmocpg.server;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.nategriff.mmocpg.net.Protocol.Result;
import dev.nategriff.mmocpg.net.RequestGate;
import dev.nategriff.mmocpg.server.ClaimFile.State;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaimFlowTest {
    private static final String SESSION = "/api/sessions/s1";
    private static final String CLAIM = SESSION + "/claim";
    private static final String RECONCILE = SESSION + "/reconcile";
    private static final String HEARTBEAT = SESSION + "/heartbeat";
    private static final String TWO_ITEMS = "{\"id\":\"s1\",\"gameId\":\"minecraft\",\"status\":\"Active\",\"items\":["
        + "{\"item\":{\"id\":\"i1\",\"quantity\":10},\"nativeItemId\":\"minecraft:coal\"},"
        + "{\"item\":{\"id\":\"i2\",\"quantity\":1},\"nativeItemId\":\"minecraft:diamond_sword\"}]}";

    @TempDir
    Path dir;

    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final FakePort port = new FakePort(events);
    private final AtomicLong now = new AtomicLong(1_000_000);
    private FakeVault vault;
    private ClaimFile file;
    private ClaimFlow flow;

    @BeforeEach
    void setUp() throws IOException {
        vault = new FakeVault(events);
        vault.on(SESSION, 200, TWO_ITEMS);
        vault.on(CLAIM, 200, "{\"claimed\":true}");
        vault.on(RECONCILE, 200, "");
        vault.on(HEARTBEAT, 200, "");
        restart();
    }

    @AfterEach
    void tearDown() {
        vault.close();
    }

    private Path claimPath() {
        return dir.resolve("claims.json");
    }

    /** Only what is on disk, and in the player's data, survives. */
    private void restart() throws IOException {
        file = new ClaimFile(claimPath());
        flow = new ClaimFlow(vault.url(), vault::client, file, now::get);
    }

    private FlowResult run() throws InterruptedException {
        return flow.run(port, FakeVault.PLAYER, "s1");
    }

    private State stateOnDisk() {
        try {
            List<ClaimFile.ClaimRecord> claims = new ClaimFile(claimPath()).all();
            return claims.isEmpty() ? null : claims.get(0).state();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private void assertSettled() {
        assertEquals(null, stateOnDisk());
        assertTrue(file.all().isEmpty());
        assertTrue(port.journal.isEmpty());
    }

    private static String items(FakeVault.Call call) {
        return new Gson().fromJson(call.body(), JsonObject.class).get("items").toString();
    }

    private String onlyReport() {
        List<FakeVault.Call> reports = vault.to(RECONCILE);
        assertEquals(1, reports.size());
        assertEquals(claimIdSent(), new Gson().fromJson(reports.get(0).body(), JsonObject.class).get("claimId").getAsString());
        return items(reports.get(0));
    }

    private String claimIdSent() {
        return new Gson().fromJson(vault.to(CLAIM).get(0).body(), JsonObject.class).get("claimId").getAsString();
    }

    // ---- One claim ----

    @Test
    void itemsAreGivenAfterTheClaimAndReportedAfterTheSave() throws InterruptedException {
        vault.on(CLAIM, call -> {
            assertEquals(State.CLAIMING, stateOnDisk());
            return new FakeVault.Answer(200, "{\"claimed\":true}");
        });
        port.duringSave = () -> assertEquals(State.GIVING, stateOnDisk());

        FlowResult result = run();

        assertEquals(Result.OK, result.result(), result.lines().toString());
        assertEquals(List.of("s1", "claim", "give", "give", "record", "save", "reconcile", "drop"), events);
        assertEquals("[{\"itemId\":\"i1\",\"quantity\":0},{\"itemId\":\"i2\",\"quantity\":0}]", onlyReport());
        assertSettled();
    }

    @Test
    void nothingIsGivenWithoutAConfirmedClaim() throws InterruptedException {
        for (FakeVault.Answer answer : List.of(new FakeVault.Answer(200, "{\"claimed\":false}"),
                new FakeVault.Answer(200, "{}"), new FakeVault.Answer(200, ""), new FakeVault.Answer(200, "not json"),
                new FakeVault.Answer(403, "forbidden"), new FakeVault.Answer(500, "broken"), FakeVault.NO_ANSWER)) {
            vault.on(CLAIM, call -> answer);
            assertEquals(Result.UNRESOLVED, run().result());
            assertEquals(0, port.gives);
            assertEquals(State.CLAIMING, stateOnDisk());
            flow.recover(port);
            assertSettled();
        }
        assertTrue(vault.to(RECONCILE).stream().allMatch(call -> items(call).equals("[]")));
    }

    @Test
    void aRefusedClaimIsForgotten() throws InterruptedException {
        for (FakeVault.Answer answer : List.of(new FakeVault.Answer(404, "session not found or not active\n"),
                new FakeVault.Answer(409, "session was claimed by another game client\n"))) {
            vault.on(CLAIM, call -> answer);
            assertEquals(Result.REFUSED, run().result());
            assertSettled();
        }
        assertEquals(0, port.gives);
        assertTrue(vault.to(RECONCILE).isEmpty());
    }

    @Test
    void whatDoesNotFitGoesHome() throws InterruptedException {
        port.room = 4;
        FlowResult result = run();
        assertEquals(Result.PARTIAL, result.result());
        assertEquals("[{\"itemId\":\"i1\",\"quantity\":6}]", onlyReport());
        assertSettled();
    }

    @Test
    void aSessionThatIsNotForThisGameOrNotOpenIsNotClaimed() throws InterruptedException {
        for (String session : new String[] {TWO_ITEMS.replace("Active", "Reconciled"),
                TWO_ITEMS.replace("\"minecraft\"", "\"stardew\""), "{}", ""}) {
            vault.on(SESSION, 200, session);
            assertEquals(Result.REFUSED, run().result());
        }
        vault.on(SESSION, 404, "session not found");
        assertEquals(Result.REFUSED, run().result());
        assertTrue(vault.to(CLAIM).isEmpty());
    }

    @Test
    void aPlayerWhoCannotActWhenTheClaimIsConfirmedGetsNothing() throws InterruptedException {
        vault.on(CLAIM, call -> {
            port.canAct = false;
            return new FakeVault.Answer(200, "{\"claimed\":true}");
        });
        assertEquals(Result.REFUSED, run().result());
        assertEquals(0, port.gives);
        assertEquals("[]", onlyReport());
        assertSettled();
    }

    @Test
    void aClaimThatCannotBeWrittenDownIsNotMade() throws Exception {
        Files.createDirectories(dir.resolve("claims.json.tmp").resolve("in-the-way"));
        assertEquals(Result.REFUSED, run().result());
        assertTrue(vault.to(CLAIM).isEmpty());
    }

    @Test
    void nothingIsGivenIfTheNextStateCannotBeWrittenDown() throws Exception {
        vault.on(CLAIM, call -> {
            try {
                Files.createDirectories(dir.resolve("claims.json.tmp").resolve("in-the-way"));
            } catch (IOException e) {
                throw new AssertionError(e);
            }
            return new FakeVault.Answer(200, "{\"claimed\":true}");
        });
        assertEquals(Result.REFUSED, run().result());
        assertEquals(0, port.gives);
        assertEquals("[]", onlyReport());
    }

    @Test
    void aClaimIsNotRepeatedWhileItIsOpen() throws InterruptedException {
        vault.on(RECONCILE, 503, "busy");
        run();
        assertEquals(2, port.gives);
        assertEquals(Result.UNRESOLVED, run().result());
        assertEquals(2, port.gives);
        assertEquals(1, vault.to(CLAIM).size());
    }

    @Test
    void anUnsavedDeliveryIsNotReportedYet() throws InterruptedException {
        port.saves = false;
        assertEquals(Result.OK, run().result());
        assertTrue(vault.to(RECONCILE).isEmpty());
        flow.recover(port);
        assertTrue(vault.to(RECONCILE).isEmpty());

        port.saves = true;
        flow.recover(port);
        assertEquals("[{\"itemId\":\"i1\",\"quantity\":0},{\"itemId\":\"i2\",\"quantity\":0}]", onlyReport());
        assertSettled();
        assertEquals(2, port.gives);
    }

    // ---- After an interruption ----

    @Test
    void afterARestartADeliveryIsReportedAndNothingIsGivenAgain() throws Exception {
        vault.on(RECONCILE, 503, "busy");
        run();
        vault.calls.removeIf(call -> call.path().equals(RECONCILE));
        vault.on(RECONCILE, 200, "");
        restart();
        flow.recover(port);
        assertEquals("[{\"itemId\":\"i1\",\"quantity\":0},{\"itemId\":\"i2\",\"quantity\":0}]", onlyReport());
        assertEquals(2, port.gives);
        assertSettled();
    }

    @Test
    void afterARestartAClaimThatGaveNothingGoesHome() throws Exception {
        vault.on(CLAIM, call -> FakeVault.NO_ANSWER);
        run();
        restart();
        flow.recover(port);
        assertEquals("[]", onlyReport());
        assertSettled();
    }

    @Test
    void afterARestartAClaimThatMayHaveGivenSomethingIsLeftToAnAdmin() throws Exception {
        vault.on(RECONCILE, 503, "busy");
        run();
        // The crash came before the player's data was saved.
        port.journal = new ArrayList<>();
        // A session read may leave items out. The claim's own list must be used.
        vault.on(SESSION, 200, "{\"id\":\"s1\",\"gameId\":\"minecraft\",\"status\":\"Active\",\"items\":[]}");
        vault.calls.removeIf(call -> call.path().equals(RECONCILE));
        vault.on(RECONCILE, 200, "");
        restart();
        flow.recover(port);
        assertEquals("[{\"itemId\":\"i1\",\"unconfirmed\":true},{\"itemId\":\"i2\",\"unconfirmed\":true}]", onlyReport());
        assertSettled();
    }

    @Test
    void aClaimThatMayHaveGivenSomethingWaitsForThePlayersData() throws Exception {
        vault.on(RECONCILE, 503, "busy");
        run();
        vault.calls.removeIf(call -> call.path().equals(RECONCILE));
        vault.on(RECONCILE, 200, "");
        restart();
        port.present = false;
        flow.recover(port);
        flow.recoverOffline(port.subject);
        assertTrue(vault.to(RECONCILE).isEmpty());
        assertEquals(State.GIVING, stateOnDisk());
        port.present = true;
        flow.recover(port);
        assertSettled();
    }

    @Test
    void aClaimThatGaveNothingIsSettledWhileThePlayerIsAway() throws InterruptedException {
        vault.on(CLAIM, call -> FakeVault.NO_ANSWER);
        run();
        flow.recoverOffline(port.subject);
        assertEquals("[]", onlyReport());
        assertSettled();
    }

    @Test
    void aDeliveryWithoutItsClaimIsReportedAgain() throws Exception {
        vault.on(RECONCILE, 503, "busy");
        run();
        Files.delete(claimPath());
        restart();
        vault.on(RECONCILE, 200, "");
        flow.recover(port);
        assertSettled();
        assertEquals(2, port.gives);
    }

    @Test
    void theVaultsFinalAnswersCloseAClaimAndOthersDoNot() throws InterruptedException {
        vault.on(RECONCILE, 503, "busy");
        run();
        for (FakeVault.Answer answer : List.of(new FakeVault.Answer(404, "no such route"),
                new FakeVault.Answer(409, "session was claimed by another game client\n"),
                new FakeVault.Answer(409, "one or more items are no longer checked out\n"),
                new FakeVault.Answer(403, "forbidden"), FakeVault.NO_ANSWER)) {
            vault.on(RECONCILE, call -> answer);
            flow.recover(port);
            assertEquals(State.GIVING, stateOnDisk());
            assertEquals(1, port.journal.size());
        }
        vault.on(RECONCILE, 409, "{\"error\":\"session was abandoned and can no longer be reconciled\",\"id\":\"s1\"}");
        flow.recover(port);
        assertSettled();

        vault.on(RECONCILE, 503, "busy");
        run();
        vault.on(RECONCILE, 404, "session not found\n");
        flow.recover(port);
        assertSettled();
    }

    @Test
    void anotherVaultHearsNothingAboutAClaim() throws InterruptedException {
        vault.on(RECONCILE, 503, "busy");
        run();
        vault.calls.clear();
        ClaimFlow elsewhere = new ClaimFlow("http://localhost:1", vault::client, file, now::get);
        elsewhere.recover(port);
        elsewhere.recoverOffline(port.subject);
        elsewhere.heartbeat();
        assertTrue(vault.calls.isEmpty());
        assertEquals(State.GIVING, stateOnDisk());
        assertEquals(1, port.journal.size());
    }

    @Test
    void recoveryLeavesARunningClaimAlone() throws Exception {
        RequestGate gate = new RequestGate();
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        vault.on(CLAIM, call -> {
            asked.countDown();
            try {
                assertTrue(answer.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return new FakeVault.Answer(200, "{\"claimed\":true}");
        });
        assertTrue(gate.tryBegin(port.subject, 1, true));
        CompletableFuture<FlowResult> running = CompletableFuture.supplyAsync(() -> {
            try {
                return run();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                gate.end(port.subject, true);
            }
        });
        assertTrue(asked.await(10, TimeUnit.SECONDS));

        gate.disconnected(port.subject);
        assertFalse(gate.tryBeginBackground(port.subject), "recovery must not start now");
        assertTrue(vault.to(RECONCILE).isEmpty());

        answer.countDown();
        assertEquals(Result.OK, running.get(10, TimeUnit.SECONDS).result());
        assertTrue(gate.tryBeginBackground(port.subject));
        flow.recover(port);
        assertEquals(2, port.gives);
        assertEquals(1, vault.to(RECONCILE).size());
    }

    // ---- Heartbeats ----

    @Test
    void anOpenDeliveryIsKeptAliveForADay() throws InterruptedException {
        vault.on(RECONCILE, 503, "busy");
        run();
        port.present = false;
        flow.heartbeat();
        assertEquals(1, vault.to(HEARTBEAT).size());
        assertTrue(vault.to(HEARTBEAT).get(0).body().contains(claimIdSent()));

        now.addAndGet(TimeUnit.HOURS.toMillis(24));
        flow.heartbeat();
        assertEquals(2, vault.to(HEARTBEAT).size());
        now.addAndGet(1);
        flow.heartbeat();
        assertEquals(2, vault.to(HEARTBEAT).size());
    }

    @Test
    void aClaimThatWasNeverConfirmedIsNotKeptAlive() throws InterruptedException {
        vault.on(CLAIM, call -> FakeVault.NO_ANSWER);
        run();
        flow.heartbeat();
        assertTrue(vault.to(HEARTBEAT).isEmpty());
    }
}
