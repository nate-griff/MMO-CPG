package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.net.Payloads;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

/** Entry point on a dedicated server. Singleplayer and LAN worlds never run it. */
public class MmoCpgServer implements DedicatedServerModInitializer {
    /** Null while no vault is set up. The client is then offered no channel to ask on. */
    private ServerHandlers handlers;

    @Override
    public void onInitializeServer() {
        Payloads.register();
        PlayerData.init();
        ServerConfig.load(FabricLoader.getInstance().getConfigDir()).ifPresent(this::offerVault);
        // CI's server boot check waits for this line (ci-minecraft.yml).
        Log.LOGGER.info("MMO CPG vault mod loaded on a dedicated server");
    }

    private void offerVault(ServerConfig config) {
        ServerPlayNetworking.registerGlobalReceiver(Payloads.Hello.TYPE,
            (payload, context) -> handlers.hello(context.player(), payload));
        ServerPlayNetworking.registerGlobalReceiver(Payloads.Link.TYPE,
            (payload, context) -> handlers.link(context.player()));
        ServerPlayNetworking.registerGlobalReceiver(Payloads.Request.TYPE,
            (payload, context) -> handlers.request(context.player(), payload));
        // Before any player can join.
        ServerLifecycleEvents.SERVER_STARTING.register(server -> start(server, config));
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> handlers.stop());
        ServerPlayConnectionEvents.JOIN.register((connection, sender, server) -> handlers.joined(connection.getPlayer()));
        ServerPlayConnectionEvents.DISCONNECT.register((connection, server) -> handlers.left(connection));
    }

    private void start(MinecraftServer server, ServerConfig config) {
        handlers = new ServerHandlers(server, config);
        handlers.start();
    }
}
