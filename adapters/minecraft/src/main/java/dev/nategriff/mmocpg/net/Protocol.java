package dev.nategriff.mmocpg.net;

/** What the client mod and the server mod agree on. */
public final class Protocol {
    public static final int VERSION = 1;

    private Protocol() {}

    /** Sent as its position, so new ones go at the end. */
    public enum Op {
        UNKNOWN, VAULT_ITEMS, ELIGIBILITY, ACTIVE_SESSION, SESSION, SHOP_LIST,
        CHECKOUT_START, CLAIM, IMPORT, BUY, SELL, SELL_DIRECT, RETRY;

        /** An op this version does not know becomes {@link #UNKNOWN}, which the server refuses. */
        public static Op byId(int id) {
            return id >= 0 && id < values().length ? values()[id] : UNKNOWN;
        }

        /** Whether it changes something, so that a player runs only one at a time. */
        public boolean isAction() {
            return ordinal() >= CHECKOUT_START.ordinal();
        }
    }

    /** Sent as its position, so new ones go at the end. */
    public enum Result {
        /** Done. */
        OK,
        /** Done in part. The message says what was left out. */
        PARTIAL,
        /** Nothing changed. */
        REFUSED,
        /** No final answer yet, so it may have happened. */
        UNRESOLVED;

        public static Result byId(int id) {
            return id >= 0 && id < values().length ? values()[id] : UNRESOLVED;
        }
    }
}
