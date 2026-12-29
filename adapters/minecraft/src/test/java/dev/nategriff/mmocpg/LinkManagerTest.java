package dev.nategriff.mmocpg;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LinkManagerTest {
    private static final UUID ACCOUNT = UUID.fromString("0f0e0d0c-0b0a-4908-8706-050403020100");

    private HttpServer server;
    private HttpServer server2;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (server2 != null) {
            server2.stop(0);
        }
    }

    private HttpServer startServer() throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        s.setExecutor(null);
        s.start();
        return s;
    }

    private void respond(HttpServer s, String path, int status, String json) {
        s.createContext(path, exchange -> {
            byte[] body = json.getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
    }

    // --- Brief's Step 2 tests -------------------------------------------------

    @Test
    void loadSavedTokenReturnsEmptyWhenNoFileExists(@TempDir Path configDir) {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        assertTrue(manager.loadSavedToken().isEmpty());
        assertEquals(LinkManager.State.NOT_LINKED, manager.getState());
    }

    // ==================================================================
    // Issue #40: useNamespacedCommands opt-in.
    // ==================================================================

    @Test
    void twoArgConstructorDefaultsUseNamespacedCommandsToFalse(@TempDir Path configDir) {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        assertFalse(manager.useNamespacedCommands());
    }

    @Test
    void threeArgConstructorSetsUseNamespacedCommands(@TempDir Path configDir) {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080", true);
        assertTrue(manager.useNamespacedCommands());
    }

    @Test
    void loadSavedTokenReadsPersistedTokenAndSetsLinkedState(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("adapter-token.json"), "{\"token\":\"saved-token-value\"}");

        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        Optional<String> token = manager.loadSavedToken();
        assertEquals("saved-token-value", token.orElseThrow());
        assertEquals(LinkManager.State.LINKED, manager.getState());
    }

    @Test
    void saveTokenPersistsToConfigDir(@TempDir Path configDir) throws Exception {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        manager.saveToken("new-token-value");

        Path savedFile = configDir.resolve("mmocpg").resolve("adapter-token.json");
        assertTrue(Files.exists(savedFile));
        assertTrue(Files.readString(savedFile).contains("new-token-value"));
        assertEquals(LinkManager.State.LINKED, manager.getState());
    }

    // --- startLinking / background poll behavior --------------------------
    //
    // These exercise the concurrency-sensitive parts of the class: the
    // background poll thread writing state/currentToken while a test thread
    // (standing in for the render thread) reads them via getState() /
    // loadSavedToken(). Without correct visibility (volatile fields), these
    // would be flaky rather than reliably failing, which is why the brief's
    // Step 2 tests alone don't exercise this path.

    @Test
    void startLinkingInvokesOnCodeReadyImmediatelyWithServerCode(@TempDir Path configDir) throws Exception {
        server = startServer();
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"ABCD1234\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        respond(server, "/api/adapter/link/poll", 202, "{\"status\":\"pending\"}");

        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch codeLatch = new CountDownLatch(1);
        AtomicReference<String> receivedCode = new AtomicReference<>();

        manager.startLinking(
            ACCOUNT, "alex",
            code -> { receivedCode.set(code); codeLatch.countDown(); },
            () -> fail("onLinked should not fire while poll keeps returning pending"),
            e -> fail("onError should not fire for a pending poll: " + e)
        );

        assertTrue(codeLatch.await(5, TimeUnit.SECONDS), "onCodeReady did not fire in time");
        assertEquals("ABCD1234", receivedCode.get());
        assertEquals(LinkManager.State.LINKING, manager.getState());

        manager.unlink(); // stop the background poll loop before the server goes away
    }

    @Test
    void startLinkingNamesTheGameAccount(@TempDir Path configDir) throws Exception {
        server = startServer();
        AtomicReference<String> sent = new AtomicReference<>();
        server.createContext("/api/adapter/link/start", exchange -> {
            sent.set(new String(exchange.getRequestBody().readAllBytes()));
            byte[] body = "{\"code\":\"NAMED001\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch codeLatch = new CountDownLatch(1);

        manager.startLinking(ACCOUNT, "alex", code -> codeLatch.countDown(), () -> { }, e -> { });

        assertTrue(codeLatch.await(5, TimeUnit.SECONDS), "onCodeReady did not fire in time");
        assertTrue(sent.get().contains("\"subjectId\":\"" + ACCOUNT + "\""), sent.get());
        assertTrue(sent.get().contains("\"subjectName\":\"alex\""), sent.get());
        manager.unlink();
    }

    @Test
    void startLinkingPersistsTokenAndSignalsOnLinkedWhenPollConfirms(@TempDir Path configDir) throws Exception {
        server = startServer();
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"WXYZ5678\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        respond(server, "/api/adapter/link/poll", 200, "{\"token\":\"issued-token-abc\",\"playerId\":\"p1\"}");

        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch linkedLatch = new CountDownLatch(1);

        manager.startLinking(
            ACCOUNT, "alex",
            code -> { },
            linkedLatch::countDown,
            e -> fail("onError should not fire when poll confirms: " + e)
        );

        assertTrue(linkedLatch.await(10, TimeUnit.SECONDS), "onLinked did not fire in time");
        // getState()/loadSavedToken() below run on this test thread, not the
        // poll thread that wrote them — this is the cross-thread visibility
        // this task's volatile fix protects.
        assertEquals(LinkManager.State.LINKED, manager.getState());
        Path savedFile = configDir.resolve("mmocpg").resolve("adapter-token.json");
        assertTrue(Files.exists(savedFile));
        assertEquals("issued-token-abc", manager.loadSavedToken().orElseThrow());
    }

    @Test
    void startLinkingReportsErrorAndStopsPollingOn410Gone(@TempDir Path configDir) throws Exception {
        server = startServer();
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"GONE0001\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        AtomicInteger pollCount = new AtomicInteger();
        server.createContext("/api/adapter/link/poll", exchange -> {
            pollCount.incrementAndGet();
            byte[] body = "code already used or expired".getBytes();
            exchange.sendResponseHeaders(410, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch errorLatch = new CountDownLatch(1);
        AtomicReference<Exception> receivedError = new AtomicReference<>();

        manager.startLinking(
            ACCOUNT, "alex",
            code -> { },
            () -> fail("onLinked should not fire on a 410"),
            e -> { receivedError.set(e); errorLatch.countDown(); }
        );

        assertTrue(errorLatch.await(10, TimeUnit.SECONDS), "onError did not fire in time");
        assertInstanceOf(VaultApiClient.VaultApiException.class, receivedError.get());
        assertEquals(410, ((VaultApiClient.VaultApiException) receivedError.get()).statusCode);
        assertEquals(LinkManager.State.NOT_LINKED, manager.getState());

        int countAfterError = pollCount.get();
        Thread.sleep(3500); // longer than the 3s poll interval
        assertEquals(countAfterError, pollCount.get(), "polling should have stopped after the terminal 410");
    }

    @Test
    void startLinkingReportsErrorAndStopsPollingOn404UnknownCode(@TempDir Path configDir) throws Exception {
        // The vault's Poll handler (vault-worker/src/routes/link.ts) returns
        // 404 "unknown code" when the code was never created or the row is
        // gone outright (e.g. a DB reset mid-flow) — distinct from 410, which
        // means "existed but expired/claimed". A 404 can never resolve into
        // success, so LinkManager should treat it as terminal too rather than
        // polling silently until some other bound kicks in.
        server = startServer();
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"UNKNOWN1\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        respond(server, "/api/adapter/link/poll", 404, "unknown code");

        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch errorLatch = new CountDownLatch(1);
        AtomicReference<Exception> receivedError = new AtomicReference<>();

        manager.startLinking(
            ACCOUNT, "alex",
            code -> { },
            () -> fail("onLinked should not fire on a 404"),
            e -> { receivedError.set(e); errorLatch.countDown(); }
        );

        assertTrue(errorLatch.await(10, TimeUnit.SECONDS), "onError did not fire in time");
        assertInstanceOf(VaultApiClient.VaultApiException.class, receivedError.get());
        assertEquals(404, ((VaultApiClient.VaultApiException) receivedError.get()).statusCode);
        assertEquals(LinkManager.State.NOT_LINKED, manager.getState());
    }

    @Test
    void reentrantStartLinkingStopsThePreviousPollLoop(@TempDir Path configDir) throws Exception {
        server = startServer();
        AtomicInteger firstCodePolls = new AtomicInteger();
        AtomicInteger secondCodePolls = new AtomicInteger();
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"FIRST001\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        server.createContext("/api/adapter/link/poll", exchange -> {
            // Poll is POST-with-body now (issue #72 item 3c), not
            // GET-with-query-param, so the code under test is read from the
            // request body rather than exchange.getRequestURI().getQuery().
            String requestBody = new String(exchange.getRequestBody().readAllBytes());
            if (requestBody.contains("FIRST001")) {
                firstCodePolls.incrementAndGet();
            } else {
                secondCodePolls.incrementAndGet();
            }
            byte[] body = "{\"status\":\"pending\"}".getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch firstCodeLatch = new CountDownLatch(1);
        manager.startLinking(ACCOUNT, "alex", code -> firstCodeLatch.countDown(), () -> { }, e -> { });
        assertTrue(firstCodeLatch.await(5, TimeUnit.SECONDS));

        // Let the first poll loop fire at least once so we know its thread is alive.
        Thread.sleep(3500);
        assertTrue(firstCodePolls.get() >= 1, "expected the first flow's poll loop to have run");

        // Re-open (e.g. the screen was re-opened): a second startLinking call
        // must not leak the first flow's background thread.
        server.removeContext("/api/adapter/link/start");
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"SECOND02\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        CountDownLatch secondCodeLatch = new CountDownLatch(1);
        manager.startLinking(ACCOUNT, "alex", code -> secondCodeLatch.countDown(), () -> { }, e -> { });
        assertTrue(secondCodeLatch.await(5, TimeUnit.SECONDS));

        int firstCountAtSwitch = firstCodePolls.get();
        Thread.sleep(3500); // long enough for another poll cycle to have happened, for either flow

        assertEquals(firstCountAtSwitch, firstCodePolls.get(), "first flow's poll loop should have been shut down, not left running");
        assertTrue(secondCodePolls.get() >= 1, "second flow's poll loop should be the one still running");

        manager.unlink();
    }

    // --- generation guard: stale poll task must not resurrect superseded state -----
    //
    // These target the gap left by shutdownNow() alone: it only *attempts* to
    // interrupt an in-flight poll task and can't stop one that's already past
    // its last interruptible point. See LinkManager's stopPolling()/generation
    // field and startLinking()'s myGeneration capture.
    //
    // A literal reproduction of "task already has the HTTP response in hand,
    // about to call saveToken()" isn't reliably reproducible through real
    // thread timing: java.net.http.HttpClient's blocking send() responds to
    // Thread.interrupt() by throwing InterruptedException promptly (verified
    // directly: interrupting a send() blocked on a 3s-delayed server response
    // unblocks it via InterruptedException in ~300ms, well before the
    // response arrives) — so stopPolling()'s shutdownNow() reliably aborts an
    // in-flight poll's HTTP call before it can reach the success branch. The
    // exact window the finding describes is therefore a genuine, narrow
    // scheduling-level race, not one a test can force open through the public
    // API alone. The two tests below cover it from both practical angles:
    // a real concurrent race that exercises the same guard via the
    // generic-exception branch, and a targeted test of the success branch
    // (the one saveToken() actually lives in) via a direct generation bump.

    @Test
    void reentrantStartLinkingDuringInFlightPollDoesNotLetStaleResponseOverwriteNewFlowState(@TempDir Path configDir) throws Exception {
        server = startServer();
        CountDownLatch firstPollReceived = new CountDownLatch(1);
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"RACE0001\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        server.createContext("/api/adapter/link/poll", exchange -> {
            // Poll is POST-with-body now (issue #72 item 3c); read the code
            // under test from the request body rather than the query string.
            String requestBody = new String(exchange.getRequestBody().readAllBytes());
            byte[] body;
            if (requestBody.contains("RACE0001")) {
                firstPollReceived.countDown();
                // Hold the response open so the test thread has a window to
                // race a reentrant startLinking() call in while this poll
                // is genuinely in flight.
                try {
                    Thread.sleep(4000);
                } catch (InterruptedException ignored) {
                }
                body = "{\"token\":\"first-flow-stale-token\",\"playerId\":\"p1\"}".getBytes();
            } else {
                // Any other code -- i.e. the second flow's own real poll
                // (RACE0002) -- must stay "pending" for the whole test.
                // This used to fall through to the same real-token response
                // above, which raced the test's own assertion window against
                // the second flow's genuine 3s poll cycle: that poll would
                // legitimately resolve to LINKED around the same instant the
                // test checks for staleness, failing intermittently for a
                // reason that has nothing to do with the generation guard
                // this test exists to verify.
                body = "{\"status\":\"pending\"}".getBytes();
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch firstCodeLatch = new CountDownLatch(1);
        manager.startLinking(
            ACCOUNT, "alex",
            code -> firstCodeLatch.countDown(),
            () -> fail("first flow's onLinked must not fire once its generation has been superseded"),
            e -> fail("first flow's onError must not fire once its generation has been superseded: " + e)
        );
        assertTrue(firstCodeLatch.await(5, TimeUnit.SECONDS));
        assertTrue(firstPollReceived.await(6, TimeUnit.SECONDS), "expected the first flow's poll request to have been issued");

        // The first flow's poll is now blocked server-side, mid-HTTP-call.
        // Re-enter startLinking() right now for a second flow: this calls
        // stopPolling(), which bumps the generation and shutdownNow()s the
        // first flow's executor, interrupting its blocked call.
        server.removeContext("/api/adapter/link/start");
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"RACE0002\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        CountDownLatch secondCodeLatch = new CountDownLatch(1);
        manager.startLinking(ACCOUNT, "alex", code -> secondCodeLatch.countDown(), () -> { }, e -> { });
        assertTrue(secondCodeLatch.await(5, TimeUnit.SECONDS));
        assertEquals(LinkManager.State.LINKING, manager.getState());

        // Give the first flow's now-interrupted, stale poll task time to
        // unwind through its exception handler. Without the generation
        // guard it would set state back to NOT_LINKED (and fire its
        // onError, which fail()s above) right after the second flow set it
        // to LINKING.
        Thread.sleep(3000);

        assertEquals(LinkManager.State.LINKING, manager.getState(),
            "the stale first-flow poll task must not have overwritten the second flow's state");

        manager.unlink();
    }

    @Test
    void staleGenerationPreventsSuccessfulPollFromPersistingTokenOrFlippingState(@TempDir Path configDir) throws Exception {
        // Directly targets the exact branch the finding calls out: the
        // success path where a poll task is about to call saveToken() (and
        // thus write currentToken/state). Bumping `generation` via
        // reflection - rather than by calling unlink()/startLinking(), which
        // would also shutdownNow() and reliably interrupt (and abort) this
        // flow's in-flight HTTP call before it ever reached this branch -
        // simulates precisely the race window shutdownNow() alone can't
        // close: a stopPolling() has already run elsewhere, but this poll
        // task already has its successful response in hand.
        server = startServer();
        respond(server, "/api/adapter/link/start", 200, "{\"code\":\"STALE001\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}");
        respond(server, "/api/adapter/link/poll", 200, "{\"token\":\"stale-token-should-not-persist\",\"playerId\":\"p1\"}");

        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch codeLatch = new CountDownLatch(1);

        manager.startLinking(
            ACCOUNT, "alex",
            code -> codeLatch.countDown(),
            () -> fail("onLinked must not fire once this flow's generation has been superseded"),
            e -> fail("onError should not fire for a successful poll: " + e)
        );
        assertTrue(codeLatch.await(5, TimeUnit.SECONDS));
        assertEquals(LinkManager.State.LINKING, manager.getState());

        Field generationField = LinkManager.class.getDeclaredField("generation");
        generationField.setAccessible(true);
        generationField.setInt(manager, generationField.getInt(manager) + 1);

        // Longer than the 3s poll interval, with a generous margin, so the
        // still-running scheduled task actually receives the successful
        // response and reaches the (now-failing) generation check.
        Thread.sleep(4500);

        assertEquals(LinkManager.State.LINKING, manager.getState(),
            "a poll task from a superseded generation must not flip state to LINKED");
        Path savedFile = configDir.resolve("mmocpg").resolve("adapter-token.json");
        assertFalse(Files.exists(savedFile), "a superseded poll task must not persist a token to disk");

        manager.unlink();
    }

    // ==================================================================
    // Issue #47: baseUrl becomes mutable via setBaseUrl(), and buildClient()
    // picks up the new value for every VaultApiClient it builds afterward —
    // no new LinkManager instance required.
    // ==================================================================

    @Test
    void baseUrlReturnsTheConstructorValue(@TempDir Path configDir) {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        assertEquals("http://localhost:8080", manager.baseUrl());
    }

    @Test
    void setBaseUrlUpdatesWhatBaseUrlReturns(@TempDir Path configDir) {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        manager.setBaseUrl("https://vault.example.com");
        assertEquals("https://vault.example.com", manager.baseUrl());
    }

    @Test
    void setBaseUrlRejectsNull(@TempDir Path configDir) {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        assertThrows(IllegalArgumentException.class, () -> manager.setBaseUrl(null));
    }

    @Test
    void setBaseUrlRejectsBlank(@TempDir Path configDir) {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        assertThrows(IllegalArgumentException.class, () -> manager.setBaseUrl("   "));
    }

    @Test
    void buildClientAfterSetBaseUrlTargetsTheNewVaultWithoutANewLinkManager(@TempDir Path configDir) throws Exception {
        // Two real local servers standing in for two different vaults, each
        // answering the same endpoint (getWallet -> GET /api/players/me/wallet)
        // with an identifiably different balance. If buildClient() picks up
        // setBaseUrl()'s new value, the *same* LinkManager instance must be
        // able to reach both, one after the other, with no reconstruction.
        server = startServer();
        respond(server, "/api/players/me/wallet", 200, "{\"balance\":111}");
        server2 = startServer();
        respond(server2, "/api/players/me/wallet", 200, "{\"balance\":222}");

        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        assertEquals(111L, manager.buildClient().getWallet().balance(),
            "should reach the first server before any setBaseUrl() call");

        manager.setBaseUrl("http://localhost:" + server2.getAddress().getPort());
        assertEquals(222L, manager.buildClient().getWallet().balance(),
            "the same LinkManager instance should reach the second server immediately after setBaseUrl()");
    }

    @Test
    void setBaseUrlToADifferentUrlUnlinksTheOldToken(@TempDir Path configDir) throws Exception {
        // Issue #47's core requirement: a bearer token issued by one vault is
        // meaningless against a different one, so changing the URL must clear
        // it via the same unlink() a manual "unlink" action would use.
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        manager.saveToken("old-vault-token");
        assertEquals(LinkManager.State.LINKED, manager.getState());
        Path savedFile = configDir.resolve("mmocpg").resolve("adapter-token.json");
        assertTrue(Files.exists(savedFile));

        manager.setBaseUrl("https://a-different-vault.example.com");

        assertEquals(LinkManager.State.NOT_LINKED, manager.getState());
        assertFalse(Files.exists(savedFile), "the old vault's token file should have been deleted");
    }

    @Test
    void setBaseUrlToTheSameUrlDoesNotUnlink(@TempDir Path configDir) throws Exception {
        // Re-saving the settings screen without changing anything should not
        // be a surprise logout.
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        manager.saveToken("still-good-token");
        assertEquals(LinkManager.State.LINKED, manager.getState());

        manager.setBaseUrl("http://localhost:8080");

        assertEquals(LinkManager.State.LINKED, manager.getState());
        assertEquals("still-good-token", manager.loadSavedToken().orElseThrow());
    }

    // ==================================================================
    // A link token belongs to the vault that issued it.
    // ==================================================================

    @Test
    void aSavedTokenIsNotUsedOnceTheConfiguredAddressChanges(@TempDir Path configDir) throws Exception {
        new LinkManager(configDir, "http://localhost:8080").saveToken("issued-by-8080");

        LinkManager moved = new LinkManager(configDir, "https://elsewhere.example.com");
        assertTrue(moved.loadSavedToken().isEmpty());
        assertEquals(LinkManager.State.NOT_LINKED, moved.getState());

        LinkManager back = new LinkManager(configDir, "http://localhost:8080");
        assertEquals("issued-by-8080", back.loadSavedToken().orElseThrow());
    }

    @Test
    void aTokenFileFromAnEarlierVersionIsBoundToTheCurrentAddress(@TempDir Path configDir) throws Exception {
        Files.createDirectories(configDir.resolve("mmocpg"));
        Files.writeString(configDir.resolve("mmocpg").resolve("adapter-token.json"), "{\"token\":\"old-format\"}");

        assertEquals("old-format",
            new LinkManager(configDir, "http://localhost:8080").loadSavedToken().orElseThrow());

        assertTrue(new LinkManager(configDir, "https://elsewhere.example.com").loadSavedToken().isEmpty());
    }

    @Test
    void aTrailingSlashOrADefaultPortIsStillTheSameVault(@TempDir Path configDir) throws Exception {
        new LinkManager(configDir, "https://Vault.example.com").saveToken("same-vault");

        assertEquals("same-vault",
            new LinkManager(configDir, "https://vault.example.com:443/").loadSavedToken().orElseThrow());
    }

    @Test
    void startLinkingReturnsBeforeTheVaultAnswers(@TempDir Path configDir) throws Exception {
        server = startServer();
        CountDownLatch answer = new CountDownLatch(1);
        server.createContext("/api/adapter/link/start", exchange -> {
            try {
                answer.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            byte[] body = "{\"code\":\"SLOW0001\",\"expiresAt\":\"2026-08-04T12:00:00Z\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        CountDownLatch codeLatch = new CountDownLatch(1);

        long started = System.nanoTime();
        manager.startLinking(ACCOUNT, "alex", code -> codeLatch.countDown(), () -> { }, e -> { });
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue(waited < 2000, "startLinking waited " + waited + "ms for the vault");
        assertEquals(LinkManager.State.LINKING, manager.getState());
        answer.countDown();
        assertTrue(codeLatch.await(5, TimeUnit.SECONDS));
        manager.unlink();
    }

    @Test
    void aRejectedTokenDropsTheLinkSoThePlayerCanLinkAgain(@TempDir Path configDir) throws Exception {
        server = startServer();
        respond(server, "/api/players/me/wallet", 401, "unauthorized");
        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        manager.saveToken("revoked-token");

        assertThrows(VaultApiClient.VaultApiException.class, () -> manager.buildClient().getWallet());

        assertEquals(LinkManager.State.NOT_LINKED, manager.getState());
    }

    @Test
    void aServerErrorKeepsTheLink(@TempDir Path configDir) throws Exception {
        server = startServer();
        respond(server, "/api/players/me/wallet", 500, "boom");
        LinkManager manager = new LinkManager(configDir, "http://localhost:" + server.getAddress().getPort());
        manager.saveToken("good-token");

        assertThrows(VaultApiClient.VaultApiException.class, () -> manager.buildClient().getWallet());

        assertEquals(LinkManager.State.LINKED, manager.getState());
    }

    @Test
    void aDamagedTokenFileMeansLinkingAgainAndNotACrash(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("adapter-token.json"), "{\"token\":\"cut-of");

        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");

        assertTrue(manager.loadSavedToken().isEmpty());
        assertEquals(LinkManager.State.NOT_LINKED, manager.getState());
    }

    @Test
    void aPollThatGetsNoAnswerKeepsWaitingUntilTheCodeExpires(@TempDir Path configDir) throws Exception {
        server = startServer();
        server.createContext("/api/adapter/link/poll", HttpExchange::close);
        String url = "http://localhost:" + server.getAddress().getPort();
        LinkManager manager = new LinkManager(configDir, url);
        VaultApiClient client = new VaultApiClient(url, null);
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        AtomicInteger errors = new AtomicInteger();

        manager.linkExpiresAt = System.currentTimeMillis() + 60_000;
        manager.pollOnce(executor, client, url, "ABCD", 0, () -> { }, e -> errors.incrementAndGet());
        assertEquals(0, errors.get());
        assertFalse(executor.isShutdown());

        manager.linkExpiresAt = System.currentTimeMillis() - 1;
        manager.pollOnce(executor, client, url, "ABCD", 0, () -> { }, e -> errors.incrementAndGet());
        assertEquals(1, errors.get());
        assertTrue(executor.isShutdown());
    }
}
