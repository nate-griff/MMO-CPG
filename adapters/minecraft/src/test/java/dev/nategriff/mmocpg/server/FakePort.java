package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.VaultApiClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/** A player's inventory without a game. {@code events} records every change to it. */
final class FakePort implements InventoryPort {
    final UUID subject = UUID.randomUUID();
    final List<String> events;
    final Map<Integer, StackView> slots = new TreeMap<>();
    List<PendingEntry> journal = new ArrayList<>();
    boolean present = true;
    boolean canAct = true;
    boolean saves = true;
    /** How many more items fit. */
    long room = 1000;
    int gives;
    /** Runs inside the next save, before it reports. */
    Runnable duringSave = () -> { };

    FakePort(List<String> events) {
        this.events = events;
    }

    StackView put(int slot, String nativeItemId, int count) {
        return put(slot, nativeItemId, count, List.of(), true);
    }

    StackView put(
        int slot, String nativeItemId, int count, List<VaultApiClient.EnchantmentReport> enchantments, boolean dataKept
    ) {
        StackView stack = new StackView(slot, nativeItemId, count, dataKept, false,
            new VaultApiClient.ImportItem(nativeItemId, count, null, null, enchantments));
        slots.put(slot, stack);
        return stack;
    }

    @Override
    public UUID subject() {
        return subject;
    }

    @Override
    public synchronized <T> T inTick(Supplier<T> work) {
        return work.get();
    }

    @Override
    public boolean isPresent() {
        return present;
    }

    @Override
    public boolean canAct() {
        return present && canAct;
    }

    @Override
    public Optional<StackView> stackAt(int slot) {
        return Optional.ofNullable(slots.get(slot));
    }

    @Override
    public void remove(int slot) {
        events.add("remove");
        slots.remove(slot);
    }

    @Override
    public void restore(StackView taken) {
        events.add("restore");
        slots.put(taken.slot(), taken);
    }

    @Override
    public long give(VaultApiClient.SessionItem item) {
        events.add("give");
        gives++;
        long left = Math.max(0, item.item().quantity() - room);
        room -= item.item().quantity() - left;
        return left;
    }

    @Override
    public boolean save(String key) {
        events.add("save");
        duringSave.run();
        return saves && journal.stream().anyMatch(entry -> entry.key().equals(key));
    }

    @Override
    public List<PendingEntry> pending() {
        return List.copyOf(journal);
    }

    @Override
    public void putPending(PendingEntry entry) {
        events.add("record");
        journal.add(entry);
    }

    @Override
    public void dropPending(String key) {
        events.add("drop");
        journal.removeIf(entry -> entry.key().equals(key));
    }
}
