package dev.nategriff.mmocpg.paperproof;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.Messenger;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Speaks the Fabric server mod's messages (net/Payloads.java) with made-up data.
 * A spike: no vault, no inventory changes.
 */
public final class ProofPlugin extends JavaPlugin implements Listener {
    private static final String HELLO = "mmocpg:hello";
    private static final String STATUS = "mmocpg:status";
    private static final String LINK = "mmocpg:link";
    private static final String LINK_CODE = "mmocpg:link_code";
    private static final String REQUEST = "mmocpg:request";
    private static final String RESPONSE = "mmocpg:response";
    /** Fabric API's channel for the pieces of a payload too large for one packet. */
    private static final String SPLIT = "fabric:split";

    private static final int OP_VAULT_ITEMS = 1;
    private static final int OP_SESSION = 4;
    private static final int OP_SHOP_LIST = 5;
    private static final int RESULT_OK = 0;
    private static final int RESULT_REFUSED = 2;

    private static final Pattern FILL = Pattern.compile("\"sessionId\":\"fill:(\\d+):(ascii|wide)\"");
    private static final String VAULT_JSON = "[{\"id\":\"a\",\"category\":\"Gems\",\"subcategory\":\"Diamond\",\"tier\":3,"
        + "\"material\":\"diamond\",\"tags\":[],\"quantity\":7,\"vaultState\":\"Stored\",\"nativeItemId\":\"minecraft:diamond\"}]";
    private static final String SHOP_JSON = "[{\"category\":\"Gems\",\"subcategory\":\"Diamond\",\"sellPrice\":80,"
        + "\"buyPrice\":100,\"nativeItemId\":\"minecraft:diamond\"},{\"category\":\"Fuel\",\"subcategory\":\"Coal\","
        + "\"sellPrice\":4,\"buyPrice\":5,\"nativeItemId\":\"minecraft:coal\"}]";

    private final List<String> linked = new ArrayList<>();

    @Override
    public void onEnable() {
        Messenger messenger = getServer().getMessenger();
        for (String channel : List.of(STATUS, LINK_CODE, RESPONSE, SPLIT)) {
            messenger.registerOutgoingPluginChannel(this, channel);
        }
        messenger.registerIncomingPluginChannel(this, HELLO, (channel, player, data) -> hello(player, data));
        messenger.registerIncomingPluginChannel(this, LINK, (channel, player, data) -> link(player));
        messenger.registerIncomingPluginChannel(this, REQUEST, (channel, player, data) -> request(player, data));
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("PROOF ready, custom_payload id " + payloadPacketId());
    }

    private static int payloadPacketId() {
        return Integer.getInteger("proof.customPayloadId", -1);
    }

    @EventHandler
    public void joined(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) {
                describe("joined", player);
                // Sent to everyone on purpose: a client without the mod must not get it.
                sendStatus(player);
            }
        }, 100);
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        getLogger().info("PROOF quit player=" + event.getPlayer().getName() + " reason=" + event.getReason());
    }

    private void describe(String what, Player player) {
        List<String> ours = player.getListeningPluginChannels().stream().filter(c -> c.startsWith("mmocpg:")).sorted().toList();
        getLogger().info("PROOF " + what + " player=" + player.getName() + " brand=" + player.getClientBrandName()
            + " channels=" + player.getListeningPluginChannels().size() + " mmocpg=" + ours);
    }

    private void hello(Player player, byte[] data) {
        getLogger().info("PROOF hello player=" + player.getName() + " protocol=" + new Wire.Reader(data).varInt());
        describe("greeted", player);
        sendStatus(player);
    }

    private void sendStatus(Player player) {
        player.sendPluginMessage(this, STATUS, new Wire.Writer().varInt(1).text("Paper proof")
            .flag(linked.contains(player.getName())).text(player.getName()).int64(1234).text("").bytes());
    }

    private void link(Player player) {
        getLogger().info("PROOF link player=" + player.getName());
        player.sendPluginMessage(this, LINK_CODE, new Wire.Writer().text("PROOF-CODE")
            .text("https://example.invalid/link").int64(System.currentTimeMillis() + 600_000).bytes());
        // As if the player then approved it on the dashboard.
        getServer().getScheduler().runTaskLater(this, () -> {
            linked.add(player.getName());
            sendStatus(player);
        }, 60);
    }

    private void request(Player player, byte[] data) {
        Wire.Reader in = new Wire.Reader(data);
        int id = in.varInt();
        int op = in.varInt();
        String args = in.text();
        getLogger().info("PROOF request player=" + player.getName() + " id=" + id + " op=" + op + " bytes=" + data.length);
        Matcher fill = FILL.matcher(args);
        if (op == OP_VAULT_ITEMS) {
            respond(player, id, RESULT_OK, VAULT_JSON, "");
        } else if (op == OP_SHOP_LIST) {
            respond(player, id, RESULT_OK, SHOP_JSON, "");
        } else if (op == OP_SESSION && fill.find()) {
            String unit = fill.group(2).equals("wide") ? "\u754c" : "a";
            int length = Integer.parseInt(fill.group(1));
            respond(player, id, RESULT_OK, "{\"fill\":\"" + unit.repeat(length - 11) + "\"}", "");
        } else if (op == OP_SESSION) {
            respond(player, id, RESULT_OK, "{\"received\":" + args.length() + "}", "");
        } else {
            respond(player, id, RESULT_REFUSED, "", "The proof plugin does not do that.");
        }
    }

    private void respond(Player player, int id, int result, String json, String message) {
        byte[] payload = new Wire.Writer().varInt(id).varInt(result).text(json).text(message).bytes();
        if (payload.length <= Messenger.MAX_MESSAGE_SIZE) {
            player.sendPluginMessage(this, RESPONSE, payload);
            if (payload.length > 100_000) {
                getLogger().info("PROOF sent response bytes=" + payload.length + " whole");
            }
            return;
        }
        split(player, payload);
    }

    /**
     * Sends a response as Fabric API's splitter would (FabricPacketSplitter): the whole
     * packet (packet id, channel, payload) cut up, the first piece led by its length.
     * The pieces must reach the client with nothing between them.
     */
    private void split(Player player, byte[] payload) {
        allow(player, SPLIT);
        byte[] packet = new Wire.Writer().varInt(payloadPacketId()).text(RESPONSE).raw(payload, 0, payload.length).bytes();
        int chunk = 1_000_000;
        int pieces = 0;
        for (int from = 0; from < packet.length; from += chunk) {
            int length = Math.min(chunk, packet.length - from);
            Wire.Writer piece = new Wire.Writer();
            if (from == 0) {
                piece.varInt(packet.length);
            }
            player.sendPluginMessage(this, SPLIT, piece.raw(packet, from, length).bytes());
            pieces++;
        }
        getLogger().info("PROOF sent response bytes=" + payload.length + " pieces=" + pieces);
    }

    /** The client never registers the split channel, and Paper drops messages on unregistered ones. */
    private static void allow(Player player, String channel) {
        try {
            player.getClass().getMethod("addChannel", String.class).invoke(player, channel);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
