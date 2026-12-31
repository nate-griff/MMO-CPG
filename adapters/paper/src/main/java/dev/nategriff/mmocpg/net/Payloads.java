package dev.nategriff.mmocpg.net;

import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;

/**
 * The mod's messages (adapters/minecraft, net/Payloads.java), for a server without
 * Fabric. The records have the same names and parts, so that the shared server logic
 * compiles against either; the bytes are the same, so that the unchanged client mod
 * reads them. A change to one file has to be made in the other.
 */
public final class Payloads {
    public static final int MAX_ARGS_LENGTH = 16_000;
    public static final int MAX_JSON_LENGTH = 500_000;
    private static final int MAX_TEXT_LENGTH = 4_000;

    public static final String HELLO_CHANNEL = "mmocpg:hello";
    public static final String STATUS_CHANNEL = "mmocpg:status";
    public static final String LINK_CHANNEL = "mmocpg:link";
    public static final String LINK_CODE_CHANNEL = "mmocpg:link_code";
    public static final String REQUEST_CHANNEL = "mmocpg:request";
    public static final String RESPONSE_CHANNEL = "mmocpg:response";

    private Payloads() {}

    public record Hello(int protocol) {
        public static Hello decode(byte[] data) {
            return new Hello(new Wire.Reader(data).varInt());
        }
    }

    public record Status(
        int protocol, String serverName, boolean linked, String playerName, long balance, String problem
    ) {
        public byte[] encode() {
            return new Wire.Writer().varInt(protocol).text(limit(serverName)).flag(linked)
                .text(limit(playerName)).int64(balance).text(limit(problem)).bytes();
        }
    }

    public record LinkCode(String code, String dashboardUrl, long expiresAt) {
        public byte[] encode() {
            return new Wire.Writer().text(limit(code)).text(limit(dashboardUrl)).int64(expiresAt).bytes();
        }

        /** Without the code, so that it stays out of logs. */
        @Override
        public String toString() {
            return "LinkCode[dashboardUrl=" + dashboardUrl + ", expiresAt=" + expiresAt + "]";
        }
    }

    public record Request(int requestId, Op op, String argsJson) {
        public static Request decode(byte[] data) {
            Wire.Reader in = new Wire.Reader(data);
            return new Request(in.varInt(), Op.byId(in.varInt()), in.text(MAX_ARGS_LENGTH));
        }
    }

    public record Response(int requestId, Result result, String json, String message) {
        public byte[] encode() {
            return new Wire.Writer().varInt(requestId).varInt(result.ordinal()).text(json)
                .text(limit(message)).bytes();
        }
    }

    private static String limit(String text) {
        String value = text == null ? "" : text;
        return value.length() <= MAX_TEXT_LENGTH ? value : value.substring(0, MAX_TEXT_LENGTH);
    }
}
