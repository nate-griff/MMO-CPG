package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.net.Payloads;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;

/** Runs the {@link VaultService} on a Fabric server, for the client mod. */
final class ServerHandlers {
    private final VaultService<ServerGamePacketListenerImpl> vault;

    ServerHandlers(MinecraftServer server, ServerConfig config, ClaimFile claims, TradeFile trades) {
        this.vault = new VaultService<>(new Host(server), config, claims, trades);
    }

    void start() {
        vault.start();
    }

    void stop() {
        vault.stop();
    }

    void joined(ServerPlayer player) {
        vault.joined(player.connection);
    }

    void left(ServerGamePacketListenerImpl connection) {
        vault.left(connection);
    }

    void hello(ServerPlayer player, Payloads.Hello hello) {
        vault.hello(player.connection, hello);
    }

    void link(ServerPlayer player) {
        vault.link(player.connection);
    }

    void request(ServerPlayer player, Payloads.Request request) {
        vault.request(player.connection, request);
    }

    private record Host(MinecraftServer server) implements GameHost<ServerGamePacketListenerImpl> {
        @Override
        public UUID id(ServerGamePacketListenerImpl connection) {
            return connection.getPlayer().getUUID();
        }

        @Override
        public String name(ServerGamePacketListenerImpl connection) {
            return connection.getPlayer().getGameProfile().name();
        }

        @Override
        public InventoryPort inventory(ServerGamePacketListenerImpl connection) {
            // The player list, because a respawn makes a new player on the same connection.
            ServerPlayer now = server.getPlayerList().getPlayer(id(connection));
            return new MinecraftInventory(now != null && now.connection == connection ? now : connection.getPlayer());
        }

        @Override
        public String serverName() {
            return server.getMotd();
        }

        @Override
        public boolean checksAccounts() {
            return server.usesAuthentication();
        }

        @Override
        public Executor serverThread() {
            return server;
        }

        @Override
        public List<ServerGamePacketListenerImpl> withOpenWork(Set<UUID> claiming) {
            return server.getPlayerList().getPlayers().stream()
                .filter(player -> claiming.contains(player.getUUID()) || !PlayerData.journal(player).isEmpty())
                .map(player -> player.connection)
                .toList();
        }

        @Override
        public void send(ServerGamePacketListenerImpl connection, Record message) {
            CustomPacketPayload payload = (CustomPacketPayload) message;
            server.execute(() -> {
                ServerPlayer player = connection.getPlayer();
                if (!player.hasDisconnected() && ServerPlayNetworking.canSend(connection, payload.type())) {
                    ServerPlayNetworking.send(player, payload);
                }
            });
        }
    }
}
