package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.net.Payloads;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinkFlowTest {
    private static final String START = "/api/server/link/start";
    private static final String POLL = "/api/server/link/poll";
    private final UUID subject = UUID.randomUUID();
    private FakeVault vault;
    private LinkFlow flow;

    @BeforeEach
    void setUp() throws IOException {
        vault = new FakeVault(new ArrayList<>());
        flow = new LinkFlow(vault.client(null), "https://vault.example");
    }

    @AfterEach
    void tearDown() {
        vault.close();
    }

    @Test
    void theCodeIsForThisAccountAndNamesNoPlayer() throws Exception {
        vault.on(START, 200, "{\"code\":\"abc\",\"expiresAt\":\"2099-01-02T03:04:05.678901Z\"}");
        assertEquals(new Payloads.LinkCode("abc", "https://vault.example", 4070991845678L), flow.start(subject, "alex"));
        FakeVault.Call call = vault.to(START).get(0);
        assertTrue(call.body().contains("\"subjectId\":\"" + subject + "\""));
        assertTrue(call.body().contains("\"subjectName\":\"alex\""));
        assertEquals("Server " + FakeVault.SECRET, call.auth());
        assertEquals(null, call.player());
    }

    @Test
    void anAnswerWithoutACodeIsAnError() {
        vault.on(START, 200, "{}");
        assertThrows(IOException.class, () -> flow.start(subject, "alex"));
    }

    @Test
    void pollingEndsOnlyOnAFinalAnswer() throws InterruptedException {
        Payloads.LinkCode code = new Payloads.LinkCode("abc", "https://vault.example", Long.MAX_VALUE);
        for (FakeVault.Answer waiting : new FakeVault.Answer[] {
            new FakeVault.Answer(202, ""), new FakeVault.Answer(202, "{\"status\":\"pending\"}"),
            new FakeVault.Answer(503, "busy"), FakeVault.NO_ANSWER,
        }) {
            vault.on(POLL, call -> waiting);
            assertEquals(LinkFlow.Progress.WAITING, flow.poll(code));
        }
        vault.on(POLL, 200, "{\"playerId\":\"player-1\"}");
        assertEquals(LinkFlow.Progress.LINKED, flow.poll(code));
        vault.on(POLL, 404, "no such code");
        assertEquals(LinkFlow.Progress.OVER, flow.poll(code));
        vault.on(POLL, 410, "expired");
        assertEquals(LinkFlow.Progress.OVER, flow.poll(code));
    }

    @Test
    void anExpiredCodeIsNotAskedAbout() throws InterruptedException {
        assertEquals(LinkFlow.Progress.OVER, flow.poll(new Payloads.LinkCode("abc", "https://vault.example", 1)));
        assertTrue(vault.calls.isEmpty());
    }
}
