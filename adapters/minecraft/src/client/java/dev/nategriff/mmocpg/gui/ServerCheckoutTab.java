package dev.nategriff.mmocpg.gui;

import com.google.gson.reflect.TypeToken;
import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.net.Protocol.Op;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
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
        startButton = control("", ROW_X, BUTTON_WIDTH,
            b -> gateway.act(Op.CHECKOUT_START, new ServerGateway.Items(List.copyOf(chosen))));
        screen.addRenderableWidget(startButton);
        screen.addRenderableWidget(TierHelp.button(ROW_X + BUTTON_WIDTH + 8, CONTROL_Y));
        refreshStartButton();
        showRows();
    }

    private void showSession(VaultApiClient.SessionResponse session) {
        checkedOut = session.items() == null ? List.of()
            : session.items().stream().filter(Objects::nonNull).filter(item -> item.item() != null).toList();
        screen.addRenderableWidget(control("Claim", ROW_X, BUTTON_WIDTH,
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
    void buildRow(int index, int y) {
        if (checkedOut != null) {
            return;
        }
        CheckoutTab.CheckoutRow row = rows.get(index);
        String id = row.item().id();
        Checkbox box = Checkbox.builder(CheckoutTab.rowLabelComponent(row, screen.font().getSplitter(),
                CheckoutTab.labelMaxWidth(screen.width, screen.font())), screen.font())
            .pos(ROW_X, y)
            .maxWidth(CheckoutTab.rowMaxWidth(screen.width))
            .selected(chosen.contains(id))
            .onValueChange((checkbox, selected) -> {
                if (selected) {
                    chosen.add(id);
                } else {
                    chosen.remove(id);
                }
                refreshStartButton();
            })
            .build();
        box.active = row.eligible();
        addToRow(box);
    }

    @Override
    void drawRow(GuiGraphicsExtractor graphics, int index, int y) {
        if (checkedOut != null) {
            VaultApiClient.CanonicalItem item = checkedOut.get(index).item();
            graphics.text(screen.font(), Component.literal(RowText.truncate(screen.font().getSplitter(),
                ItemDisplay.name(item) + " x" + item.quantity(), textWidth())), ROW_X, y + 4, COLOR_TEXT);
        }
    }

    @Override
    String note() {
        return checkedOut == null ? ""
            : "Make room first. Claiming closes this checkout, and what does not fit goes back to your vault. "
                + "It cannot be cancelled here. Unclaimed, it goes back after about an hour.";
    }
}
