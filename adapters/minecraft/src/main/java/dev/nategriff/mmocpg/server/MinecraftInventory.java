package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.StackRules;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.level.GameType;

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
 * The inventory of one {@link ServerPlayer}. A respawn or a new connection makes
 * another one, and from then on this port only reaches the entries.
 */
public class MinecraftInventory implements InventoryPort {
    private final MinecraftServer server;
    private final ServerPlayer player;
    /** What {@link #remove} took in this tick, exactly as it was. */
    private final Map<Integer, ItemStack> removed = new HashMap<>();

    public MinecraftInventory(ServerPlayer player) {
        this.server = player.level().getServer();
        this.player = player;
    }

    /** The player now in the world under this id, or null. */
    protected ServerPlayer current() {
        ServerPlayer now = server.getPlayerList().getPlayer(player.getUUID());
        return now == null || now.hasDisconnected() || !server.isRunning() ? null : now;
    }

    @Override
    public UUID subject() {
        return player.getUUID();
    }

    @Override
    public <T> T inTick(Supplier<T> work) {
        if (server.isSameThread()) {
            return work.get();
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        server.execute(() -> {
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
        GameType mode = player.gameMode();
        return isPresent() && player.isAlive() && (mode == GameType.SURVIVAL || mode == GameType.ADVENTURE);
    }

    @Override
    public Optional<StackView> stackAt(int slot) {
        Inventory inventory = player.getInventory();
        if (slot < 0 || slot >= inventory.getContainerSize()) {
            return Optional.empty();
        }
        ItemStack stack = inventory.getItem(slot);
        if (stack.isEmpty()) {
            return Optional.empty();
        }
        // First, because a stack with data the vault cannot keep may not be describable.
        boolean dataKept = StackRules.dataNotKept(stack) == null;
        var item = StackRules.toImportItem(stack);
        return Optional.of(new StackView(slot, item.nativeItemId(), stack.getCount(), dataKept,
            StackRules.isWornSlot(slot), item));
    }

    @Override
    public void remove(int slot) {
        Inventory inventory = player.getInventory();
        removed.put(slot, inventory.getItem(slot).copy());
        inventory.setItem(slot, ItemStack.EMPTY);
        inventory.setChanged();
    }

    @Override
    public void restore(StackView taken) {
        ItemStack stack = removed.remove(taken.slot());
        if (stack != null) {
            player.getInventory().setItem(taken.slot(), stack);
            player.getInventory().setChanged();
        }
    }

    @Override
    public long give(VaultApiClient.SessionItem item) {
        Registry<Enchantment> enchantments = player.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        long quantity = item.item().quantity();
        return GivePlanner.build(item, enchantments)
            .map(one -> GivePlanner.insert(player.getInventory(), one, quantity))
            .orElse(quantity);
    }

    @Override
    public boolean save(String key) {
        return PlayerData.save(player, key);
    }

    @Override
    public List<PendingEntry> pending() {
        return PlayerData.journal(player);
    }

    @Override
    public void putPending(PendingEntry entry) {
        List<PendingEntry> entries = new ArrayList<>(PlayerData.journal(player));
        entries.add(entry);
        PlayerData.setJournal(player, entries);
    }

    @Override
    public void dropPending(String key) {
        // An answer can arrive after a respawn, which carried the entry over. For a
        // player who left, the entry stays in their file: it is sent again when they
        // join, and the vault repeats its answer.
        ServerPlayer now = current();
        if (now == null) {
            return;
        }
        List<PendingEntry> entries = new ArrayList<>(PlayerData.journal(now));
        if (entries.removeIf(entry -> entry.key().equals(key))) {
            PlayerData.setJournal(now, entries);
        }
    }
}
