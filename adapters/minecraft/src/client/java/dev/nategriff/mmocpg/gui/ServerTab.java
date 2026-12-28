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

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A tab for a server that does the vault work itself. It shows a list the server
 * sent, or, first of all, what became of the player's last action: every line of
 * it, and nothing else to press while it may still go through.
 */
abstract class ServerTab implements VaultTab {
    static final int ROW_X = 20;
    static final int CONTROL_Y = 42;
    static final int CONTROL_HEIGHT = 16;
    static final int COLOR_TEXT = 0xFFFFFFFF;
    static final int COLOR_MUTED = 0xFFAAAAAA;
    private static final int TEXT_TOP = 64;
    private static final int TEXT_HEIGHT = 12;
    private static final int NOTE_HEIGHT = 24;
    private static final int BOTTOM_RESERVED = 34;
    private static final int REPORT_BUTTON_WIDTH = 140;
    /** Longest single line that is shown beside the list instead of before it. */
    private static final int BRIEF_LENGTH = 90;

    static final String LOADING = "Asking the server...";
    static final String WORKING = "The server is working on it. Many stacks take a while. You can close this screen.";
    static final String LINK_FIRST = "Link your vault to this server first, on the Link tab.";

    private static final Gson GSON = new Gson();

    final ServerGateway gateway;
    VaultScreen screen;
    private int generation;
    /** Shown in place of the rows, already wrapped, or null while there are rows. */
    private List<String> text = List.of();
    private final List<AbstractWidget> rowWidgets = new ArrayList<>();
    private int textScroll;
    /** Kept when the tab is built again. */
    private int rowScroll;

    ServerTab(ServerGateway gateway) {
        this.gateway = gateway;
    }

    /** Asks for what the tab lists and ends in {@link #showRows} or {@link #showText}. */
    abstract void load();

    abstract int rowCount();

    /** Adds the widgets of one row with {@link #addToRow}. */
    abstract void buildRow(int index, int y);

    void drawRow(GuiGraphicsExtractor graphics, int index, int y) {}

    int rowTop() {
        return TEXT_TOP;
    }

    int rowHeight() {
        return 20;
    }

    /** Drawn under the rows. */
    String note() {
        return "";
    }

    @Override
    public void discard() {
        ++generation;
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        ++generation;
        rowWidgets.clear();
        if (gateway.outOfDate()) {
            showText(ServerGateway.UPDATE_THE_MOD);
        } else if (gateway.acting() != null) {
            showText(WORKING);
        } else if (!gateway.report().isEmpty() && !isBrief(gateway)) {
            showText(gateway.report());
            screen.addRenderableWidget(gateway.unresolved()
                ? control("Check again", ROW_X, REPORT_BUTTON_WIDTH, b -> gateway.checkAgain())
                : control("Continue", ROW_X, REPORT_BUTTON_WIDTH, b -> gateway.dismissReport()));
        } else if (gateway.status() != null && !gateway.status().linked()) {
            showText(gateway.status().problem().isEmpty() ? LINK_FIRST : gateway.status().problem());
        } else {
            showText(LOADING);
            load();
        }
    }

    /** Whether the last action's outcome fits under the list. One that is open never does. */
    static boolean isBrief(ServerGateway gateway) {
        return !gateway.unresolved() && gateway.report().size() == 1
            && gateway.report().get(0).length() <= BRIEF_LENGTH;
    }

    static Button control(String label, int x, int width, Button.OnPress onPress) {
        return Button.builder(Component.literal(label), onPress).bounds(x, CONTROL_Y, width, CONTROL_HEIGHT).build();
    }

    /** Asks for something to show. {@code then} runs only while the tab still waits for it. */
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

    static String refusal(Payloads.Response response) {
        // A read changes nothing, so there is nothing to check first.
        return response.requestId() == 0 && response.result() == Result.UNRESOLVED
            ? "The server has not answered. Open this tab again to retry." : response.message();
    }

    /** The vault's answer, or null after saying that it made no sense. */
    <T> T read(String json, Type type) {
        try {
            T value = GSON.fromJson(json, type);
            if (value != null) {
                return value;
            }
        } catch (JsonParseException e) {
            // Falls through.
        }
        showText("The server sent something this mod cannot read.");
        return null;
    }

    void showText(String line) {
        showText(List.of(line));
    }

    private void showText(List<String> lines) {
        List<String> wrapped = new ArrayList<>();
        for (String line : lines) {
            for (FormattedText part : screen.font().getSplitter().splitLines(line, textWidth(), Style.EMPTY)) {
                wrapped.add(part.getString());
            }
        }
        text = wrapped;
        textScroll = 0;
    }

    void showRows() {
        text = null;
        rowScroll = ScrollWindow.clamp(rowScroll, rowCount(), visible());
        rebuildRows();
    }

    void rebuildRows() {
        rowWidgets.forEach(screen::removeWidget);
        rowWidgets.clear();
        for (int i = 0; i < visible(); i++) {
            buildRow(rowScroll + i, rowTop() + i * rowHeight());
        }
    }

    void addToRow(AbstractWidget widget) {
        rowWidgets.add(widget);
        screen.addRenderableWidget(widget);
    }

    int textWidth() {
        return ScrollWindow.left(screen.width) - ROW_X - 4;
    }

    private int total() {
        return text != null ? text.size() : rowCount();
    }

    private int visible() {
        int room = screen.height - BOTTOM_RESERVED - (text != null ? TEXT_TOP : rowTop() + NOTE_HEIGHT);
        return Math.min(total(), Math.max(1, room / (text != null ? TEXT_HEIGHT : rowHeight())));
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (screen == null || scrollY == 0) {
            return false;
        }
        int offset = text != null ? textScroll : rowScroll;
        int target = ScrollWindow.clamp(offset + (scrollY > 0 ? -1 : 1), total(), visible());
        if (target == offset) {
            return false;
        }
        if (text != null) {
            textScroll = target;
        } else {
            rowScroll = target;
            rebuildRows();
        }
        return true;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        if (screen == null) {
            return;
        }
        int visible = visible();
        if (text != null) {
            for (int i = 0; i < visible; i++) {
                graphics.text(screen.font(), Component.literal(text.get(textScroll + i)), ROW_X, TEXT_TOP + i * TEXT_HEIGHT,
                    COLOR_TEXT);
            }
            ScrollWindow.draw(graphics, screen.width, TEXT_TOP, visible * TEXT_HEIGHT, textScroll, visible, total());
            return;
        }
        for (int i = 0; i < visible; i++) {
            drawRow(graphics, rowScroll + i, rowTop() + i * rowHeight());
        }
        ScrollWindow.draw(graphics, screen.width, rowTop(), visible * rowHeight(), rowScroll, visible, total());
        boolean outcome = isBrief(gateway);
        String note = outcome ? gateway.report().get(0) : note();
        if (!note.isEmpty()) {
            graphics.textWithWordWrap(screen.font(), Component.literal(note), ROW_X,
                screen.height - BOTTOM_RESERVED - NOTE_HEIGHT + 4, textWidth(), outcome ? COLOR_TEXT : COLOR_MUTED);
        }
    }
}
