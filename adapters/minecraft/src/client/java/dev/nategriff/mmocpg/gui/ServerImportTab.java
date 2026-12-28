package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.InventoryScanner.ScannedStack;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.StackRules;
import dev.nategriff.mmocpg.net.Protocol.Op;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Names the stacks to import. The server looks at its own inventory, takes them and sends them. */
final class ServerImportTab extends ServerTab {
    private static final int SEND_X = ROW_X + 60 + 4 + 66 + 8;

    private List<ScannedStack> scanned = List.of();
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
        choose(true);
        screen.addRenderableWidget(control("Select All", ROW_X, 60, b -> {
            choose(true);
            rebuildRows();
        }));
        screen.addRenderableWidget(control("Select None", ROW_X + 64, 66, b -> {
            choose(false);
            rebuildRows();
        }));
        sendButton = control("", SEND_X, 140, b -> gateway.act(Op.IMPORT, picks(scanned, chosen)));
        screen.addRenderableWidget(sendButton);
        refreshSendButton();
        showRows();
    }

    private void choose(boolean all) {
        chosen.clear();
        if (all) {
            chosen.addAll(preselected(scanned));
        }
        refreshSendButton();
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
    void buildRow(int index, int y) {
        ScannedStack stack = scanned.get(index);
        int slot = stack.slotIndex();
        String label = ImportTab.rowLabel(stack) + (StackRules.isWornSlot(slot) ? " (worn)" : "");
        Checkbox box = Checkbox.builder(Component.literal(label), screen.font())
            .pos(ROW_X, y)
            .selected(chosen.contains(slot))
            .onValueChange((checkbox, selected) -> {
                if (selected) {
                    chosen.add(slot);
                } else {
                    chosen.remove(slot);
                }
                refreshSendButton();
            })
            .build();
        box.active = stack.dataNotKept() == null;
        addToRow(box);
    }
}
