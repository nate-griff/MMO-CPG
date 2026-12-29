package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.StackRules;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol;
import dev.nategriff.mmocpg.net.Protocol.Op;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Requests as a client sends them, through to the inventory and a fake vault. */
public class HandlersGameTest {
    private static final String IMPORT = "/api/players/me/items/import";
    private static final String COAL = "{\"stacks\":[{\"slot\":5,\"nativeItemId\":\"minecraft:coal\",\"count\":7}]}";

    private static TestVault vaultFor(ServerPlayer player) throws IOException {
        return new TestVault(Map.of(
            "/api/server/players/" + player.getUUID(), "{\"playerId\":\"player-1\",\"username\":\"alex\"}",
            "/api/players/me/wallet", "{\"balance\":10}",
            IMPORT + "/preview", "{\"results\":[{\"index\":0,\"accepted\":true}]}",
            IMPORT, "{\"imported\":[{\"id\":\"i1\"}],\"rejected\":[]}"));
    }

    private static ServerHandlers handlers(ServerPlayer player, TestVault vault, boolean allowOfflineMode) throws IOException {
        // The game test server runs in offline mode.
        var dir = Files.createTempDirectory("mmocpg-server");
        return new ServerHandlers(player.level().getServer(),
            new ServerConfig(vault.url(), "ab".repeat(32), allowOfflineMode),
            new ClaimFile(dir.resolve("claims.json")), new TradeFile(dir.resolve("trades.json"), vault.url()));
    }

    private static void finish(ServerPlayer player, TestVault vault, ServerHandlers handlers) {
        handlers.stop();
        TestPlayers.leave(player);
        vault.close();
    }

    @GameTest(maxTicks = 200)
    public void aRequestReachesTheInventoryAndTheVault(GameTestHelper helper) throws IOException {
        ServerPlayer player = TestPlayers.join(helper);
        player.getInventory().setItem(5, new ItemStack(Items.COAL, 7));
        TestVault vault = vaultFor(player);
        ServerHandlers handlers = handlers(player, vault, true);
        handlers.hello(player, new Payloads.Hello(Protocol.VERSION));
        handlers.request(player, new Payloads.Request(1, Op.IMPORT, COAL));
        helper.succeedWhen(() -> {
            helper.assertTrue(vault.received.containsKey(IMPORT), "not sent yet");
            helper.assertTrue(player.getInventory().getItem(5).isEmpty(), "the coal is still there");
            helper.assertTrue(PlayerData.journal(player).isEmpty(), "the entry is still there");
            finish(player, vault, handlers);
        });
    }

    @GameTest(maxTicks = 100)
    public void requestsThatMakeNoSenseTouchNothing(GameTestHelper helper) throws IOException {
        ServerPlayer player = TestPlayers.join(helper);
        player.getInventory().setItem(5, new ItemStack(Items.COAL, 7));
        TestVault vault = vaultFor(player);
        ServerHandlers handlers = handlers(player, vault, true);
        // Before the greeting, and after one in another version.
        handlers.request(player, new Payloads.Request(1, Op.IMPORT, COAL));
        handlers.hello(player, new Payloads.Hello(Protocol.VERSION + 1));
        handlers.request(player, new Payloads.Request(2, Op.IMPORT, COAL));
        handlers.hello(player, new Payloads.Hello(Protocol.VERSION));
        int id = 0;
        for (String args : new String[] {"", "null", "[]", "{", "7", "{\"stacks\":7}", "{\"stacks\":[null]}",
            "{\"stacks\":[{\"slot\":1.5}]}", "{\"sessionId\":\"../x\"}"}) {
            for (Op op : Op.values()) {
                handlers.request(player, new Payloads.Request(++id, op, args));
            }
        }
        helper.runAfterDelay(40, () -> {
            helper.assertValueEqual(player.getInventory().getItem(5).getCount(), 7, "coal");
            helper.assertFalse(vault.received.containsKey(IMPORT), "something was sent");
            finish(player, vault, handlers);
            helper.succeed();
        });
    }

    @GameTest(maxTicks = 100)
    public void aServerThatDoesNotCheckAccountsDoesNothing(GameTestHelper helper) throws IOException {
        ServerPlayer player = TestPlayers.join(helper);
        player.getInventory().setItem(5, new ItemStack(Items.COAL, 7));
        TestVault vault = vaultFor(player);
        ServerHandlers handlers = handlers(player, vault, false);
        handlers.hello(player, new Payloads.Hello(Protocol.VERSION));
        handlers.link(player);
        handlers.request(player, new Payloads.Request(1, Op.IMPORT, COAL));
        helper.runAfterDelay(40, () -> {
            helper.assertValueEqual(player.getInventory().getItem(5).getCount(), 7, "coal");
            helper.assertTrue(vault.received.isEmpty(), "the vault was asked");
            finish(player, vault, handlers);
            helper.succeed();
        });
    }

    @GameTest(maxTicks = 200)
    public void whatWasLeftOpenIsSentWhenThePlayerJoins(GameTestHelper helper) throws IOException {
        ServerPlayer player = TestPlayers.join(helper);
        TestVault vault = vaultFor(player);
        ServerHandlers handlers = handlers(player, vault, true);
        PlayerData.setJournal(player, List.of(new PendingEntry(UUID.randomUUID().toString(), PendingEntry.Kind.IMPORT,
            "player-1", vault.url(), null, StackRules.toImportItem(new ItemStack(Items.COAL, 7)), null)));
        handlers.joined(player);
        helper.succeedWhen(() -> {
            helper.assertTrue(vault.received.containsKey(IMPORT), "not sent yet");
            helper.assertTrue(PlayerData.journal(player).isEmpty(), "the entry is still there");
            finish(player, vault, handlers);
        });
    }
}
