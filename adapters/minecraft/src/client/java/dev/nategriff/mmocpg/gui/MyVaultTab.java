package dev.nategriff.mmocpg.gui;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Everything the vault holds for this player, a slot for each stack. Nothing
 * here moves an item: clicking a slot shows its details.
 *
 * <p>The fetch is made off the render thread, so that a slow or missing vault
 * never freezes the game. {@link #build} shows a loading message and hands the
 * call to {@link #fetchExecutor}; {@link #applyFetch} drops an answer that a
 * rebuild or a tab change has overtaken.
 */
public class MyVaultTab implements VaultTab {
    private static final String LOADING_MESSAGE = "Loading your vault...";

    private List<VaultApiClient.CanonicalItem> items = List.of();
    private String errorMessage;
    private boolean loading;
    private int buildGeneration;
    private int scrollOffset;
    private int chosen;

    private final Executor fetchExecutor;
    private final Executor renderThreadExecutor;
    private final List<SlotButton> slots = new ArrayList<>();
    private VaultScreen screen;

    public MyVaultTab() {
        this(BuildFetchExecutor.EXECUTOR, BuildFetchExecutor.RENDER_THREAD);
    }

    MyVaultTab(Executor fetchExecutor, Executor renderThreadExecutor) {
        this.fetchExecutor = fetchExecutor;
        this.renderThreadExecutor = renderThreadExecutor;
    }

    @Override
    public String label() {
        return "My Vault";
    }

    @Override
    public void discard() {
        ++buildGeneration;
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        slots.clear();
        scrollOffset = 0;
        chosen = 0;
        Chest chest = screen.chest();
        screen.addRenderableWidget(TierHelp.button(chest.innerLeft(), chest.controlsY()));
        if (ServerGateway.active()) {
            fetchItems(ServerGateway.get());
        } else {
            fetchItems(screen.client());
        }
    }

    void fetchItems(VaultApiClient client) {
        int myGeneration = ++buildGeneration;
        loading = true;
        fetchExecutor.execute(() -> {
            List<VaultApiClient.CanonicalItem> fetched = null;
            String failure = null;
            try {
                fetched = client.getMyItems();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failure = "Failed to load vault (interrupted).";
            } catch (Exception e) {
                failure = "Failed to load vault: " + e.getMessage();
            }
            List<VaultApiClient.CanonicalItem> finalFetched = fetched;
            String finalFailure = failure;
            renderThreadExecutor.execute(() -> applyFetch(myGeneration, finalFetched, finalFailure));
        });
    }

    /** The same list from a server that does the vault work. Its answers come on the render thread. */
    void fetchItems(ServerGateway server) {
        int myGeneration = ++buildGeneration;
        loading = true;
        server.send(Op.VAULT_ITEMS, new ServerGateway.Nothing()).thenAccept(response -> {
            if (response.result() != Result.OK) {
                applyFetch(myGeneration, null, ServerTab.refusal(response));
                return;
            }
            try {
                List<VaultApiClient.CanonicalItem> fetched =
                    new Gson().fromJson(response.json(), ServerCheckoutTab.ITEMS);
                applyFetch(myGeneration, fetched == null ? List.of() : fetched, null);
            } catch (JsonParseException e) {
                applyFetch(myGeneration, null, "The server sent something this mod cannot read.");
            }
        });
    }

    private void applyFetch(int myGeneration, List<VaultApiClient.CanonicalItem> fetched, String failure) {
        if (myGeneration != buildGeneration) {
            return;
        }
        loading = false;
        if (failure != null) {
            items = List.of();
            errorMessage = failure;
        } else {
            items = fetched;
            errorMessage = null;
        }
        if (screen != null) {
            buildSlots(screen);
        }
    }

    private void buildSlots(VaultScreen screen) {
        slots.forEach(screen::removeWidget);
        slots.clear();
        Chest chest = screen.chest();
        scrollOffset = Chest.clampOffset(scrollOffset, items.size(), chest.cells(), Chest.COLUMNS);
        for (int cell = 0; cell < Chest.shown(scrollOffset, items.size(), chest.cells()); cell++) {
            int index = scrollOffset + cell;
            VaultApiClient.CanonicalItem item = items.get(index);
            SlotButton slot = new SlotButton(chest.cellX(cell), chest.cellY(cell), ItemDisplay.name(item),
                ItemIcons.of(item.nativeItemId(), item.tags()), item.quantity(), false, index == chosen,
                details(item), pressed -> choose(pressed, index));
            slots.add(slot);
            screen.addRenderableWidget(slot);
        }
    }

    private void choose(SlotButton pressed, int index) {
        chosen = index;
        slots.forEach(slot -> slot.setSelected(slot == pressed));
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (screen == null || scrollY == 0) {
            return false;
        }
        int target = Chest.clampOffset(scrollOffset + (scrollY > 0 ? -Chest.COLUMNS : Chest.COLUMNS),
            items.size(), screen.chest().cells(), Chest.COLUMNS);
        if (target == scrollOffset) {
            return false;
        }
        scrollOffset = target;
        buildSlots(screen);
        return true;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        Chest chest = currentScreen.chest();
        chest.drawEmptySlots(graphics, slots.size());
        chest.drawScrollbar(graphics, scrollOffset, chest.cells(), items.size(), Chest.COLUMNS);
        if (chosen < items.size() && !loading) {
            VaultApiClient.CanonicalItem item = items.get(chosen);
            ItemStack icon = ItemIcons.of(item.nativeItemId(), item.tags());
            int y = chest.drawDetail(graphics, currentScreen.font(), icon, ItemDisplay.name(item));
            for (String line : details(item)) {
                Chest.drawText(graphics, currentScreen.font(), line, chest.detailX() + 4, y, Chest.TEXT);
                y += Chest.LINE;
            }
        } else {
            chest.drawDetail(graphics, currentScreen.font(), null, "");
        }
        String message = loading ? LOADING_MESSAGE
            : errorMessage != null ? errorMessage
            : items.isEmpty() ? "Your vault is empty." : null;
        if (message != null) {
            chest.drawStatus(graphics, currentScreen.font(),
                List.of(new Chest.Status(message, errorMessage != null ? Chest.ERROR : Chest.MUTED)));
        }
    }

    static List<String> details(VaultApiClient.CanonicalItem item) {
        return List.of("Tier " + item.tier(), "Quantity " + item.quantity(), String.valueOf(item.vaultState()));
    }

    boolean loading() {
        return loading;
    }

    List<VaultApiClient.CanonicalItem> items() {
        return items;
    }

    String errorMessage() {
        return errorMessage;
    }
}
