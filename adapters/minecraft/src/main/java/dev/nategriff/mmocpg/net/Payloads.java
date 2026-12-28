package dev.nategriff.mmocpg.net;

import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** The messages between the client mod and the server mod. The client only states what it wants. */
public final class Payloads {
    /** Longest {@code argsJson} the server reads. */
    public static final int MAX_ARGS_LENGTH = 16_000;
    /** Longest {@code json} the server sends. */
    public static final int MAX_JSON_LENGTH = 500_000;
    private static final int MAX_TEXT_LENGTH = 4_000;
    /** Enough for the longest {@code json} at three bytes a character, with the rest of the message. */
    private static final int MAX_RESPONSE_BYTES = 3 * (MAX_JSON_LENGTH + MAX_TEXT_LENGTH) + 64;

    private Payloads() {}

    public record Hello(int protocol) implements CustomPacketPayload {
        public static final Type<Hello> TYPE = typeOf("hello");
        public static final StreamCodec<FriendlyByteBuf, Hello> CODEC = CustomPacketPayload.codec(
            (payload, buf) -> buf.writeVarInt(payload.protocol), buf -> new Hello(buf.readVarInt()));

        @Override
        public Type<Hello> type() {
            return TYPE;
        }
    }

    /** {@code problem} is empty when there is none. */
    public record Status(
        int protocol, String serverName, boolean linked, String playerName, long balance, String problem
    ) implements CustomPacketPayload {
        public static final Type<Status> TYPE = typeOf("status");
        public static final StreamCodec<FriendlyByteBuf, Status> CODEC = CustomPacketPayload.codec(
            (payload, buf) -> {
                buf.writeVarInt(payload.protocol);
                writeText(buf, payload.serverName);
                buf.writeBoolean(payload.linked);
                writeText(buf, payload.playerName);
                buf.writeLong(payload.balance);
                writeText(buf, payload.problem);
            },
            buf -> new Status(buf.readVarInt(), readText(buf), buf.readBoolean(), readText(buf), buf.readLong(),
                readText(buf)));

        @Override
        public Type<Status> type() {
            return TYPE;
        }
    }

    public record Link() implements CustomPacketPayload {
        public static final Type<Link> TYPE = typeOf("link");
        public static final StreamCodec<FriendlyByteBuf, Link> CODEC = CustomPacketPayload.codec(
            (payload, buf) -> { }, buf -> new Link());

        @Override
        public Type<Link> type() {
            return TYPE;
        }
    }

    /** {@code expiresAt} is in milliseconds since 1970. */
    public record LinkCode(String code, String dashboardUrl, long expiresAt) implements CustomPacketPayload {
        public static final Type<LinkCode> TYPE = typeOf("link_code");
        public static final StreamCodec<FriendlyByteBuf, LinkCode> CODEC = CustomPacketPayload.codec(
            (payload, buf) -> {
                writeText(buf, payload.code);
                writeText(buf, payload.dashboardUrl);
                buf.writeLong(payload.expiresAt);
            },
            buf -> new LinkCode(readText(buf), readText(buf), buf.readLong()));

        @Override
        public Type<LinkCode> type() {
            return TYPE;
        }

        /** Without the code, which must not reach a log. */
        @Override
        public String toString() {
            return "LinkCode[dashboardUrl=" + dashboardUrl + ", expiresAt=" + expiresAt + "]";
        }
    }

    /** {@code requestId} counts up from 1 on each connection. */
    public record Request(int requestId, Op op, String argsJson) implements CustomPacketPayload {
        public static final Type<Request> TYPE = typeOf("request");
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = CustomPacketPayload.codec(
            (payload, buf) -> {
                buf.writeVarInt(payload.requestId);
                buf.writeVarInt(payload.op.ordinal());
                buf.writeUtf(payload.argsJson, MAX_ARGS_LENGTH);
            },
            buf -> new Request(buf.readVarInt(), Op.byId(buf.readVarInt()), buf.readUtf(MAX_ARGS_LENGTH)));

        @Override
        public Type<Request> type() {
            return TYPE;
        }
    }

    public record Response(int requestId, Result result, String json, String message) implements CustomPacketPayload {
        public static final Type<Response> TYPE = typeOf("response");
        public static final StreamCodec<FriendlyByteBuf, Response> CODEC = CustomPacketPayload.codec(
            (payload, buf) -> {
                buf.writeVarInt(payload.requestId);
                buf.writeVarInt(payload.result.ordinal());
                buf.writeUtf(payload.json, MAX_JSON_LENGTH);
                writeText(buf, payload.message);
            },
            buf -> new Response(buf.readVarInt(), Result.byId(buf.readVarInt()), buf.readUtf(MAX_JSON_LENGTH),
                readText(buf)));

        @Override
        public Type<Response> type() {
            return TYPE;
        }
    }

    /** Call once on each side, before any connection. */
    public static void register() {
        PayloadTypeRegistry.serverboundPlay().register(Hello.TYPE, Hello.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Link.TYPE, Link.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Request.TYPE, Request.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Status.TYPE, Status.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(LinkCode.TYPE, LinkCode.CODEC);
        PayloadTypeRegistry.clientboundPlay().registerLarge(Response.TYPE, Response.CODEC, MAX_RESPONSE_BYTES);
    }

    private static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> typeOf(String name) {
        return new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath(Log.MOD_ID, name));
    }

    private static void writeText(FriendlyByteBuf buf, String text) {
        String value = text == null ? "" : text;
        buf.writeUtf(value.length() <= MAX_TEXT_LENGTH ? value : value.substring(0, MAX_TEXT_LENGTH), MAX_TEXT_LENGTH);
    }

    private static String readText(FriendlyByteBuf buf) {
        return buf.readUtf(MAX_TEXT_LENGTH);
    }
}
