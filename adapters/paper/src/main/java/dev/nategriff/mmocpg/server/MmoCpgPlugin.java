package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.Messenger;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * The vault on a Paper server. Players with the client mod get its screen, over the
 * same messages the Fabric server mod speaks; everyone else gets {@link VaultMenus}.
 */
public final class MmoCpgPlugin extends JavaPlugin implements Listener, GameHost<Player> {
    private VaultService<Player> vault;
    private VaultMenus menus;
    private PlayerJournal journal;

    @Override
    public void onEnable() {
        // plugins/mmocpg/server.json, laid out as the mod's config/mmocpg/server.json.
        ServerConfig config = ServerConfig.load(getDataFolder().getAbsoluteFile().getParentFile().toPath())
            .orElse(null);
        if (config == null) {
            return;
        }
        Path state = Bukkit.getWorldContainer().toPath()
            .resolve(Bukkit.getWorlds().get(0).getName()).resolve(Log.MOD_ID);
        VaultFiles files = VaultFiles.load(state, config.vaultUrl()).orElse(null);
        if (files == null) {
            return;
        }
        journal = new PlayerJournal(this);
        vault = new VaultService<>(this, config, files.claims(), files.trades());
        menus = new VaultMenus(this, vault);

        Messenger messenger = getServer().getMessenger();
        for (String channel : List.of(Payloads.STATUS_CHANNEL, Payloads.LINK_CODE_CHANNEL, Payloads.RESPONSE_CHANNEL)) {
            messenger.registerOutgoingPluginChannel(this, channel);
        }
        messenger.registerIncomingPluginChannel(this, Payloads.HELLO_CHANNEL,
            (channel, player, data) -> received(player, () -> vault.hello(player, Payloads.Hello.decode(data))));
        messenger.registerIncomingPluginChannel(this, Payloads.LINK_CHANNEL,
            (channel, player, data) -> vault.link(player));
        messenger.registerIncomingPluginChannel(this, Payloads.REQUEST_CHANNEL,
            (channel, player, data) -> received(player, () -> vault.request(player, Payloads.Request.decode(data))));
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(menus, this);
        vault.start();
        // CI's server boot check waits for this line (ci-paper.yml).
        Log.LOGGER.info("This server offers the vault at {}", config.vaultUrl());
    }

    @Override
    public void onDisable() {
        if (vault != null) {
            menus.closeAll();
            vault.stop();
            vault = null;
        }
    }

    private static void received(Player player, Runnable handle) {
        try {
            handle.run();
        } catch (IllegalArgumentException e) {
            Log.LOGGER.debug("ignored a malformed message from {}", player.getUniqueId(), e);
        }
    }

    @EventHandler
    public void joined(PlayerJoinEvent event) {
        vault.joined(event.getPlayer());
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        vault.left(event.getPlayer());
        menus.forget(event.getPlayer());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only a player has a vault to open.");
        } else if (vault == null) {
            sender.sendMessage("This server has no vault set up.");
        } else if (args.length == 0 && player.getListeningPluginChannels().contains(Payloads.STATUS_CHANNEL)) {
            sender.sendMessage("Press V, or type /vault, to open your vault.");
        } else if (args.length == 0 || args.length == 1 && args[0].equalsIgnoreCase("chest")) {
            menus.open(player);
        } else if (args.length == 1 && args[0].equalsIgnoreCase("link")) {
            menus.link(player);
        } else {
            return false;
        }
        return true;
    }

    // ---- GameHost ----

    @Override
    public UUID id(Player player) {
        return player.getUniqueId();
    }

    @Override
    public String name(Player player) {
        return player.getName();
    }

    @Override
    public InventoryPort inventory(Player player) {
        return new PaperInventory(this, journal, player);
    }

    @Override
    public String serverName() {
        return PlainTextComponentSerializer.plainText().serialize(getServer().motd());
    }

    @Override
    public boolean checksAccounts() {
        return getServer().getOnlineMode();
    }

    @Override
    public Executor serverThread() {
        return task -> Bukkit.getScheduler().runTask(this, task);
    }

    @Override
    public List<Player> withOpenWork(Set<UUID> claiming) {
        return Bukkit.getOnlinePlayers().stream()
            .filter(player -> claiming.contains(player.getUniqueId()) || !journal.read(player).isEmpty())
            .map(Player.class::cast)
            .toList();
    }

    @Override
    public void send(Player player, Record message) {
        later(() -> {
            if (!player.isOnline()) {
                return;
            }
            // The server drops a message on a channel the client did not register.
            switch (message) {
                case Payloads.Status status -> {
                    player.sendPluginMessage(this, Payloads.STATUS_CHANNEL, status.encode());
                    menus.status(player, status);
                }
                case Payloads.LinkCode code -> {
                    player.sendPluginMessage(this, Payloads.LINK_CODE_CHANNEL, code.encode());
                    menus.linkCode(player, code);
                }
                case Payloads.Response response ->
                    player.sendPluginMessage(this, Payloads.RESPONSE_CHANNEL, fitted(response));
                default -> throw new IllegalArgumentException("not a message: " + message.getClass());
            }
        });
    }

    /** A plugin message has a size limit, which a long list in a wide script can pass. */
    private static byte[] fitted(Payloads.Response response) {
        byte[] bytes = response.encode();
        return bytes.length <= Messenger.MAX_MESSAGE_SIZE ? bytes : new Payloads.Response(response.requestId(),
            Result.REFUSED, "", "Your vault holds too much to list here. Use the dashboard.").encode();
    }

    /** Runs on the server thread in a later tick, unless the server is stopping. */
    void later(Runnable work) {
        if (isEnabled()) {
            Bukkit.getScheduler().runTask(this, work);
        }
    }

}
