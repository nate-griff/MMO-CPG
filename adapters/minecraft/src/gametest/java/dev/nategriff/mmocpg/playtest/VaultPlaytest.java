package dev.nategriff.mmocpg.playtest;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Plays the vault mod the way a tester would: real client, real keys and mouse
 * clicks, a real vault behind scripts/playtest/harness.py. Screenshots and
 * playtest-report.txt in the run directory are the evidence.
 */
@SuppressWarnings("UnstableApiUsage")
public class VaultPlaytest implements FabricClientGameTest {
    private static final String BASE = "http://localhost:8080";
    private static final int KEY_V = 86;
    private static final int KEY_ESCAPE = 256;
    private static final int MOUSE_LEFT = 0;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    /** Echoed as it grows, so a run that hangs still shows how far it got. */
    private final List<String> report = new ArrayList<>() {
        @Override
        public boolean add(String line) {
            System.out.println("PLAYTEST " + line);
            return super.add(line);
        }
    };
    private boolean failed;
    private volatile long lastProgress = System.nanoTime();
    private volatile boolean finished;
    private ClientGameTestContext context;

    @Override
    public void runTest(ClientGameTestContext context) {
        this.context = context;
        startWatchdog();
        harness("seed");
        try {
            try (TestSingleplayerContext world = context.worldBuilder()
                    .adjustSettings(creator -> {
                        creator.setGameMode(WorldCreationUiState.SelectedGameMode.SURVIVAL);
                        creator.setAllowCommands(true);
                    })
                    .create()) {
                Consumer<String> command = c -> world.getServer().runCommand(c);
                waitForWorld();
                scenario("link the mod to the vault", this::link);
                // Claim is only played on the server below: in singleplayer the mod blocks the
                // render thread on a world save, which deadlocks the framework's lock-step ticking.
                scenario("singleplayer: import and start a checkout", () -> roundTrip(command, "singleplayer", false));
                scenario("#118 an item the vault rejects must survive import", () -> rejectedItemSurvives(command));
                scenario("Sell inventory leaves what the shop does not buy", () -> sellInventory(command));
            }

            // A dedicated server in the same JVM: the multiplayer path, where the
            // player needs operator rights for the mod's item commands.
            try (var server = context.worldBuilder().createServer();
                 var connection = server.connect()) {
                Consumer<String> command = c -> server.runCommand(c);
                waitForWorld();
                command.accept("op @a");
                command.accept("gamemode survival @a");
                context.waitTicks(20);
                scenario("dedicated server: import, check out and claim", () -> roundTrip(command, "server", true));
                scenario("claim with almost no room takes only what fits", () -> fullInventoryClaim(command));
                scenario("a second game window holds the checkout", () -> secondWindow(command));
                // Last: it leaves the mod holding an unclosed session.
                scenario("#119 a crash right after claiming must not duplicate items", () -> crashAfterClaim(command));
            }
        } finally {
            finished = true;
            writeReport();
        }
        if (failed) {
            throw new AssertionError("Play test found problems:\n" + String.join("\n", report));
        }
    }

    // ---- scenarios ----------------------------------------------------------

    private void link() {
        openVault();
        shot("01-not-linked");
        press("Link this game to your vault");
        await("a link code", () -> widgetActive("Copy code"));
        press("Copy code");
        String code = context.computeOnClient(mc -> mc.keyboardHandler.getClipboard()).trim();
        shot("02-link-code");
        post("/api/players/me/link-device", "{\"code\":\"" + code + "\"}");
        Path token = FabricLoader.getInstance().getConfigDir().resolve("mmocpg").resolve("adapter-token.json");
        await("the mod to receive its token", () -> Files.exists(token));
        closeScreen();
        openVault();
        await("the linked tabs", () -> widget("Import") != null);
        shot("03-linked");
        closeScreen();
    }

    private void roundTrip(Consumer<String> command, String name, boolean claim) {
        harness("reset");
        stock(command,
            "minecraft:diamond 5",
            "minecraft:coal 12",
            "minecraft:iron_sword[minecraft:enchantments={\"minecraft:sharpness\":3},minecraft:damage=20] 1");

        importEverything(name);
        check("the three stacks left the inventory", count("minecraft:diamond") == 0
            && count("minecraft:coal") == 0 && count("minecraft:iron_sword") == 0);
        check("the vault stored all three", stored("minecraft:diamond", 5) && stored("minecraft:coal", 12)
            && stored("minecraft:iron_sword", 1));

        startCheckout(name);
        if (!claim) {
            check("the checkout started and offers Claim", widgetActive("Claim"));
            closeScreen();
            return;
        }
        press("Claim");
        await("all three items back in the inventory", () -> count("minecraft:diamond") == 5
            && count("minecraft:coal") == 12 && count("minecraft:iron_sword") == 1);
        await("the vault session to close", () -> vaultState().stream()
            .anyMatch(l -> l.startsWith("session=") && !l.startsWith("session=Active")));
        context.waitTicks(20);
        shot(name + "-claimed");
        check("the sword kept its damage and enchantment", context.computeOnClient(mc -> {
            ItemStack sword = find(mc, "minecraft:iron_sword");
            return sword != null && sword.getDamageValue() == 20 && sword.isEnchanted();
        }));
        closeScreen();
    }

    private void rejectedItemSurvives(Consumer<String> command) {
        harness("reset");
        // compass has no row in the vault's catalog, so the vault rejects it.
        stock(command, "minecraft:diamond 2", "minecraft:compass 4");
        importEverything("bug118");
        context.waitTicks(40);
        closeScreen();
        check("the rejected compasses are still in the inventory (found " + count("minecraft:compass") + " of 4)",
            count("minecraft:compass") == 4);
    }

    private void sellInventory(Consumer<String> command) {
        harness("reset");
        // The shop buys diamonds and has no listing for compasses.
        stock(command, "minecraft:diamond 3", "minecraft:compass 4");
        long before = wallet();
        openVault();
        press("Shop");
        settle(4); // listings load in the background
        shot("shop-before");
        press("Sell inventory");
        await("the diamonds to be sold", () -> count("minecraft:diamond") == 0 && wallet() > before);
        settle(3);
        shot("shop-after");
        closeScreen();
        check("the compasses the shop does not buy are still there (found " + count("minecraft:compass") + " of 4)",
            count("minecraft:compass") == 4);
    }

    private void fullInventoryClaim(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 5", "minecraft:coal 12", "minecraft:iron_sword 1");
        importEverything("full");
        startCheckout("full");
        // 35 of the 36 slots, leaving room for exactly one of the three.
        command.accept("give @a minecraft:cobblestone 2240");
        await("the inventory to fill", () -> count("minecraft:cobblestone") == 2240);
        press("Claim");
        await("the vault session to close", () -> vaultState().stream()
            .anyMatch(l -> l.startsWith("session=") && !l.startsWith("session=Active")));
        settle(3);
        shot("full-claimed");
        closeScreen();
        int arrived = (count("minecraft:diamond") == 5 ? 1 : 0) + (count("minecraft:coal") == 12 ? 1 : 0)
            + (count("minecraft:iron_sword") == 1 ? 1 : 0);
        check("exactly one of the three items arrived (" + arrived + ")", arrived == 1);
        List<String> vault = vaultState();
        check("the other two are back in the vault " + vault,
            vault.stream().filter(l -> l.startsWith("item=") && l.endsWith(",Stored")).count() == 2
                && vault.stream().noneMatch(l -> l.endsWith(",CheckedOut")));
        check("nothing was dropped on the ground", context.computeOnClient(mc -> {
            for (var entity : mc.level.entitiesForRendering()) {
                if (entity instanceof ItemEntity) {
                    return false;
                }
            }
            return true;
        }));
        command.accept("clear @a");
    }

    private void secondWindow(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        importEverything("window");
        startCheckout("window");
        String session = vaultState().stream().filter(l -> l.startsWith("session=Active"))
            .findFirst().orElseThrow().split(",")[2];
        post("/api/sessions/" + session + "/claim", "{\"claimId\":\"other-window\"}");
        press("Claim");
        settle(5);
        shot("window-refused");
        check("this window was given nothing", count("minecraft:diamond") == 0);
        check("the session stays with the other window",
            vaultState().stream().anyMatch(l -> l.startsWith("session=Active"))
                && vaultState().contains("item=minecraft:diamond,3,CheckedOut"));
        closeScreen();
    }

    private void crashAfterClaim(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        importEverything("bug119");
        startCheckout("bug119");
        harness("arm-crash");
        press("Claim");
        await("the diamonds to arrive and the closing call to be lost",
            () -> count("minecraft:diamond") == 3 && vaultState().contains("dead=1"));
        boolean heartbeated = vaultState().stream().anyMatch(l -> l.startsWith("session=Active,1"));
        report.add("  info: session had a heartbeat when the game 'died': " + heartbeated);
        closeScreen();
        harness("age-session");
        // The vault sweeps stale sessions once a minute.
        await("the vault to give up on the session", 150, () -> vaultState().stream()
            .noneMatch(l -> l.startsWith("session=Active")));
        List<String> after = vaultState();
        report.add("  info: vault after the sweep: " + after);
        check("the diamonds are not both in the inventory and Stored in the vault",
            after.stream().noneMatch(l -> l.startsWith("item=minecraft:diamond,3,Stored")));
    }

    // ---- shared steps -------------------------------------------------------

    private void stock(Consumer<String> command, String... stacks) {
        command.accept("clear @a");
        for (String stack : stacks) {
            command.accept("give @a " + stack);
        }
        await("the given items to arrive", () -> context.computeOnClient(mc -> {
            int filled = 0;
            for (int i = 0; i < mc.player.getInventory().getContainerSize(); i++) {
                if (!mc.player.getInventory().getItem(i).isEmpty()) {
                    filled++;
                }
            }
            return filled == stacks.length;
        }));
    }

    private void importEverything(String name) {
        openVault();
        press("Import");
        context.waitTicks(10);
        shot(name + "-import-before");
        press("Send Selected (");
        await("the import to finish", () -> widgetStartingWith("Imported — reopen tab")
            || vaultState().stream().anyMatch(l -> l.startsWith("item=")));
        context.waitTicks(60);
        shot(name + "-import-after");
    }

    private void startCheckout(String name) {
        press("Checkout");
        await("the vault list", () -> checkboxCount() > 0);
        context.waitTicks(5);
        int boxes = checkboxCount();
        for (int i = 0; i < boxes; i++) {
            int index = i;
            AbstractWidget box = context.computeOnClient(mc -> checkboxes(mc).get(index));
            if (!context.computeOnClient(mc -> ((Checkbox) box).selected())) {
                click(box);
            }
        }
        shot(name + "-checkout-ticked");
        press("Start Checkout (");
        await("the Claim button", () -> widgetActive("Claim"));
    }

    // ---- driving the client -------------------------------------------------

    private void openVault() {
        context.getInput().pressKey(KEY_V);
        await("the vault screen", () -> context.computeOnClient(mc -> {
            Screen screen = mc.gui.screen();
            return screen != null && screen.getTitle().getString().equals("MMO CPG Vault");
        }));
        context.waitTicks(5);
    }

    private void closeScreen() {
        context.getInput().pressKey(KEY_ESCAPE);
        await("the screen to close", () -> context.computeOnClient(mc -> mc.gui.screen() == null));
    }

    private void waitForWorld() {
        await("the world", 180, () -> context.computeOnClient(mc -> mc.player != null && mc.level != null
            && mc.gui.screen() == null));
        context.waitTicks(60);
    }

    private static List<AbstractWidget> widgets(Minecraft mc) {
        List<AbstractWidget> found = new ArrayList<>();
        Screen screen = mc.gui.screen();
        if (screen != null) {
            for (GuiEventListener child : screen.children()) {
                if (child instanceof AbstractWidget w) {
                    found.add(w);
                }
            }
        }
        return found;
    }

    private static List<AbstractWidget> checkboxes(Minecraft mc) {
        return widgets(mc).stream().filter(w -> w instanceof Checkbox).toList();
    }

    private int checkboxCount() {
        return context.computeOnClient(mc -> checkboxes(mc).size());
    }

    /** A label ending in "(" matches by prefix (the buttons that carry a count); anything else exactly. */
    private AbstractWidget widget(String label) {
        return context.computeOnClient(mc -> widgets(mc).stream()
            .filter(w -> {
                String text = w.getMessage().getString();
                return label.endsWith("(") ? text.startsWith(label) : text.equals(label);
            })
            .findFirst().orElse(null));
    }

    private boolean widgetStartingWith(String label) {
        return context.computeOnClient(mc -> widgets(mc).stream()
            .anyMatch(w -> w.getMessage().getString().startsWith(label)));
    }

    private boolean widgetActive(String label) {
        AbstractWidget w = widget(label);
        return w != null && w.active;
    }

    private void press(String label) {
        lastProgress = System.nanoTime();
        System.out.println("PLAYTEST   press " + label);
        await("button '" + label + "'", () -> widgetActive(label));
        click(widget(label));
        context.waitTicks(5);
    }

    private void click(AbstractWidget w) {
        double[] at = context.computeOnClient(mc -> {
            var window = mc.getWindow();
            double sx = (double) window.getScreenWidth() / window.getGuiScaledWidth();
            double sy = (double) window.getScreenHeight() / window.getGuiScaledHeight();
            // Checkboxes are clicked on their box; buttons in the middle.
            double x = w instanceof Checkbox ? w.getX() + 6 : w.getX() + w.getWidth() / 2.0;
            return new double[] {x * sx, (w.getY() + w.getHeight() / 2.0) * sy};
        });
        context.getInput().setCursorPos(at[0], at[1]);
        context.waitTicks(1);
        context.getInput().pressMouse(MOUSE_LEFT);
        context.waitTicks(2);
    }

    private void shot(String name) {
        lastProgress = System.nanoTime();
        System.out.println("PLAYTEST   screenshot " + name);
        context.takeScreenshot(name);
    }

    private static ItemStack find(Minecraft mc, String id) {
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(id)) {
                return stack;
            }
        }
        return null;
    }

    private int count(String id) {
        return context.computeOnClient(mc -> {
            Inventory inventory = mc.player.getInventory();
            int total = 0;
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                ItemStack stack = inventory.getItem(i);
                if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(id)) {
                    total += stack.getCount();
                }
            }
            return total;
        });
    }

    // ---- the vault side -----------------------------------------------------

    private long wallet() {
        return vaultState().stream().filter(l -> l.startsWith("wallet="))
            .mapToLong(l -> Long.parseLong(l.substring("wallet=".length()))).findFirst().orElseThrow();
    }

    private boolean stored(String id, int quantity) {
        return vaultState().contains("item=" + id + "," + quantity + ",Stored");
    }

    private List<String> vaultState() {
        return send(HttpRequest.newBuilder(URI.create(BASE + "/__harness/state")).GET()).lines().toList();
    }

    private void harness(String action) {
        send(HttpRequest.newBuilder(URI.create(BASE + "/__harness/" + action)).GET());
    }

    private void post(String path, String body) {
        send(HttpRequest.newBuilder(URI.create(BASE + path))
            .header("Authorization", "Bearer playtest-dashboard-token")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private String send(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = http.send(request.timeout(Duration.ofSeconds(20)).build(),
                HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 300) {
                throw new AssertionError("HTTP " + response.statusCode() + " from " + response.uri() + ": " + response.body());
            }
            return response.body();
        } catch (IOException e) {
            throw new AssertionError("vault harness unreachable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    // ---- results ------------------------------------------------------------

    private void scenario(String name, Runnable body) {
        report.add("SCENARIO " + name);
        try {
            body.run();
        } catch (Throwable t) {
            failed = true;
            report.add("  FAIL: " + t.getMessage());
            describeScreen();
            shot("failure-" + name.replaceAll("[^a-zA-Z0-9]+", "-"));
            context.runOnClient(mc -> mc.gui.setScreen(null));
            context.waitTicks(10);
        }
    }

    /** A screenshot in words, readable from the CI log. */
    private void describeScreen() {
        context.runOnClient(mc -> {
            Screen screen = mc.gui.screen();
            report.add("  screen: " + (screen == null ? "none" : screen.getTitle().getString()));
            report.add("  widgets: " + widgets(mc).stream()
                .map(w -> "[" + w.getMessage().getString() + (w.active ? "" : " (disabled)") + "]").toList());
            List<String> inventory = new ArrayList<>();
            for (int i = 0; mc.player != null && i < mc.player.getInventory().getContainerSize(); i++) {
                ItemStack stack = mc.player.getInventory().getItem(i);
                if (!stack.isEmpty()) {
                    inventory.add(BuiltInRegistries.ITEM.getKey(stack.getItem()) + " x" + stack.getCount());
                }
            }
            report.add("  inventory: " + inventory);
        });
        report.add("  vault: " + vaultState());
    }

    /**
     * A blocked render or server thread stops the test thread too, so no await can
     * time out. Fail fast from outside, printing where every game thread is stuck.
     */
    private void startWatchdog() {
        Thread watchdog = new Thread(() -> {
            while (!finished) {
                if (System.nanoTime() - lastProgress > Duration.ofSeconds(90).toNanos()) {
                    System.out.println("PLAYTEST HUNG: no progress for 90 seconds");
                    Thread.getAllStackTraces().forEach((thread, stack) -> {
                        if (thread.getName().matches("(Render|Server|Test) thread.*")) {
                            System.out.println("PLAYTEST thread " + thread.getName() + " " + thread.getState());
                            for (StackTraceElement frame : stack) {
                                System.out.println("PLAYTEST     at " + frame);
                            }
                        }
                    });
                    System.out.flush();
                    Runtime.getRuntime().halt(3);
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "playtest-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private void check(String what, boolean ok) {
        failed |= !ok;
        report.add((ok ? "  PASS: " : "  FAIL: ") + what);
    }

    /** Lets the game and the vault run for a while before looking. */
    private void settle(int seconds) {
        long until = System.nanoTime() + seconds * 1_000_000_000L;
        await("time to pass", seconds + 30, () -> System.nanoTime() >= until);
    }

    private void await(String what, BooleanSupplier condition) {
        await(what, 45, condition);
    }

    /** Waits in wall-clock time (the vault is a real server) while the game keeps ticking. */
    private void await(String what, int seconds, BooleanSupplier condition) {
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (!condition.getAsBoolean()) {
            lastProgress = System.nanoTime();
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            context.waitTicks(2);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private void writeReport() {
        try {
            Files.write(FabricLoader.getInstance().getGameDir().resolve("playtest-report.txt"), report);
        } catch (IOException e) {
            System.out.println("PLAYTEST could not write the report: " + e);
        }
    }
}
