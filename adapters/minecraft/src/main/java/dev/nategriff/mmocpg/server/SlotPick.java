package dev.nategriff.mmocpg.server;

/** A slot a player chose, and what their client saw in it. The server checks it against its own inventory. */
public record SlotPick(int slot, String nativeItemId, int count) {}
