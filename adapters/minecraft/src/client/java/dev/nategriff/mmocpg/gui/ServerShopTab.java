package dev.nategriff.mmocpg.gui;

import com.google.gson.reflect.TypeToken;
import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.InventoryScanner.ScannedStack;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.StackRules;
import dev.nategriff.mmocpg.VaultApiClient.ShopListing;
import dev.nategriff.mmocpg.net.Protocol.Op;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Trades with the vault's shop through the server. What is sold straight from the
 * inventory goes in whole stacks, so those buttons show how many that is.
 */
final class ServerShopTab extends ServerTab {
    private static final long[] QUANTITIES = {1, 16, 64};
    private static final int SOURCE_Y = CONTROL_Y + CONTROL_HEIGHT + 2;
    private static final Type LISTINGS = new TypeToken<List<ShopListing>>() { }.getType();

    private List<ShopListing> listings = List.of();
    private List<ScannedStack> sellable = List.of();
    private long quantity = QUANTITIES[0];
    private boolean fromInventory;
    /** Set for a rebuild that only changes the buttons, which needs nothing new from the server. */
    private boolean sameListings;

    ServerShopTab(ServerGateway gateway) {
        super(gateway);
    }

    @Override
    public String label() {
        return "Shop";
    }

    @Override
    int rowTop() {
        return 82;
    }

    @Override
    int rowHeight() {
        return 22;
    }

    @Override
    void load() {
        if (sameListings) {
            sameListings = false;
            addControls();
            showRows();
            return;
        }
        ask(Op.SHOP_LIST, new ServerGateway.Nothing(), json -> {
            List<ShopListing> found = read(json, LISTINGS);
            if (found == null) {
                return;
            }
            listings = found.stream().filter(Objects::nonNull).filter(listing -> listing.subcategory() != null).toList();
            if (listings.isEmpty()) {
                showText("The shop has no listings.");
                return;
            }
            LocalPlayer player = Minecraft.getInstance().player;
            sellable = player == null ? List.of() : sellable(InventoryScanner.scanForImport(player), listings);
            addControls();
            showRows();
        });
    }

    /** The stacks the shop buys. Worn and enchanted ones and any with data of their own stay with the player. */
    static List<ScannedStack> sellable(List<ScannedStack> scanned, List<ShopListing> listings) {
        Set<String> bought = listings.stream()
            .filter(listing -> listing.sellPrice() > 0 && listing.nativeItemId() != null)
            .map(ShopListing::nativeItemId)
            .collect(Collectors.toSet());
        return scanned.stream()
            .filter(stack -> bought.contains(stack.item().nativeItemId()) && stack.dataNotKept() == null
                && !StackRules.isWornSlot(stack.slotIndex()) && !InventoryScanner.isEnchanted(stack))
            .toList();
    }

    private void addControls() {
        for (int i = 0; i < QUANTITIES.length; i++) {
            long option = QUANTITIES[i];
            Button button = control("x" + option, ROW_X + i * 44, 40, b -> {
                quantity = option;
                sameListings = true;
                screen.rebuild();
            });
            button.active = option != quantity;
            screen.addRenderableWidget(button);
        }
        Button all = control("Sell inventory (" + sellable.size() + ")", ROW_X + 3 * 44 + 4, 140,
            b -> gateway.act(Op.SELL_DIRECT, stacks(sellable)));
        all.active = !sellable.isEmpty();
        screen.addRenderableWidget(all);
        addSource("Vault", ROW_X, false);
        addSource("Inventory", ROW_X + 94, true);
    }

    private void addSource(String label, int x, boolean inventory) {
        Button button = Button.builder(Component.literal(label), b -> {
            fromInventory = inventory;
            sameListings = true;
            screen.rebuild();
        }).bounds(x, SOURCE_Y, 90, CONTROL_HEIGHT).build();
        button.active = inventory != fromInventory;
        screen.addRenderableWidget(button);
    }

    private static ServerGateway.Stacks stacks(List<ScannedStack> stacks) {
        return new ServerGateway.Stacks(stacks.stream().map(ServerImportTab::pick).toList());
    }

    /** The one stack a row sells from the inventory, or null if there is none. */
    private ScannedStack stackFor(ShopListing listing) {
        return sellable.stream().filter(stack -> stack.item().nativeItemId().equals(listing.nativeItemId()))
            .findFirst().orElse(null);
    }

    private long sellQuantity(ShopListing listing) {
        ScannedStack stack = fromInventory ? stackFor(listing) : null;
        return stack == null ? quantity : stack.item().quantity();
    }

    @Override
    int rowCount() {
        return listings.size();
    }

    @Override
    void buildRow(int index, int y) {
        ShopListing listing = listings.get(index);
        ScannedStack stack = fromInventory ? stackFor(listing) : null;
        ServerGateway.Trade trade = new ServerGateway.Trade(listing.subcategory(), quantity);
        Button sell = Button.builder(Component.literal("Sell " + (fromInventory && stack == null ? "0" : sellQuantity(listing))),
            b -> {
                if (stack != null) {
                    gateway.act(Op.SELL_DIRECT, stacks(List.of(stack)));
                } else {
                    gateway.act(Op.SELL, trade);
                }
            }).bounds(ROW_X, y, 60, 18).build();
        sell.active = listing.sellPrice() > 0 && (!fromInventory || stack != null);
        addToRow(sell);
        addToRow(Button.builder(Component.literal("Buy " + quantity), b -> gateway.act(Op.BUY, trade))
            .bounds(ROW_X + 70, y, 60, 18).build());
    }

    @Override
    void drawRow(GuiGraphicsExtractor graphics, int index, int y) {
        ShopListing listing = listings.get(index);
        graphics.text(screen.font(), Component.literal(listing.subcategory()
            + " — sell " + ShopTab.totalPrice(listing.sellPrice(), sellQuantity(listing))
            + " / buy " + ShopTab.totalPrice(listing.buyPrice(), quantity)), ROW_X + 140, y + 5, COLOR_TEXT);
    }

    @Override
    String note() {
        return fromInventory ? "From your inventory, this server sells one whole stack at a time."
            : "What you buy goes to your vault. Check it out to get it here.";
    }
}
