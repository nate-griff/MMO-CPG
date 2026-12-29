package dev.nategriff.mmocpg.gui;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A tab for a server that does the vault work itself. It shows a grid of what the
 * server sent, or, first of all, what became of the player's last action: every
 * line of it, and nothing else to press while it may still go through.
 */
abstract class ServerTab implements VaultTab {
    private static final int TEXT_HEIGHT = 12;
    private static final int REPORT_BUTTON_WIDTH = 140;
    /** Longest single line that is shown under the grid instead of before it. */
    private static final int BRIEF_LENGTH = 90;

    static final String LOADING = "Asking the server...";
    static final String WORKING = "The server is working on it. Many stacks take a while. You can close this screen.";
    static final String LINK_FIRST = "Link your vault to this server first, on the Link tab.";

    private static final Gson GSON = new Gson();

    final ServerGateway gateway;
    VaultScreen screen;
    private int generation;
    /** Shown in place of the grid, already wrapped, or null while there is a grid. */
    private List<String> text = List.of();
    private final List<AbstractWidget> rowWidgets = new ArrayList<>();
    private final List<SlotButton> slots = new ArrayList<>();
    private int textScroll;
    /** Kept when the tab is built again. */
    private int rowScroll;
    /** The item whose details are shown: the last one hovered or clicked. */
    int focus;

    ServerTab(ServerGateway gateway) {
        this.gateway = gateway;
    }

    /** Asks for what the tab lists and ends in {@link #showRows} or {@link #showText}. */
    abstract void load();

    abstract int rowCount();

    /** The slot for one item of the list, placed at {@code x, y}. */
    abstract SlotButton slot(int index, int x, int y);

    /** What the box beside the grid says about one item. */
    abstract void drawDetail(GuiGraphicsExtractor graphics, Chest chest, int index);

    /** Adds the widgets that go with the chosen item, with {@link #addToRow}. */
    void addDetailWidgets(Chest chest) {}

    /** Whether hovering over a slot shows its details, or only clicking it does. */
    boolean followsHover() {
        return true;
    }

    /** A line under the grid. */
    String note() {
        return "";
    }

    /** Leaves what the tab is still waiting for without an effect on the screen. */
    @Override
    public void discard() {
        ++generation;
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        ++generation;
        rowWidgets.clear();
        slots.clear();
        if (gateway.outOfDate()) {
            showText(ServerGateway.UPDATE_THE_MOD);
        } else if (gateway.acting() != null) {
            showText(WORKING);
        } else if (!gateway.report().isEmpty() && !isBrief(gateway)) {
            showText(gateway.report());
            screen.addRenderableWidget(gateway.unresolved()
                ? control("Check again", 0, REPORT_BUTTON_WIDTH, b -> gateway.checkAgain())
                : control("Continue", 0, REPORT_BUTTON_WIDTH, b -> gateway.dismissReport()));
        } else if (gateway.status() != null && !gateway.status().linked()) {
            showText(gateway.status().problem().isEmpty() ? LINK_FIRST : gateway.status().problem());
        } else {
            showText(LOADING);
            load();
        }
    }

    /** A short outcome, such as a trade's, is shown under the grid and does not take its place. */
    static boolean isBrief(ServerGateway gateway) {
        return !gateway.unresolved() && gateway.report().size() == 1
            && gateway.report().get(0).length() <= BRIEF_LENGTH;
    }

    /** A button on the line above the grid, {@code offset} from the panel's left edge. */
    Button control(String label, int offset, int width, Button.OnPress onPress) {
        Chest chest = screen.chest();
        return Button.builder(Component.literal(label), onPress)
            .bounds(chest.innerLeft() + offset, chest.controlsY(), width, Chest.BUTTON_HEIGHT)
            .build();
    }

    /** Sends a read and hands its JSON to {@code then}, unless the tab has been built again. */
    void ask(Op op, Object args, Consumer<String> then) {
        int mine = generation;
        gateway.send(op, args).thenAccept(response -> {
            if (mine != generation) {
                return;
            }
            if (response.result() == Result.OK) {
                then.accept(response.json());
            } else {
                showText(refusal(response));
            }
        });
    }

    /** Why a read did not come back with anything. */
    static String refusal(Payloads.Response response) {
        // Not the action's wording: nothing was changed, and there is nothing to check again.
        return response.requestId() == 0 && response.result() == Result.UNRESOLVED
            ? "The server has not answered. Open this tab again to retry." : response.message();
    }

    /** The answer's JSON as {@code type}, or null with that shown instead. */
    <T> T read(String json, Type type) {
        try {
            T value = GSON.fromJson(json, type);
            if (value != null) {
                return value;
            }
        } catch (JsonParseException e) {
            // Falls through: the server's side of the mod and this one disagree.
        }
        showText("The server sent something this mod cannot read.");
        return null;
    }

    void showText(String line) {
        showText(List.of(line));
    }

    private void showText(List<String> lines) {
        Chest chest = screen.chest();
        List<String> wrapped = new ArrayList<>();
        for (String line : lines) {
            for (FormattedText part : screen.font().getSplitter().splitLines(line, chest.innerWidth() - 12, Style.EMPTY)) {
                wrapped.add(part.getString());
            }
        }
        text = wrapped;
        textScroll = 0;
    }

    void showRows() {
        text = null;
        rebuildRows();
    }

    /** Takes the grid's widgets off the screen and puts the current ones on. */
    void rebuildRows() {
        rowWidgets.forEach(screen::removeWidget);
        rowWidgets.clear();
        slots.clear();
        Chest chest = screen.chest();
        rowScroll = Chest.clampOffset(rowScroll, rowCount(), chest.cells(), Chest.COLUMNS);
        focus = Math.max(0, Math.min(focus, rowCount() - 1));
        for (int cell = 0; cell < Chest.shown(rowScroll, rowCount(), chest.cells()); cell++) {
            SlotButton slot = slot(rowScroll + cell, chest.cellX(cell), chest.cellY(cell));
            slots.add(slot);
            addToRow(slot);
        }
        addDetailWidgets(chest);
    }

    void addToRow(AbstractWidget widget) {
        rowWidgets.add(widget);
        screen.addRenderableWidget(widget);
    }

    private int textLines() {
        Chest chest = screen.chest();
        return Math.min(text.size(), Math.max(1, (chest.bottomRowY() - 4 - chest.gridY()) / TEXT_HEIGHT));
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (screen == null || scrollY == 0) {
            return false;
        }
        int step = scrollY > 0 ? -1 : 1;
        if (text != null) {
            int target = ScrollWindow.clamp(textScroll + step, text.size(), textLines());
            if (target == textScroll) {
                return false;
            }
            textScroll = target;
            return true;
        }
        int target = Chest.clampOffset(rowScroll + step * Chest.COLUMNS, rowCount(), screen.chest().cells(),
            Chest.COLUMNS);
        if (target == rowScroll) {
            return false;
        }
        rowScroll = target;
        rebuildRows();
        return true;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        if (screen == null) {
            return;
        }
        Chest chest = screen.chest();
        if (text != null) {
            int lines = textLines();
            for (int i = 0; i < lines; i++) {
                Chest.drawText(graphics, screen.font(), text.get(textScroll + i), chest.innerLeft() + 2,
                    chest.gridY() + i * TEXT_HEIGHT, Chest.TEXT);
            }
            ScrollWindow.drawAt(graphics, chest.innerLeft() + chest.innerWidth() - 4, chest.gridY(),
                lines * TEXT_HEIGHT, textScroll, lines, text.size());
            return;
        }
        chest.drawEmptySlots(graphics, slots.size());
        chest.drawScrollbar(graphics, rowScroll, chest.cells(), rowCount(), Chest.COLUMNS);
        for (int i = 0; followsHover() && i < slots.size(); i++) {
            if (slots.get(i).isHovered()) {
                focus = rowScroll + i;
            }
        }
        if (focus < rowCount()) {
            drawDetail(graphics, chest, focus);
        } else {
            chest.drawDetail(graphics, screen.font(), null, "");
        }
        boolean outcome = isBrief(gateway);
        String note = outcome ? gateway.report().get(0) : note();
        chest.drawStatus(graphics, screen.font(), List.of(new Chest.Status(note, outcome ? Chest.TEXT : Chest.MUTED)));
    }

    /** The usual details box: the picture, the name and a line for each fact. */
    static void drawLines(
        GuiGraphicsExtractor graphics, VaultScreen screen, Chest chest, ItemStack icon, String name, List<String> lines
    ) {
        drawLines(graphics, screen, chest, icon, name, lines, 0);
    }

    /** The same box for a tab with that many buttons under it. */
    static void drawLines(
        GuiGraphicsExtractor graphics, VaultScreen screen, Chest chest, ItemStack icon, String name, List<String> lines,
        int buttons
    ) {
        int y = chest.drawDetail(graphics, screen.font(), icon, name, buttons);
        for (String line : lines) {
            int drawn = Chest.drawWrapped(graphics, screen.font(), line, chest.detailX() + 4, y,
                chest.detailWidth() - 8, (chest.detailBottom(buttons) - y) / Chest.LINE, Chest.TEXT);
            y += drawn * Chest.LINE;
        }
    }
}
