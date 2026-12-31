package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.VaultApiClient;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

/**
 * The inventory of one {@link Player}. A new connection makes another one, and from
 * then on this port only reaches the entries.
 */
final class PaperInventory implements InventoryPort {
    private final Plugin plugin;
    private final PlayerJournal journal;
    private final Player player;
    private final Map<Integer, ItemStack> removed = new HashMap<>();

    PaperInventory(Plugin plugin, PlayerJournal journal, Player player) {
        this.plugin = plugin;
        this.journal = journal;
        this.player = player;
    }

    private Player current() {
        Player now = Bukkit.getPlayer(player.getUniqueId());
        return now == null || !now.isOnline() ? null : now;
    }

    @Override
    public UUID subject() {
        return player.getUniqueId();
    }

    @Override
    public <T> T inTick(Supplier<T> work) {
        if (Bukkit.isPrimaryThread()) {
            return work.get();
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        // Throws once the server is stopping; the work has not run then.
        Bukkit.getScheduler().runTask(plugin, () -> {
            try {
                result.complete(work.get());
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        });
        try {
            // Not interruptible, on purpose: see the interface.
            return result.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : e;
        }
    }

    @Override
    public boolean isPresent() {
        return current() == player;
    }

    @Override
    public boolean canAct() {
        GameMode mode = player.getGameMode();
        return isPresent() && !player.isDead() && (mode == GameMode.SURVIVAL || mode == GameMode.ADVENTURE);
    }

    @Override
    public Optional<StackView> stackAt(int slot) {
        PlayerInventory inventory = player.getInventory();
        if (slot < 0 || slot >= inventory.getSize()) {
            return Optional.empty();
        }
        ItemStack stack = inventory.getItem(slot);
        if (stack == null || stack.isEmpty()) {
            return Optional.empty();
        }
        var item = PaperItems.toImportItem(stack);
        return Optional.of(new StackView(slot, item.nativeItemId(), stack.getAmount(), PaperItems.dataKept(stack),
            PaperItems.isWornSlot(slot), item));
    }

    @Override
    public void remove(int slot) {
        PlayerInventory inventory = player.getInventory();
        ItemStack stack = inventory.getItem(slot);
        if (stack != null) {
            removed.put(slot, stack.clone());
            inventory.setItem(slot, null);
        }
    }

    @Override
    public void restore(StackView taken) {
        ItemStack stack = removed.remove(taken.slot());
        if (stack != null) {
            player.getInventory().setItem(taken.slot(), stack);
        }
    }

    @Override
    public long give(VaultApiClient.SessionItem item) {
        long quantity = item.item().quantity();
        return PaperItems.build(item)
            .map(one -> PaperItems.insert(player.getInventory(), one, quantity))
            .orElse(quantity);
    }

    @Override
    public boolean save(String key) {
        return journal.save(player, key);
    }

    @Override
    public List<PendingEntry> pending() {
        return journal.read(player);
    }

    @Override
    public void putPending(PendingEntry entry) {
        List<PendingEntry> entries = new ArrayList<>(journal.read(player));
        entries.add(entry);
        journal.write(player, entries);
    }

    @Override
    public void dropPending(String key) {
        // For a player who left, the entry stays in their file: it is sent again when
        // they join, and the vault repeats its answer.
        Player now = current();
        if (now == null) {
            return;
        }
        List<PendingEntry> entries = new ArrayList<>(journal.read(now));
        if (entries.removeIf(entry -> entry.key().equals(key))) {
            journal.write(now, entries);
        }
    }
}
