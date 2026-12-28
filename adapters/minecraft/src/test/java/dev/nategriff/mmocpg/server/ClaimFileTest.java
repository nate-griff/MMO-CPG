package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.VaultApiClient.LiveItemState;
import dev.nategriff.mmocpg.server.ClaimFile.ClaimRecord;
import dev.nategriff.mmocpg.server.ClaimFile.State;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaimFileTest {
    @TempDir
    Path dir;

    private Path path() {
        return dir.resolve("mmocpg").resolve("claims.json");
    }

    private static ClaimRecord claim(String claimId, State state) {
        return new ClaimRecord("https://vault.example", "session-1", "player-1", UUID.randomUUID(), claimId,
            List.of(new LiveItemState("i1", null, 3L)), 1234, state);
    }

    @Test
    void everyChangeIsOnDiskWhenTheCallReturns() throws IOException {
        ClaimFile file = new ClaimFile(path());
        ClaimRecord first = claim("c1", State.CLAIMING);
        ClaimRecord second = claim("c2", State.GIVING);
        file.put(first);
        file.put(second);
        assertEquals(List.of(first, second), new ClaimFile(path()).all());

        file.put(first.in(State.GIVING));
        assertEquals(State.GIVING, new ClaimFile(path()).all().get(0).state());

        file.remove("c1");
        assertEquals(List.of(second), new ClaimFile(path()).all());
    }

    @Test
    void aFailedWriteLeavesTheClaimAsItWas() throws IOException {
        ClaimFile file = new ClaimFile(path());
        ClaimRecord claim = claim("c1", State.CLAIMING);
        file.put(claim);
        // A directory in the way of the temporary file.
        Files.createDirectories(path().resolveSibling("claims.json.tmp").resolve("in-the-way"));
        assertThrows(IOException.class, () -> file.put(claim.in(State.GIVING)));
        assertEquals(List.of(claim), file.all());
        assertEquals(List.of(claim), new ClaimFile(path()).all());
    }

    @Test
    void aDamagedFileIsNotTakenForAnEmptyOne() throws IOException {
        Files.createDirectories(path().getParent());
        for (String text : new String[] {"", "{", "not json", "{\"claims\":[{}]}", "{\"claims\":[null]}", "{\"claims\":null}"}) {
            Files.writeString(path(), text);
            assertThrows(IOException.class, () -> new ClaimFile(path()), text);
        }
        Files.writeString(path(), "{\"claims\":[]}");
        assertTrue(new ClaimFile(path()).all().isEmpty());
    }
}
