package dev.nategriff.mmocpg.net;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The bytes Minecraft's buffer writes, worked out by hand. */
class PayloadsTest {
    @Test
    void readsARequest() {
        // Request 300, IMPORT (ordinal 8), args {}.
        byte[] data = {(byte) 0xAC, 0x02, 0x08, 0x02, '{', '}'};

        assertEquals(new Payloads.Request(300, Protocol.Op.IMPORT, "{}"), Payloads.Request.decode(data));
    }

    @Test
    void writesAStatus() {
        byte[] data = new Payloads.Status(1, "S", true, "é", 258, "").encode();

        assertArrayEquals(new byte[] {1, 1, 'S', 1, 2, (byte) 0xC3, (byte) 0xA9, 0, 0, 0, 0, 0, 0, 1, 2, 0}, data);
    }

    @Test
    void refusesAMessageThatEndsEarlyOrClaimsTooMuch() {
        assertThrows(IllegalArgumentException.class, () -> Payloads.Request.decode(new byte[] {1}));
        assertThrows(IllegalArgumentException.class,
            () -> Payloads.Request.decode(new byte[] {1, 1, (byte) 0xFF, (byte) 0xFF, 0x7F}));
    }
}
