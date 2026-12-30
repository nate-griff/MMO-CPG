package dev.nategriff.mmocpg;

import dev.nategriff.mmocpg.gui.SlotButton;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/**
 * The mod, unchanged, against a Paper server running adapters/paper-proof. A spike:
 * the workflow sets MMOCPG_PAPER_TEST and starts the server.
 */
@SuppressWarnings("UnstableApiUsage")
public class PaperProofClientTest implements FabricClientGameTest {
    private static final String SERVER = "localhost:25565";
    private static final int KEY_V = com.mojang.blaze3d.platform.InputConstants.KEY_V;
    private static final int KEY_ESCAPE = com.mojang.blaze3d.platform.InputConstants.KEY_ESCAPE;

    private ClientGameTestContext context;

    @Override
    public void runTest(ClientGameTestContext context) {
        if (!"true".equals(System.getenv("MMOCPG_PAPER_TEST"))) {
            return;
        }
        this.context = context;
        connect();
        say("connected, status " + context.computeOnClient(mc -> ServerGateway.get().status()));
        link();
        screens();
        replies();
        requests();
        leave();
        connect();
        ask(Op.SHOP_LIST, new ServerGateway.Nothing());
        say("answered again after reconnecting");
        leave();
        say("complete");
    }

    private static void say(String line) {
        System.out.println("PAPER PROOF " + line);
    }

    private void link() {
        openVault();
        press("Link this server to your vault");
        await("a link code", 30, () -> context.computeOnClient(mc -> ServerGateway.get().linkCode() != null));
        context.takeScreenshot("paper-link-code");
        await("the link", 30, () -> context.computeOnClient(mc -> ServerGateway.get().status().linked()));
        say("linked, balance " + context.computeOnClient(mc -> ServerGateway.get().balance()));
        closeScreen();
    }

    private void screens() {
        openVault();
        context.waitTicks(20);
        context.takeScreenshot("paper-my-vault");
        press("Shop");
        await("the listings", 30, () -> context.computeOnClient(mc -> mc.gui.screen().children().stream()
            .anyMatch(SlotButton.class::isInstance)));
        context.waitTicks(5);
        context.takeScreenshot("paper-shop");
        say("the shop screen drew the server's listings");
        closeScreen();
    }

    /** Replies from small to the longest the mod accepts, one byte and three bytes a character. */
    private void replies() {
        for (String size : List.of("1000:ascii", "499000:ascii", "340000:wide", "400000:wide", "499999:wide")) {
            String[] parts = size.split(":");
            int length = Integer.parseInt(parts[0]);
            char unit = parts[1].equals("wide") ? '\u754c' : 'a';
            Payloads.Response response = ask(Op.SESSION, new ServerGateway.Session("fill:" + size));
            String expected = "{\"fill\":\"" + String.valueOf(unit).repeat(length - 11) + "\"}";
            check(expected.equals(response.json()), "reply " + size + " arrived changed, " + response.json().length());
            say("reply of " + length + " characters (" + parts[1] + ") arrived whole and unchanged");
        }
    }

    /** The longest request the mod will send. */
    private void requests() {
        Payloads.Response response = ask(Op.SESSION, new ServerGateway.Session("y".repeat(15_980)));
        say("request of about 16000 characters: server answered " + response.json());
        check(response.json().contains("\"received\":15996"), "unexpected length " + response.json());
    }

    private Payloads.Response ask(Op op, Object args) {
        CompletableFuture<Payloads.Response> answer = context.computeOnClient(mc -> ServerGateway.get().send(op, args));
        await("an answer to " + op, 40, answer::isDone);
        Payloads.Response response = answer.join();
        check(response.result() == Result.OK, op + " answered " + response.result() + ": " + response.message());
        check(context.computeOnClient(mc -> mc.getConnection() != null), "disconnected after " + op);
        return response;
    }

    private void connect() {
        context.runOnClient(mc -> ConnectScreen.startConnecting(new TitleScreen(), mc, ServerAddress.parseString(SERVER),
            new ServerData("paper", SERVER, ServerData.Type.OTHER), false, null));
        await("the world", 120, () -> context.computeOnClient(mc -> mc.player != null && mc.level != null
            && mc.gui.screen() == null));
        await("the server to answer", 30, () -> ServerGateway.active()
            && context.computeOnClient(mc -> ServerGateway.get().status() != null));
        context.waitTicks(20);
    }

    private void leave() {
        context.runOnClient(mc -> {
            if (mc.getConnection() != null) {
                mc.getConnection().getConnection().disconnect(Component.literal("done"));
            }
        });
        await("the connection to end", 30, () -> context.computeOnClient(mc -> mc.getConnection() == null));
        context.waitTicks(20);
        context.runOnClient(mc -> mc.gui.setScreen(new TitleScreen()));
        context.waitTicks(10);
    }

    private void openVault() {
        context.getInput().pressKey(KEY_V);
        await("the vault screen", 30, () -> context.computeOnClient(mc -> mc.gui.screen() != null
            && mc.gui.screen().getTitle().getString().equals("MMO CPG Vault")));
        context.waitTicks(10);
    }

    private void closeScreen() {
        context.getInput().pressKey(KEY_ESCAPE);
        await("the screen to close", 30, () -> context.computeOnClient(mc -> mc.gui.screen() == null));
    }

    private static AbstractWidget widget(Minecraft mc, String label) {
        Screen screen = mc.gui.screen();
        if (screen == null) {
            return null;
        }
        List<AbstractWidget> found = new ArrayList<>();
        for (GuiEventListener child : screen.children()) {
            if (child instanceof AbstractWidget widget && widget.getMessage().getString().equals(label)) {
                found.add(widget);
            }
        }
        return found.isEmpty() ? null : found.get(0);
    }

    private void press(String label) {
        await("the button " + label, 30, () -> context.computeOnClient(mc -> {
            AbstractWidget widget = widget(mc, label);
            return widget != null && widget.active;
        }));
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

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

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
