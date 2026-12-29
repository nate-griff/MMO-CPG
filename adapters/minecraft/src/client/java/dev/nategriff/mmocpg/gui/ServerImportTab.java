package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.InventoryScanner.ScannedStack;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.StackRules;
import dev.nategriff.mmocpg.net.Protocol.Op;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Names the stacks to import. The server looks at its own inventory, takes them and sends them. */
final class ServerImportTab extends ServerTab {
    private static final int SEND_X = 60 + 4 + 66 + 8;

    /** What the player decided about the item in one slot. */
    record Choice(String nativeItemId, boolean ticked) {}

    private List<ScannedStack> scanned = List.of();
    /** By slot, and kept when the tab is built again. */
    private final Map<Integer, Choice> choices = new HashMap<>();
    private final Set<Integer> chosen = new HashSet<>();
    private Button sendButton;

    ServerImportTab(ServerGateway gateway) {
        super(gateway);
    }

    @Override
    public String label() {
        return "Import";
    }

    @Override
    void load() {
        LocalPlayer player = Minecraft.getInstance().player;
        scanned = player == null ? List.of() : InventoryScanner.scanForImport(player);
        if (scanned.isEmpty()) {
            showText("Nothing in your inventory to import.");
            return;
        }
        applyChoices();
        screen.addRenderableWidget(control("Select All", 0, 60, b -> {
            choose(true);
            rebuildRows();
        }));
        screen.addRenderableWidget(control("Select None", 64, 66, b -> {
            choose(false);
            rebuildRows();
        }));
        sendButton = control("", SEND_X, 140, b -> {
            ServerGateway.Stacks picks = picks(scanned, chosen);
            // What is sent leaves. Whatever turns up in its slot later gets the default tick.
            choices.values().removeIf(Choice::ticked);
            gateway.act(Op.IMPORT, picks);
        });
        screen.addRenderableWidget(sendButton);
        refreshSendButton();
        showRows();
    }

    /** Select All goes back to the default ticks, and Select None unticks every stack. */
    private void choose(boolean all) {
        choices.clear();
        if (!all) {
            scanned.forEach(stack -> choices.put(stack.slotIndex(), new Choice(stack.item().nativeItemId(), false)));
        }
        applyChoices();
    }

    private void applyChoices() {
        chosen.clear();
        chosen.addAll(ticked(scanned, choices));
        refreshSendButton();
    }

    /** The slots to tick: the default, except where the player decided about what is still there. */
    static Set<Integer> ticked(List<ScannedStack> scanned, Map<Integer, Choice> choices) {
        Set<Integer> slots = preselected(scanned);
        for (ScannedStack stack : scanned) {
            Choice choice = choices.get(stack.slotIndex());
            if (choice == null || !choice.nativeItemId().equals(stack.item().nativeItemId())) {
                continue;
            }
            if (!choice.ticked()) {
                slots.remove(stack.slotIndex());
            } else if (stack.dataNotKept() == null) {
                slots.add(stack.slotIndex());
            }
        }
        return slots;
    }

    /** Everything the vault can keep, without what the player is wearing. */
    static Set<Integer> preselected(List<ScannedStack> scanned) {
        Set<Integer> slots = new HashSet<>();
        for (ScannedStack stack : scanned) {
            if (stack.dataNotKept() == null && !StackRules.isWornSlot(stack.slotIndex())) {
                slots.add(stack.slotIndex());
            }
        }
        return slots;
    }

    static ServerGateway.Stacks picks(List<ScannedStack> scanned, Set<Integer> slots) {
        return new ServerGateway.Stacks(scanned.stream()
            .filter(stack -> slots.contains(stack.slotIndex()))
            .map(ServerImportTab::pick)
            .toList());
    }

    static ServerGateway.Stack pick(ScannedStack stack) {
        return new ServerGateway.Stack(stack.slotIndex(), stack.item().nativeItemId(), stack.item().quantity());
    }

    private void refreshSendButton() {
        if (sendButton != null) {
            sendButton.setMessage(Component.literal("Send Selected (" + chosen.size() + ")"));
            sendButton.active = !chosen.isEmpty();
        }
    }

    @Override
    int rowCount() {
        return scanned.size();
    }

    @Override
    SlotButton slot(int index, int x, int y) {
        ScannedStack stack = scanned.get(index);
        int slot = stack.slotIndex();
        ItemStack icon = ItemIcons.carried(slot, stack.item().nativeItemId());
        SlotButton button = new SlotButton(x, y, icon.getHoverName().getString(), icon, stack.item().quantity(),
            true, chosen.contains(slot), ImportTab.details(stack), pressed -> {
                focus = index;
                choices.put(slot, new Choice(stack.item().nativeItemId(), pressed.selected()));
                if (pressed.selected()) {
                    chosen.add(slot);
                } else {
                    chosen.remove(slot);
                }
                refreshSendButton();
            });
        button.active = stack.dataNotKept() == null;
        return button;
    }

    @Override
    void drawDetail(GuiGraphicsExtractor graphics, Chest chest, int index) {
        ScannedStack stack = scanned.get(index);
        ItemStack icon = ItemIcons.carried(stack.slotIndex(), stack.item().nativeItemId());
        drawLines(graphics, screen, chest, icon, icon.getHoverName().getString(), ImportTab.details(stack));
    }
}
