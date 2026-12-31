package dev.nategriff.mmocpg;

import dev.nategriff.mmocpg.client.mixin.AbstractContainerScreenAccessor;
import dev.nategriff.mmocpg.gui.SlotButton;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A player without operator rights on a dedicated server: links, imports, checks
 * out, claims, buys and sells, all through the screens. Then the server is killed
 * in the middle of an import, of a claim and of a buy, and nothing may be lost or
 * doubled.
 *
 * <p>The server is the built jar in its own process, and the vault is a real one.
 * CI starts both behind scripts/servertest/harness.py and sets MMOCPG_SERVER_TEST.
 * Without that this does nothing, so that other client game tests can run alone.
 */
@SuppressWarnings("UnstableApiUsage")
public class ServerRoundTripClientTest implements FabricClientGameTest {
    private static final String HARNESS = "http://localhost:8080/__test/";
    private static final String SERVER = "localhost:25565";
    private static final int KEY_V = com.mojang.blaze3d.platform.InputConstants.KEY_V;
    private static final int KEY_ESCAPE = com.mojang.blaze3d.platform.InputConstants.KEY_ESCAPE;
    private static final int KEY_E = com.mojang.blaze3d.platform.InputConstants.KEY_E;
    private static final String DIAMOND = "minecraft:diamond";
    private static final String COAL = "minecraft:coal";
    private static final String SWORD = "minecraft:iron_sword";

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private ClientGameTestContext context;

    @Override
    public void runTest(ClientGameTestContext context) {
        if (!"true".equals(System.getenv("MMOCPG_SERVER_TEST"))) {
            System.out.println("ROUND TRIP not run: MMOCPG_SERVER_TEST is not set");
            return;
        }
        this.context = context;
        try {
            step("connect", this::connect);
            step("link", this::link);
            step("import, check out and claim", this::roundTrip);
            step("buy and sell", this::trade);
            step("every page of the screen, and the inventory button", this::pages);
            step("the server dies after giving, before the vault hears of it", this::killedBeforeReconcile);
            step("the server dies while the vault answers a claim", this::killedWhileClaiming);
            step("the server dies while the vault answers an import", this::killedWhileImporting);
            step("the server dies while the vault answers a buy", this::killedWhileBuying);
            // Only the Paper plugin draws these (ci-paper.yml).
            if ("true".equals(System.getenv("MMOCPG_CHEST_TEST"))) {
                step("the chest screens a player without the mod gets", this::chestScreens);
            }
            check(vault().contains("bearer=0"), "the client made vault calls of its own");
            check(!Files.exists(FabricLoader.getInstance().getConfigDir().resolve("mmocpg").resolve("adapter-token.json")),
                "the client got a token of its own");
            System.out.println("ROUND TRIP complete");
        } finally {
            leave();
        }
    }

    // ---- Steps ----

    private void link() {
        check(!context.computeOnClient(mc -> mc.player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)),
            "the player is an operator");
        openVault();
        press("Link this server to your vault");
        press("Copy code");
        String code = context.computeOnClient(mc -> mc.keyboardHandler.getClipboard()).trim();
        String name = context.computeOnClient(mc -> mc.player.getGameProfile().name());
        checkEquals("Test server," + name, harness("approve?" + encode(code)), "what the dashboard showed");
        await("the server to see the approval", () -> context.computeOnClient(mc -> {
            var status = ServerGateway.get().status();
            return status != null && status.linked();
        }));
        context.takeScreenshot("server-linked");
        closeScreen();
    }

    private void roundTrip() {
        stock(DIAMOND + " 5", COAL + " 12",
            SWORD + "[minecraft:enchantments={\"minecraft:sharpness\":3},minecraft:damage=20] 1");
        importEverything();
        checkEquals(List.of("item=minecraft:coal,12,Stored,server:test-server",
            "item=minecraft:diamond,5,Stored,server:test-server",
            "item=minecraft:iron_sword,1,Stored,server:test-server"), items(), "the vault after the import");
        checkEquals(0, count(DIAMOND) + count(COAL) + count(SWORD), "stacks left after the import");

        startCheckout();
        context.takeScreenshot("server-checked-out");
        press("Claim");
        await("all three to come back", () -> count(DIAMOND) == 5 && count(COAL) == 12 && count(SWORD) == 1);
        await("the session to close", this::sessionClosed);
        check(context.computeOnClient(mc -> {
            ItemStack sword = find(mc, SWORD);
            return sword.getDamageValue() == 20 && sword.isEnchanted();
        }), "the sword lost its damage or enchantment");
        check(items().stream().noneMatch(line -> line.contains("Stored") || line.contains("Locked")),
            "something is still in the vault: " + items());
        finishReport();
        context.takeScreenshot("server-claimed");
        closeScreen();
    }

    /** Follows {@link #roundTrip}, whose items are still carried. */
    private void trade() {
        openVault();
        press("Shop");
        long before = wallet();
        press("Buy 1");
        await("the purchase", () -> wallet() < before);
        long afterBuying = wallet();
        check(items().stream().anyMatch(line -> line.endsWith(",1,Stored,vault")), "nothing was bought: " + items());
        press("Sell 1");
        await("the sale", () -> wallet() > afterBuying);
        long afterSelling = wallet();
        press("Sell inventory (");
        await("the inventory to be sold", () -> count(DIAMOND) == 0 && count(COAL) == 0 && wallet() > afterSelling);
        finishReport();
        context.takeScreenshot("server-sold");
        checkEquals(1, count(SWORD), "enchanted swords after selling the inventory");
        closeScreen();
    }

    /** Pictures of each page for a person to look at, and the way in from the inventory. */
    private void pages() {
        stock(DIAMOND + " 40", COAL + " 64", "minecraft:wheat 12",
            SWORD + "[minecraft:enchantments={\"minecraft:sharpness\":3}] 1", "minecraft:oak_log 32");
        openVault();
        press("Import");
        context.takeScreenshot("page-import");
        closeScreen();
        importEverything();
        openVault();
        context.waitTicks(20);
        context.takeScreenshot("page-my-vault");
        press("Checkout");
        await("the vault's items", () -> context.computeOnClient(mc -> !slots(mc).isEmpty()));
        click(context.computeOnClient(mc -> slots(mc).get(0)));
        context.takeScreenshot("page-checkout");
        press("Shop");
        await("the listings", () -> context.computeOnClient(mc -> !slots(mc).isEmpty()));
        context.waitTicks(5);
        context.takeScreenshot("page-shop");
        press("Link");
        context.takeScreenshot("page-link");
        press("?");
        context.takeScreenshot("page-help");
        closeScreen();
        context.getInput().pressKey(KEY_E);
        await("the inventory", () -> context.computeOnClient(mc -> widget(mc, "Open vault") != null));
        context.waitTicks(5);
        context.takeScreenshot("page-inventory");
        press("Open vault");
        await("the vault screen", () -> context.computeOnClient(mc -> mc.gui.screen() != null
            && mc.gui.screen().getTitle().getString().equals("MMO CPG Vault")));
        closeScreen();
    }

    private void killedBeforeReconcile() {
        stock(DIAMOND + " 3");
        importEverything();
        startCheckout();
        harness("hold?reconcile");
        press("Claim");
        await("the diamonds", () -> count(DIAMOND) == 3);
        await("the report to be held", this::held);
        restartServer();
        await("the session to close", 90, this::sessionClosed);
        settle();
        checkEquals(3, count(DIAMOND), "diamonds carried");
        check(items().stream().noneMatch(line -> line.contains(",Stored,")), "they are in the vault too: " + items());
    }

    private void killedWhileClaiming() {
        stock(DIAMOND + " 3");
        importEverything();
        startCheckout();
        harness("hold?claim");
        press("Claim");
        await("the claim to be held", this::held);
        checkEquals(0, count(DIAMOND), "diamonds given before the vault answered");
        restartServer();
        await("the session to close", 90, this::sessionClosed);
        settle();
        checkEquals(0, count(DIAMOND), "diamonds carried");
        checkEquals(List.of("item=minecraft:diamond,3,Stored,server:test-server"), items(), "the vault");
    }

    private void killedWhileImporting() {
        stock(DIAMOND + " 3");
        harness("hold?import");
        openVault();
        press("Import");
        press("Send Selected (");
        await("the import to be held", this::held);
        restartServer();
        await("the server to send the import again", 90, () -> vault().contains("imports=2,1"));
        settle();
        checkEquals(0, count(DIAMOND), "diamonds carried");
        checkEquals(List.of("item=minecraft:diamond,3,Stored,server:test-server"), items(), "the vault");
    }

    /** The vault has bought, the player has not heard. The restarted server must still know. */
    private void killedWhileBuying() {
        openVault();
        press("Shop");
        long before = wallet();
        harness("hold?buy");
        press("Buy 1");
        await("the buy to be held", this::held);
        long bought = wallet();
        check(bought < before, "nothing was bought");
        restartServer();
        openVault();
        press("Shop");
        press("Buy 1");
        await("the server to remember the buy",
            () -> context.computeOnClient(mc -> ServerGateway.get().unresolved()));
        checkEquals(bought, wallet(), "the wallet after a second Buy");
        press("Check again");
        finishReport();
        settle();
        checkEquals(bought, wallet(), "the wallet after checking again");
        closeScreen();
    }

    // ---- The server ----

    private void connect() {
        context.runOnClient(mc -> ConnectScreen.startConnecting(new TitleScreen(), mc, ServerAddress.parseString(SERVER),
            new ServerData("test", SERVER, ServerData.Type.OTHER), false, null));
        await("the world", 120, () -> context.computeOnClient(mc -> mc.player != null && mc.level != null
            && mc.gui.screen() == null));
        await("the server to answer", () -> ServerGateway.active()
            && context.computeOnClient(mc -> ServerGateway.get().status() != null));
        context.waitTicks(20);
    }

    /** Kills it without a save, starts it again and joins. */
    private void restartServer() {
        harness("kill");
        await("the connection to break", () -> context.computeOnClient(mc -> mc.getConnection() == null));
        context.waitTicks(20);
        check(!ServerGateway.active(), "the client still believes in the server it lost");
        harness("start");
        connect();
    }

    private void leave() {
        context.runOnClient(mc -> {
            if (mc.getConnection() != null) {
                mc.getConnection().getConnection().disconnect(Component.literal("done"));
            }
        });
        await("the connection to end", () -> context.computeOnClient(mc -> mc.getConnection() == null));
        context.waitTicks(20);
        context.runOnClient(mc -> mc.gui.setScreen(new TitleScreen()));
        context.waitTicks(5);
    }

    private void console(String line) {
        harness("console?" + encode(line));
    }

    private void stock(String... stacks) {
        harness("empty-vault");
        console("clear @a");
        await("an empty inventory", () -> carried() == 0);
        for (String stack : stacks) {
            console("give @a " + stack);
        }
        await("the given items", () -> carried() == stacks.length);
    }

    // ---- The chest screens of the Paper plugin ----

    /** Where the chest screen's buttons are, and the hotbar below it. */
    private static final int CHEST_BACK = 45, CHEST_INFO = 49, CHEST_ACTION = 51, CHEST_HOTBAR = 81;

    private void chestScreens() {
        stock(DIAMOND + " 5", COAL + " 12");
        context.runOnClient(mc -> mc.player.connection.sendCommand("mmocpg chest"));
        awaitSlot(22, "Send items");
        context.takeScreenshot("paper-chest-home");
        chestClick(CHEST_HOTBAR, false);
        context.waitTicks(10);
        checkEquals(17, count(DIAMOND) + count(COAL), "items after a click in the inventory");

        chestClick(22, false);
        awaitSlot(CHEST_INFO, "Click items in your inventory");
        chestClick(CHEST_HOTBAR, false);
        chestClick(CHEST_HOTBAR + 1, false);
        awaitSlot(CHEST_ACTION, "Send to vault (2)");
        context.takeScreenshot("paper-chest-send");
        chestClick(CHEST_ACTION, false);
        await("the import", () -> carried() == 0 && items().size() == 2);

        chestClick(CHEST_BACK, false);
        awaitSlot(24, "My vault");
        chestClick(24, false);
        await("the vault's items", () -> slotName(0).length() > 0 && slotName(1).length() > 0
            && slotName(CHEST_INFO).startsWith("Balance"));
        chestClick(0, false);
        awaitSlot(CHEST_ACTION, "Check out (1)");
        chestClick(1, false);
        awaitSlot(CHEST_ACTION, "Check out (2)");
        context.takeScreenshot("paper-chest-vault");
        chestClick(CHEST_ACTION, false);
        awaitSlot(CHEST_ACTION, "Claim");
        context.takeScreenshot("paper-chest-claim");
        chestClick(CHEST_ACTION, false);
        await("both to come back", () -> count(DIAMOND) == 5 && count(COAL) == 12);
        await("the session to close", this::sessionClosed);
        context.waitTicks(20);

        chestClick(CHEST_BACK, false);
        awaitSlot(20, "Shop");
        chestClick(20, false);
        await("the listings", () -> slotName(CHEST_INFO).startsWith("Balance") && slotName(0).length() > 0);
        context.takeScreenshot("paper-chest-shop");
        long before = wallet();
        chestClick(0, false);
        await("the purchase", () -> wallet() < before);
        long afterBuying = wallet();
        context.waitTicks(20);
        await("the listings again", () -> slotName(CHEST_INFO).startsWith("Balance") && slotName(0).length() > 0);
        chestClick(0, true);
        await("the sale", () -> wallet() > afterBuying);
        closeScreen();
    }

    private String slotName(int slot) {
        return context.computeOnClient(mc -> {
            if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> screen)) {
                return "";
            }
            ItemStack shown = screen.getMenu().slots.get(slot).getItem();
            return shown.isEmpty() ? "" : shown.getHoverName().getString();
        });
    }

    private void awaitSlot(int slot, String name) {
        await("\"" + name + "\" in slot " + slot, () -> name.equals(slotName(slot)));
    }

    private void chestClick(int slot, boolean right) {
        double[] at = context.computeOnClient(mc -> {
            var screen = (AbstractContainerScreen<?>) mc.gui.screen();
            var panel = (AbstractContainerScreenAccessor) screen;
            var target = screen.getMenu().slots.get(slot);
            var window = mc.getWindow();
            double x = panel.mmocpg$leftPos() + target.x + 8;
            double y = panel.mmocpg$topPos() + target.y + 8;
            return new double[] {x * window.getScreenWidth() / window.getGuiScaledWidth(),
                y * window.getScreenHeight() / window.getGuiScaledHeight()};
        });
        context.getInput().setCursorPos(at[0], at[1]);
        context.waitTicks(1);
        context.getInput().pressMouse(right ? com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_RIGHT
            : com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT);
        context.waitTicks(5);
    }

    // ---- The screens ----

    private void importEverything() {
        openVault();
        press("Import");
        int stacks = carried();
        press("Send Selected (");
        await("the import", () -> carried() == 0 && items().size() == stacks);
        finishReport();
        closeScreen();
    }

    private void startCheckout() {
        openVault();
        press("Checkout");
        await("the vault's items", () -> context.computeOnClient(mc -> !slots(mc).isEmpty()));
        int boxes = context.computeOnClient(mc -> slots(mc).size());
        for (int i = 0; i < boxes; i++) {
            int index = i;
            click(context.computeOnClient(mc -> slots(mc).get(index)));
        }
        press("Start Checkout (");
        await("the checkout", () -> active("Claim"));
    }

    /** Waits for the last action to end, and leaves its outcome behind. */
    private void finishReport() {
        await("the outcome", () -> context.computeOnClient(mc -> ServerGateway.get().acting() == null
            && !ServerGateway.get().report().isEmpty()));
        check(!context.computeOnClient(mc -> ServerGateway.get().unresolved()), "the outcome is not known");
        if (context.computeOnClient(mc -> ServerGateway.get().report().size() > 1)) {
            press("Continue");
        }
    }

    private void openVault() {
        context.getInput().pressKey(KEY_V);
        await("the vault screen", () -> context.computeOnClient(mc -> mc.gui.screen() != null
            && mc.gui.screen().getTitle().getString().equals("MMO CPG Vault")));
        context.waitTicks(10);
    }

    private void closeScreen() {
        context.getInput().pressKey(KEY_ESCAPE);
        await("the screen to close", () -> context.computeOnClient(mc -> mc.gui.screen() == null));
    }

    private static List<AbstractWidget> widgets(Minecraft mc) {
        List<AbstractWidget> found = new ArrayList<>();
        Screen screen = mc.gui.screen();
        if (screen != null) {
            for (GuiEventListener child : screen.children()) {
                if (child instanceof AbstractWidget widget) {
                    found.add(widget);
                }
            }
        }
        return found;
    }

    private static List<AbstractWidget> slots(Minecraft mc) {
        return widgets(mc).stream().filter(SlotButton.class::isInstance).toList();
    }

    /** The first widget with this label. One that ends in "(" matches the buttons that carry a count. */
    private static AbstractWidget widget(Minecraft mc, String label) {
        return widgets(mc).stream().filter(widget -> {
            String text = widget.getMessage().getString();
            return label.endsWith("(") ? text.startsWith(label) : text.equals(label);
        }).findFirst().orElse(null);
    }

    private boolean active(String label) {
        return context.computeOnClient(mc -> {
            AbstractWidget widget = widget(mc, label);
            return widget != null && widget.active;
        });
    }

    private void press(String label) {
        await("button \"" + label + "\"", () -> active(label));
        click(context.computeOnClient(mc -> widget(mc, label)));
        context.waitTicks(10);
    }

    private void click(AbstractWidget widget) {
        double[] at = context.computeOnClient(mc -> {
            var window = mc.getWindow();
            double x = widget.getX() + widget.getWidth() / 2.0;
            double y = widget.getY() + widget.getHeight() / 2.0;
            return new double[] {x * window.getScreenWidth() / window.getGuiScaledWidth(),
                y * window.getScreenHeight() / window.getGuiScaledHeight()};
        });
        context.getInput().setCursorPos(at[0], at[1]);
        context.waitTicks(1);
        context.getInput().pressMouse(com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT);
        context.waitTicks(2);
    }

    // ---- What is where ----

    private static ItemStack find(Minecraft mc, String id) {
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            if (is(inventory.getItem(i), id)) {
                return inventory.getItem(i);
            }
        }
        return ItemStack.EMPTY;
    }

    private static boolean is(ItemStack stack, String id) {
        return !stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(id);
    }

    private int count(String id) {
        return context.computeOnClient(mc -> {
            Inventory inventory = mc.player.getInventory();
            int total = 0;
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                total += is(inventory.getItem(i), id) ? inventory.getItem(i).getCount() : 0;
            }
            return total;
        });
    }

    private int carried() {
        return context.computeOnClient(mc -> {
            Inventory inventory = mc.player.getInventory();
            int filled = 0;
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                filled += inventory.getItem(i).isEmpty() ? 0 : 1;
            }
            return filled;
        });
    }

    private List<String> vault() {
        return harness("state").lines().toList();
    }

    private List<String> items() {
        return vault().stream().filter(line -> line.startsWith("item=")).toList();
    }

    private long wallet() {
        return vault().stream().filter(line -> line.startsWith("wallet="))
            .mapToLong(line -> Long.parseLong(line.substring("wallet=".length()))).findFirst().orElseThrow();
    }

    private boolean sessionClosed() {
        List<String> sessions = vault().stream().filter(line -> line.startsWith("session=")).toList();
        return !sessions.isEmpty() && !sessions.contains("session=Active");
    }

    private boolean held() {
        return vault().stream().noneMatch("held=0"::equals);
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String harness(String action) {
        try {
            HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create(HARNESS + action))
                .timeout(Duration.ofMinutes(4)).build(), HttpResponse.BodyHandlers.ofString());
            if (answer.statusCode() != 200) {
                throw new AssertionError(action + ": " + answer.body());
            }
            return answer.body();
        } catch (IOException e) {
            throw new AssertionError("this test needs scripts/servertest/harness.py; see ci-minecraft.yml", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    // ---- Waiting and checking ----

    private void step(String name, Runnable body) {
        System.out.println("ROUND TRIP " + name);
        try {
            body.run();
            System.out.println("ROUND TRIP   passed");
        } catch (Throwable t) {
            System.out.println("ROUND TRIP   FAILED: " + t.getMessage());
            describe();
            throw t;
        }
    }

    /** What a screenshot would show, for the CI log. */
    private void describe() {
        context.takeScreenshot("server-failure");
        context.runOnClient(mc -> {
            ServerGateway gateway = ServerGateway.get();
            System.out.println("  screen: " + (mc.gui.screen() == null ? "none" : mc.gui.screen().getTitle().getString())
                + " " + widgets(mc).stream().map(w -> "[" + w.getMessage().getString() + (w.active ? "]" : ", off]")).toList());
            System.out.println("  server mode: " + ServerGateway.active() + ", status: " + gateway.status()
                + ", acting: " + gateway.acting() + ", report: " + gateway.report());
        });
        System.out.println("  vault: " + vault());
    }

    private static void check(boolean ok, String problem) {
        if (!ok) {
            throw new AssertionError(problem);
        }
    }

    private static void checkEquals(Object expected, Object found, String what) {
        check(expected.equals(found), what + ": expected " + expected + " but found " + found);
    }

    /** Long enough for a second, wrong, delivery or resend to show. */
    private void settle() {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        await("some time to pass", () -> System.nanoTime() >= until);
    }

    private void await(String what, BooleanSupplier condition) {
        await(what, 45, condition);
    }

    /** Waits in real time, since the server and the vault run on their own, while the game keeps ticking. */
    private void await(String what, int seconds, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        while (!condition.getAsBoolean()) {
            check(System.nanoTime() < deadline, "timed out waiting for " + what);
            context.waitTicks(2);
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
