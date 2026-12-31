package dev.nategriff.mmocpg.net;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** The parts of Minecraft's packet buffer that {@link Payloads} uses, byte for byte. */
final class Wire {
    private Wire() {}

    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Writer varInt(int value) {
            while ((value & ~0x7F) != 0) {
                out.write((value & 0x7F) | 0x80);
                value >>>= 7;
            }
            out.write(value);
            return this;
        }

        Writer text(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            varInt(bytes.length);
            out.writeBytes(bytes);
            return this;
        }

        Writer flag(boolean value) {
            out.write(value ? 1 : 0);
            return this;
        }

        Writer int64(long value) {
            out.writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(value).array());
            return this;
        }

        byte[] bytes() {
            return out.toByteArray();
        }
    }

    /** Reads what a client sent. Anything malformed is an {@link IllegalArgumentException}. */
    static final class Reader {
        private final ByteBuffer in;

        Reader(byte[] data) {
            this.in = ByteBuffer.wrap(data);
        }

        int varInt() {
            int value = 0;
            for (int shift = 0; shift < 35; shift += 7) {
                byte next = next();
                value |= (next & 0x7F) << shift;
                if ((next & 0x80) == 0) {
                    return value;
                }
            }
            throw new IllegalArgumentException("number too long");
        }

        /** @param maxLength in characters, as Minecraft counts it */
        String text(int maxLength) {
            int length = varInt();
            if (length < 0 || length > maxLength * 3 || length > in.remaining()) {
                throw new IllegalArgumentException("text of " + length + " bytes");
            }
            byte[] bytes = new byte[length];
            in.get(bytes);
            String value = new String(bytes, StandardCharsets.UTF_8);
            if (value.length() > maxLength) {
                throw new IllegalArgumentException("text of " + value.length() + " characters");
            }
            return value;
        }

        private byte next() {
            try {
                return in.get();
            } catch (BufferUnderflowException e) {
                throw new IllegalArgumentException("message ends early", e);
            }
        }
    }
}
