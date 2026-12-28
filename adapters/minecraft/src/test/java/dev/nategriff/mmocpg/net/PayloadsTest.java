package dev.nategriff.mmocpg.net;

import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PayloadsTest {
    private static <T> void assertRoundTrips(StreamCodec<FriendlyByteBuf, T> codec, T payload) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        codec.encode(buf, payload);
        assertEquals(payload, codec.decode(buf));
        assertEquals(0, buf.readableBytes());
    }

    @Test
    void everyPayloadRoundTrips() {
        assertRoundTrips(Payloads.Hello.CODEC, new Payloads.Hello(Protocol.VERSION));
        assertRoundTrips(Payloads.Status.CODEC, new Payloads.Status(1, "A server", true, "alex", 1L << 40, "é"));
        assertRoundTrips(Payloads.Link.CODEC, new Payloads.Link());
        assertRoundTrips(Payloads.LinkCode.CODEC, new Payloads.LinkCode("ab12", "https://vault.example", 1234567890123L));
        for (Op op : Op.values()) {
            assertRoundTrips(Payloads.Request.CODEC, new Payloads.Request(7, op, "{\"a\":1}"));
        }
        for (Result result : Result.values()) {
            assertRoundTrips(Payloads.Response.CODEC, new Payloads.Response(7, result, "[]", "done"));
        }
    }

    @Test
    void anOpFromANewerClientIsUnknown() {
        for (int id : new int[] {-1, Op.values().length, Integer.MAX_VALUE}) {
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            buf.writeVarInt(1);
            buf.writeVarInt(id);
            buf.writeUtf("{}");
            assertEquals(new Payloads.Request(1, Op.UNKNOWN, "{}"), Payloads.Request.CODEC.decode(buf));
        }
        assertFalse(Op.UNKNOWN.isAction());
    }

    @Test
    void aLinkCodeIsNotPrinted() {
        assertFalse(new Payloads.LinkCode("secret-code", "https://vault.example", 1).toString().contains("secret-code"));
    }
}
