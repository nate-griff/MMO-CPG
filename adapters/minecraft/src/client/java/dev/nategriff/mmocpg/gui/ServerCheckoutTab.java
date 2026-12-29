package dev.nategriff.mmocpg.gui;

import com.google.gson.reflect.TypeToken;
import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.net.Protocol.Op;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Type;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Checks items out of the vault, and has the server hand them over. */
final class ServerCheckoutTab extends ServerTab {
    private static final int BUTTON_WIDTH = 170;
    static final Type ITEMS = new TypeToken<List<VaultApiClient.CanonicalItem>>() { }.getType();
    private static final Type VERDICTS = new TypeToken<List<VaultApiClient.EligibilityResult>>() { }.getType();

    private List<CheckoutTab.CheckoutRow> rows = List.of();
    private final Set<String> chosen = new LinkedHashSet<>();
    /** What an open checkout holds, or null if there is none. */
    private List<VaultApiClient.SessionItem> checkedOut;
    private Button startButton;

    ServerCheckoutTab(ServerGateway gateway) {
        super(gateway);
    }

    @Override
    public String label() {
        return "Checkout";
    }

    @Override
    void load() {
        checkedOut = null;
        rows = List.of();
        chosen.clear();
        startButton = null;
        ask(Op.ACTIVE_SESSION, new ServerGateway.Nothing(), json -> {
            if (json.isEmpty()) {
                ask(Op.VAULT_ITEMS, new ServerGateway.Nothing(), items ->
                    ask(Op.ELIGIBILITY, new ServerGateway.Nothing(), verdicts -> offer(items, verdicts)));
                return;
            }
            VaultApiClient.SessionResponse session = read(json, VaultApiClient.SessionResponse.class);
            if (session != null) {
                showSession(session);
            }
        });
    }

    private void offer(String itemsJson, String verdictsJson) {
        List<VaultApiClient.CanonicalItem> items = read(itemsJson, ITEMS);
        List<VaultApiClient.EligibilityResult> verdicts = items == null ? null : read(verdictsJson, VERDICTS);
        if (verdicts == null) {
            return;
        }
        rows = CheckoutTab.joinRows(items, verdicts);
        if (rows.isEmpty()) {
            showText("Your vault holds nothing that can be checked out.");
            return;
        }
        startButton = control("", 0, BUTTON_WIDTH,
            b -> gateway.act(Op.CHECKOUT_START, new ServerGateway.Items(List.copyOf(chosen))));
        screen.addRenderableWidget(startButton);
        screen.addRenderableWidget(TierHelp.button(screen.chest().innerLeft() + BUTTON_WIDTH + 8,
            screen.chest().controlsY()));
        refreshStartButton();
        showRows();
    }

    private void showSession(VaultApiClient.SessionResponse session) {
        checkedOut = session.items() == null ? List.of()
            : session.items().stream().filter(Objects::nonNull).filter(item -> item.item() != null).toList();
        screen.addRenderableWidget(control("Claim", 0, BUTTON_WIDTH,
            b -> gateway.act(Op.CLAIM, new ServerGateway.Session(session.id()))));
        showRows();
    }

    private void refreshStartButton() {
        startButton.setMessage(Component.literal("Start Checkout (" + chosen.size() + ")"));
        startButton.active = !chosen.isEmpty();
    }

    @Override
    int rowCount() {
        return checkedOut != null ? checkedOut.size() : rows.size();
    }

    @Override
    SlotButton slot(int index, int x, int y) {
        if (checkedOut != null) {
            VaultApiClient.SessionItem sessionItem = checkedOut.get(index);
            VaultApiClient.CanonicalItem item = sessionItem.item();
            return new SlotButton(x, y, ItemDisplay.name(item), ItemIcons.of(sessionItem.nativeItemId(), item.tags()),
                item.quantity(), false, false, List.of("Tier " + item.tier(), "Quantity " + item.quantity()),
                pressed -> focus = index);
        }
        CheckoutTab.CheckoutRow row = rows.get(index);
        VaultApiClient.CanonicalItem item = row.item();
        String id = item.id();
        SlotButton button = new SlotButton(x, y, ItemDisplay.name(item),
            ItemIcons.of(item.nativeItemId(), item.tags()), item.quantity(), true, chosen.contains(id),
            CheckoutTab.details(row), pressed -> {
                focus = index;
                if (pressed.selected()) {
                    chosen.add(id);
                } else {
                    chosen.remove(id);
                }
                refreshStartButton();
            });
        button.active = row.eligible();
        return button;
    }

    @Override
    void drawDetail(GuiGraphicsExtractor graphics, Chest chest, int index) {
        if (checkedOut != null) {
            VaultApiClient.SessionItem sessionItem = checkedOut.get(index);
            VaultApiClient.CanonicalItem item = sessionItem.item();
            drawLines(graphics, screen, chest, ItemIcons.of(sessionItem.nativeItemId(), item.tags()),
                ItemDisplay.name(item), List.of("Tier " + item.tier(), "Quantity " + item.quantity()));
            return;
        }
        CheckoutTab.CheckoutRow row = rows.get(index);
        VaultApiClient.CanonicalItem item = row.item();
        drawLines(graphics, screen, chest, ItemIcons.of(item.nativeItemId(), item.tags()), ItemDisplay.name(item),
            CheckoutTab.details(row));
    }

    @Override
    String note() {
        return checkedOut == null ? ""
            : "Make room first. Claiming closes this checkout, and what does not fit goes back to your vault. "
                + "It cannot be cancelled here. Unclaimed, it goes back after about an hour.";
    }
}
