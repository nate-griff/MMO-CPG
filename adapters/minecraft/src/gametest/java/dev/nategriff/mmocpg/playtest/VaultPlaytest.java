package dev.nategriff.mmocpg.playtest;

import dev.nategriff.mmocpg.gui.SlotButton;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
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
    private static final String ADMIN = "http://localhost:8081";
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
    /** Armed by a scenario: what the server does in the tick the first hotbar slot empties. */
    private volatile String whenSlotEmpties;
    private ItemStack lastInSlot = ItemStack.EMPTY;

    @Override
    public void runTest(ClientGameTestContext context) {
        this.context = context;
        startWatchdog();
        watchFirstSlot();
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
                scenario("names, trims and contents survive Import and Sell", () -> extraDataStays(command));
                scenario("#104 a lost import answer is retried and imports once", () -> lostImportAnswer(command));
                scenario("#104 a sale whose answers are all lost is paid once", () -> lostSaleAnswers(command));
                scenario("#104 an import the vault never got is sent later", () -> unsentImport(command));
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
                scenario("an unseen delivery is Locked; admin returns or discards it", () -> unseenDelivery(command));
                scenario("a stack too big to carry is given in part", () -> oversizedStack(command));
                scenario("a running claim blocks Import and Sell", () -> claimBlocksOthers(command));
                scenario("a running import blocks Sell", () -> importBlocksSell(command));
                scenario("a failed session close is kept and can be retried", () -> failedClose(command));
                scenario("a slow vault does not stall the buttons", () -> slowVault(command));
                scenario("unlinking from the dashboard offers a fresh link", () -> unlinkAndRelink());
                scenario("an unconfirmed claim gives nothing", () -> blankClaim(command));
                scenario("dying stops an import run", () -> deathStopsImport(command));
                scenario("an import the total does not show is held, not credited", () -> heldImport(command));
                scenario("a sale the total does not show is held and pays nothing", () -> heldSale(command));
                scenario("dying during the removal check holds the item", () -> heldDeath(command));
                scenario("a refused removal command holds and credits nothing", () -> refusedRemoval(command));
                scenario("#137 an unknown enchantment keeps the item in the vault", () -> unknownEnchantment(command));
                scenario("#137 Sell inventory keeps an enchanted stack", () -> sellKeepsEnchanted(command));
                scenario("#137 a shop row sale from inventory keeps an enchanted stack", () -> rowSellKeepsEnchanted(command));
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

    private void lostImportAnswer(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:coal 12");
        harness("lose/1");
        importEverything("lost-import");
        settle(8); // the retry
        closeScreen();
        check("12 coal in the vault, once " + vaultState(), stored("minecraft:coal", 12));
        check("nothing left waiting: " + waiting(), waiting().isEmpty());
    }

    private void lostSaleAnswers(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        long before = wallet();
        harness("lose/3");
        openVault();
        press("Shop");
        settle(4);
        press("Sell inventory");
        await("the sale to be kept", 30, () -> waiting().contains("minecraft:diamond"));
        settle(10); // past the last retry
        shot("lost-sale");
        closeScreen();
        long paid = wallet();
        check("the diamonds left the inventory", count("minecraft:diamond") == 0);
        check("the vault paid (" + before + " -> " + paid + ")", paid > before);
        await("the kept sale to be settled", 100, () -> waiting().isEmpty());
        check("sending it again did not pay twice (" + paid + " -> " + wallet() + ")", wallet() == paid);
    }

    private void unsentImport(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:coal 7");
        harness("refuse/3");
        openVault();
        press("Import");
        context.waitTicks(10);
        press("Send Selected (");
        await("the import to be kept", 30, () -> waiting().contains("minecraft:coal"));
        settle(10);
        shot("unsent-import");
        closeScreen();
        check("the coal left the inventory", count("minecraft:coal") == 0);
        await("the kept import to reach the vault", 100, () -> stored("minecraft:coal", 7));
        await("the kept import to be settled", 30, () -> waiting().isEmpty());
    }

    /** The mod's file of kept requests, or "" when it holds none. */
    private String waiting() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("mmocpg").resolve("pending-requests.json");
        try {
            String json = Files.exists(file) ? Files.readString(file) : "";
            return json.contains("\"key\"") ? json : "";
        } catch (IOException e) {
            return "unreadable";
        }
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
        check("nothing was dropped on the ground", nothingOnGround());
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

    private void extraDataStays(Consumer<String> command) {
        harness("reset");
        stock(command,
            "minecraft:diamond 3",
            "minecraft:diamond[minecraft:custom_name=\"Lucky\"] 2",
            "minecraft:diamond_pickaxe[minecraft:custom_name=\"Digger\"] 1",
            "minecraft:iron_chestplate[minecraft:trim={material:\"minecraft:gold\",pattern:\"minecraft:coast\"}] 1",
            "minecraft:shulker_box[minecraft:container=[{slot:0,item:{id:\"minecraft:diamond\",count:1}}]] 1");
        openVault();
        press("Import");
        context.waitTicks(10);
        shot("extra-import-before");
        long locked = context.computeOnClient(mc -> widgets(mc).stream()
            .filter(w -> w instanceof SlotButton && !w.active).count());
        report.add("  info: rows " + context.computeOnClient(mc -> checkboxes(mc).stream()
            .map(w -> w.getMessage().getString()).toList()));
        check("the four special stacks are greyed out (" + locked + ")", locked == 4);
        press("Select All");
        press("Send Selected (");
        await("the plain diamonds to be stored", () -> stored("minecraft:diamond", 3));
        settle(3);
        shot("extra-import-after");
        closeScreen();
        check("Import left all four special stacks (" + specialStacks() + ")", specialStacks() == 4
            && count("minecraft:diamond") == 2);
        check("only the plain diamonds reached the vault " + vaultState(),
            vaultState().stream().filter(l -> l.startsWith("item=")).count() == 1);

        command.accept("give @a minecraft:diamond 1");
        await("one more plain diamond", () -> count("minecraft:diamond") == 3);
        long before = wallet();
        openVault();
        press("Shop");
        settle(3);
        press("Sell inventory");
        await("the plain diamond to be sold", () -> count("minecraft:diamond") == 2 && wallet() > before);
        settle(3);
        shot("extra-sell-after");
        closeScreen();
        check("Sell left all four special stacks (" + specialStacks() + ")", specialStacks() == 4
            && count("minecraft:diamond") == 2);
    }

    private void unseenDelivery(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3", "minecraft:coal 12");
        importEverything("unseen");
        startCheckout("unseen");
        // Hold the claim call, then take operator rights away so the server refuses the gives.
        harness("delay-claim");
        press("Claim");
        command.accept("deop @a");
        try {
            await("the vault session to close", 60, this::sessionClosed);
        } finally {
            command.accept("op @a");
        }
        settle(2);
        shot("unseen-after");
        closeScreen();
        check("nothing arrived", count("minecraft:diamond") == 0 && count("minecraft:coal") == 0);
        check("both items are Locked " + vaultState(),
            vaultState().stream().filter(l -> l.startsWith("item=") && l.endsWith(",Locked")).count() == 2);

        check("the admin list refuses a visitor with no session",
            status(HttpRequest.newBuilder(URI.create(ADMIN + "/admin/locked-items")).GET()) == 401);
        String cookie = "session=" + send(HttpRequest.newBuilder(URI.create(BASE + "/__harness/admin-session")).GET());
        String list = send(HttpRequest.newBuilder(URI.create(ADMIN + "/admin/locked-items"))
            .header("Cookie", cookie).GET());
        String diamonds = lockedId(list, "Diamond");
        String coal = lockedId(list, "Coal");
        check("admin return is accepted", resolve(cookie, diamonds, "return") == 200);
        check("admin discard is accepted", resolve(cookie, coal, "discard") == 200);
        check("resolving the same item twice is refused", resolve(cookie, coal, "return") == 409);
        check("returned item is Stored and discarded one is Consumed " + vaultState(),
            stored("minecraft:diamond", 3) && vaultState().contains("item=minecraft:coal,12,Consumed"));
    }

    private void oversizedStack(Consumer<String> command) {
        harness("reset");
        harness("rich");
        command.accept("clear @a");
        await("an empty inventory", () -> count("minecraft:diamond") == 0 && count("minecraft:coal") == 0);
        post("/api/shop/minecraft/buy", "{\"subcategory\":\"Coal\",\"quantity\":3000}");
        openVault();
        startCheckout("oversized");
        press("Claim");
        await("the vault session to close", 60, this::sessionClosed);
        settle(3);
        shot("oversized-claimed");
        closeScreen();
        check("a full inventory of coal arrived (" + count("minecraft:coal") + " of 2304)",
            count("minecraft:coal") == 2304);
        check("the other 696 stayed in the vault " + vaultState(),
            vaultState().contains("item=shop:Coal,696,Stored"));
        check("nothing was dropped on the ground", nothingOnGround());
        command.accept("clear @a");
    }

    private void claimBlocksOthers(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        importEverything("busy");
        startCheckout("busy");
        command.accept("give @a minecraft:coal 12");
        await("the coal", () -> count("minecraft:coal") == 12);
        harness("delay-claim");
        press("Claim");
        press("Import");
        press("Send Selected (");
        context.waitTicks(5);
        check("Import during a claim removed nothing", count("minecraft:coal") == 12);
        check("the claim was still running then", count("minecraft:diamond") == 0 && !sessionClosed());
        press("Shop");
        context.waitTicks(10);
        press("Sell inventory");
        context.waitTicks(5);
        check("Sell during a claim removed nothing", count("minecraft:coal") == 12);
        check("the claim was still running then", count("minecraft:diamond") == 0 && !sessionClosed());
        await("the claim to finish", 60, () -> count("minecraft:diamond") == 3 && sessionClosed());
        check("the coal never reached the vault " + vaultState(),
            vaultState().stream().noneMatch(l -> l.startsWith("item=minecraft:coal")));
        settle(2);
        press("Sell inventory");
        await("Sell to work again once the claim is done", () -> count("minecraft:coal") == 0);
        settle(2);
        closeScreen();
    }

    private void importBlocksSell(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        openVault();
        press("Shop");
        settle(3);
        press("Import");
        harness("delay-preview");
        press("Send Selected (");
        press("Shop");
        context.waitTicks(10);
        press("Sell inventory");
        context.waitTicks(5);
        check("Sell during an import removed nothing", count("minecraft:diamond") == 3);
        await("the import to finish", () -> count("minecraft:diamond") == 0 && stored("minecraft:diamond", 3));
        settle(2);
        closeScreen();
    }

    private void failedClose(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        importEverything("close");
        startCheckout("close");
        harness("fail-reconcile");
        press("Claim");
        await("the diamonds", () -> count("minecraft:diamond") == 3);
        settle(3);
        closeScreen();
        check("the session is still open after the failed close", !sessionClosed());
        openVault();
        press("Checkout");
        press("Retry closing session");
        await("the retry to close the session", this::sessionClosed);
        check("the item is marked used up, not Stored " + vaultState(),
            vaultState().stream().noneMatch(l -> l.startsWith("item=minecraft:diamond") && l.endsWith(",Stored"))
                && count("minecraft:diamond") == 3);
        closeScreen();
    }

    private void slowVault(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        importEverything("slow");
        openVault();
        press("Checkout");
        await("the vault list", () -> checkboxCount() > 0);
        context.waitTicks(5);
        AbstractWidget box = context.computeOnClient(mc -> checkboxes(mc).get(0));
        click(box);
        harness("delay-create");
        press("Start Checkout (");
        // press() has already waited a few ticks. A blocked game would have
        // sat in the click until the vault answered and be showing Claim.
        check("Start Checkout returned before the vault answered", widget("Starting...") != null);
        await("the Claim button", () -> widgetActive("Claim"));
        harness("delay-reconcile");
        press("Claim");
        await("the diamonds", () -> count("minecraft:diamond") == 3);
        await("the closing notice", () -> widget("Closing session...") != null);
        check("the session was still open while the game kept running", !sessionClosed());
        await("the vault session to close", this::sessionClosed);
        settle(2);
        closeScreen();
    }

    private void unlinkAndRelink() {
        harness("reset");
        post("/api/players/me/adapter-tokens/revoke", "");
        // The wallet poll is the next request the mod makes with its token.
        settle(8);
        openVault();
        check("the unlinked mod offers to link again",
            widget("Link this game to your vault") != null && widget("Import") == null);
        shot("unlinked");
        harness("delay-link");
        press("Link this game to your vault");
        check("asking for a code returned before the vault answered", !widgetActive("Link this game to your vault"));
        await("a link code", () -> widgetActive("Copy code"));
        press("Copy code");
        String code = context.computeOnClient(mc -> mc.keyboardHandler.getClipboard()).trim();
        post("/api/players/me/link-device", "{\"code\":\"" + code + "\"}");
        settle(8);
        closeScreen();
        openVault();
        check("the mod is linked again", widget("Import") != null);
        closeScreen();
    }

    private void blankClaim(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        importEverything("blank");
        startCheckout("blank");
        harness("blank-claim");
        press("Claim");
        settle(5);
        shot("blank-claim");
        check("nothing was given", count("minecraft:diamond") == 0);
        check("the item is still checked out, not lost " + vaultState(),
            vaultState().contains("item=minecraft:diamond,3,CheckedOut"));
        closeScreen();
    }

    private void deathStopsImport(Consumer<String> command) {
        harness("reset");
        command.accept("gamerule keep_inventory true");
        try {
            stock(command, "minecraft:diamond 3", "minecraft:coal 12", "minecraft:iron_sword 1");
            openVault();
            press("Import");
            context.waitTicks(10);
            harness("delay-import");
            press("Send Selected (");
            // Die while the first stack's vault call is held: it is out of the
            // inventory and confirmed, and the run has not moved on yet.
            await("the first vault call", () -> vaultState().stream()
                .anyMatch(l -> l.startsWith("faults=") && !l.contains("delay-import")));
            check("only the first stack has left (" + carried() + " carried)", carried() == 2);
            command.accept("kill @a");
            await("the death", () -> context.computeOnClient(mc -> !mc.player.isAlive()));
            await("the first stack to reach the vault",
                () -> vaultState().stream().anyMatch(l -> l.startsWith("item=")));
            settle(6);
            shot("death-import");
            check("the player was still dead", context.computeOnClient(mc -> !mc.player.isAlive()));
            check("the dead player's other stacks were not touched (" + carried() + ")", carried() == 2);
            press("Respawn");
            await("the respawn", () -> context.computeOnClient(mc -> mc.player.isAlive() && mc.gui.screen() == null));
            settle(3);
            check("exactly one stack reached the vault " + vaultState(),
                vaultState().stream().filter(l -> l.startsWith("item=")).count() == 1);
            check("the other two are still carried (" + carried() + ")", carried() == 2);
        } finally {
            command.accept("gamerule keep_inventory false");
        }
    }

    private void unknownEnchantment(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:coal 12",
            "minecraft:iron_sword[minecraft:enchantments={\"minecraft:sharpness\":3}] 1");
        importEverything("unknown");
        closeScreen();
        harness("unknown-enchant");
        openVault();
        startCheckout("unknown");
        press("Claim");
        await("the vault session to close", 60, this::sessionClosed);
        settle(3);
        shot("unknown-claimed");
        closeScreen();
        check("the coal arrived and the sword did not (" + count("minecraft:coal") + ", "
            + count("minecraft:iron_sword") + ")", count("minecraft:coal") == 12 && count("minecraft:iron_sword") == 0);
        check("the sword is Stored and the coal used up " + vaultState(),
            stored("minecraft:iron_sword", 1) && vaultState().contains("item=minecraft:coal,0,Consumed"));
        check("nothing was dropped on the ground", nothingOnGround());

        // A checkout holding only the unknown item: nothing is given, the session still closes.
        openVault();
        startCheckout("unknown-only");
        press("Claim");
        settle(5);
        shot("unknown-only-claimed");
        closeScreen();
        check("nothing arrived", count("minecraft:iron_sword") == 0);
        check("the sword is Stored again and no session is Active " + vaultState(),
            stored("minecraft:iron_sword", 1)
                && vaultState().stream().noneMatch(l -> l.startsWith("session=Active")));
    }

    private void sellKeepsEnchanted(Consumer<String> command) {
        harness("reset");
        // Enchanted first, so it sits in the slot an unfiltered sale would reach first.
        stock(command, "minecraft:diamond[minecraft:enchantments={\"minecraft:sharpness\":3}] 1",
            "minecraft:diamond 3");
        long before = wallet();
        openVault();
        press("Shop");
        settle(4);
        press("Sell inventory");
        await("the plain diamonds to be sold", () -> count("minecraft:diamond") == 1 && wallet() > before);
        settle(3);
        shot("enchanted-sell-inventory");
        closeScreen();
        check("only three diamonds were paid for (" + (wallet() - before) + ")", wallet() - before == 6600);
        check("the enchanted diamond is still carried", context.computeOnClient(mc -> {
            ItemStack left = find(mc, "minecraft:diamond");
            return left != null && left.isEnchanted() && left.getCount() == 1;
        }));
    }

    private void rowSellKeepsEnchanted(Consumer<String> command) {
        harness("reset");
        harness("coal-only-shop");
        stock(command, "minecraft:coal[minecraft:enchantments={\"minecraft:sharpness\":3}] 1", "minecraft:coal 3");
        long before = wallet();
        openVault();
        press("Shop");
        settle(4);
        press("x16");
        press("Inventory");
        press("Sell 16");
        await("the plain coal to be sold", () -> count("minecraft:coal") == 1 && wallet() > before);
        settle(3);
        shot("enchanted-sell-row");
        closeScreen();
        check("only three coal were paid for (" + (wallet() - before) + ")", wallet() - before == 105);
        check("the enchanted coal is still carried", context.computeOnClient(mc -> {
            ItemStack left = find(mc, "minecraft:coal");
            return left != null && left.isEnchanted() && left.getCount() == 1;
        }));
    }

    private void watchFirstSlot() {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            String action = whenSlotEmpties;
            if (action == null) {
                return;
            }
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                ItemStack first = player.getInventory().getItem(0);
                if (!first.isEmpty()) {
                    lastInSlot = first.copy();
                    continue;
                }
                whenSlotEmpties = null;
                System.out.println("PLAYTEST hook: first slot emptied, " + action);
                if (action.equals("give it back elsewhere")) {
                    player.getInventory().setItem(10, lastInSlot.copy());
                    player.containerMenu.broadcastChanges();
                } else {
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "kill @a");
                }
            }
        });
    }

    private void heldImport(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3", "minecraft:coal 12");
        long before = wallet();
        openVault();
        press("Import");
        context.waitTicks(10);
        whenSlotEmpties = "give it back elsewhere";
        press("Send Selected (");
        await("the held diamonds and the stored coal", 60, () -> vaultState().contains("item=minecraft:diamond,3,Locked")
            && stored("minecraft:coal", 12));
        settle(3);
        shot("held-import");
        closeScreen();
        check("the diamonds are Locked and the coal Stored " + vaultState(),
            vaultState().stream().filter(l -> l.startsWith("item=")).count() == 2);
        check("no coins were paid", wallet() == before);
        check("the player still has the given-back diamonds (" + count("minecraft:diamond") + ")",
            count("minecraft:diamond") == 3 && count("minecraft:coal") == 0);
        String cookie = "session=" + send(HttpRequest.newBuilder(URI.create(BASE + "/__harness/admin-session")).GET());
        String list = send(HttpRequest.newBuilder(URI.create(ADMIN + "/admin/locked-items"))
            .header("Cookie", cookie).GET());
        String id = lockedId(list, "Diamond");
        check("admin can discard the held item", resolve(cookie, id, "discard") == 200);
        check("the discarded item is used up " + vaultState(),
            vaultState().contains("item=minecraft:diamond,3,Consumed"));
    }

    private void heldSale(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:coal 12");
        long before = wallet();
        openVault();
        press("Shop");
        settle(4);
        whenSlotEmpties = "give it back elsewhere";
        press("Sell inventory");
        await("the held coal", 60, () -> vaultState().contains("item=minecraft:coal,12,Locked"));
        settle(3);
        shot("held-sale");
        closeScreen();
        check("only the held coal is in the vault " + vaultState(),
            vaultState().stream().filter(l -> l.startsWith("item=")).count() == 1);
        check("no coins were paid (" + before + " -> " + wallet() + ")", wallet() == before);
    }

    private void heldDeath(Consumer<String> command) {
        harness("reset");
        command.accept("gamerule keep_inventory true");
        try {
            stock(command, "minecraft:diamond 3", "minecraft:coal 12");
            long before = wallet();
            openVault();
            press("Import");
            context.waitTicks(10);
            whenSlotEmpties = "kill";
            press("Send Selected (");
            await("the death", () -> context.computeOnClient(mc -> !mc.player.isAlive()));
            await("the held diamonds", 60, () -> vaultState().contains("item=minecraft:diamond,3,Locked"));
            settle(6);
            shot("held-death");
            press("Respawn");
            await("the respawn", () -> context.computeOnClient(mc -> mc.player.isAlive() && mc.gui.screen() == null));
            settle(3);
            check("only the held diamonds reached the vault " + vaultState(),
                vaultState().stream().filter(l -> l.startsWith("item=")).count() == 1);
            check("no coins were paid", wallet() == before);
            check("the coal was not touched (" + count("minecraft:coal") + ")", count("minecraft:coal") == 12
                && count("minecraft:diamond") == 0);
            openVault();
            press("Import");
            context.waitTicks(10);
            shot("held-death-note");
            closeScreen();
        } finally {
            command.accept("gamerule keep_inventory false");
        }
    }

    private void refusedRemoval(Consumer<String> command) {
        harness("reset");
        stock(command, "minecraft:diamond 3");
        openVault();
        press("Import");
        context.waitTicks(10);
        command.accept("deop @a");
        try {
            press("Send Selected (");
            settle(25);
            shot("refused-removal");
        } finally {
            command.accept("op @a");
        }
        closeScreen();
        check("nothing reached the vault " + vaultState(),
            vaultState().stream().noneMatch(l -> l.startsWith("item=")));
        check("the diamonds were not touched (" + count("minecraft:diamond") + ")", count("minecraft:diamond") == 3);
    }

    /** How many inventory slots hold something. */
    private int carried() {
        return context.computeOnClient(mc -> {
            int filled = 0;
            for (int i = 0; i < mc.player.getInventory().getContainerSize(); i++) {
                if (!mc.player.getInventory().getItem(i).isEmpty()) {
                    filled++;
                }
            }
            return filled;
        });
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
            if (!context.computeOnClient(mc -> ((SlotButton) box).selected())) {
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
        return widgets(mc).stream().filter(w -> w instanceof SlotButton).toList();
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
            double x = w.getX() + w.getWidth() / 2.0;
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

    private boolean sessionClosed() {
        return vaultState().stream().anyMatch(l -> l.startsWith("session=") && !l.startsWith("session=Active"));
    }

    /** Stacks carrying anything beyond what the plain item has. */
    private int specialStacks() {
        return context.computeOnClient(mc -> {
            int found = 0;
            for (int i = 0; i < mc.player.getInventory().getContainerSize(); i++) {
                ItemStack stack = mc.player.getInventory().getItem(i);
                if (!stack.isEmpty() && !stack.getComponentsPatch().isEmpty()) {
                    found++;
                }
            }
            return found;
        });
    }

    private boolean nothingOnGround() {
        return context.computeOnClient(mc -> {
            for (var entity : mc.level.entitiesForRendering()) {
                if (entity instanceof ItemEntity) {
                    return false;
                }
            }
            return true;
        });
    }

    private static String lockedId(String list, String subcategory) {
        for (String row : list.split("\\},")) {
            if (row.contains("\"subcategory\":\"" + subcategory + "\"")) {
                int start = row.indexOf("\"id\":\"") + 6;
                return row.substring(start, row.indexOf('"', start));
            }
        }
        throw new AssertionError("no locked " + subcategory + " in " + list);
    }

    private int resolve(String cookie, String id, String action) {
        return status(HttpRequest.newBuilder(URI.create(ADMIN + "/admin/locked-items/" + id + "/resolve"))
            .header("Cookie", cookie)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"" + action + "\"}")));
    }

    private int status(HttpRequest.Builder request) {
        try {
            return http.send(request.timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
        } catch (IOException e) {
            throw new AssertionError("vault admin unreachable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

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

    /** As the player on the dashboard: account routes refuse a mod token. */
    private void post(String path, String body) {
        String session = send(HttpRequest.newBuilder(URI.create(BASE + "/__harness/admin-session")).GET()).trim();
        send(HttpRequest.newBuilder(URI.create(BASE + path))
            .header("Cookie", "session=" + session)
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
