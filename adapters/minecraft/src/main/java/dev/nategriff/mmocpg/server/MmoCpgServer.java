package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.net.Payloads;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;

/** Entry point on a dedicated server. Singleplayer and LAN worlds never run it. */
public class MmoCpgServer implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        Payloads.register();
        PlayerData.init();
        ServerConfig.load(FabricLoader.getInstance().getConfigDir()).ifPresent(config ->
            // Before any player can join.
            ServerLifecycleEvents.SERVER_STARTING.register(server -> start(server, config)));
        // CI's server boot check waits for this line (ci-minecraft.yml).
        Log.LOGGER.info("MMO CPG vault mod loaded on a dedicated server");
    }

    /** Until this has run, the client is offered no channel to ask on, and behaves as on a server without the mod. */
    private static void start(MinecraftServer server, ServerConfig config) {
        ClaimFile claims;
        try {
            claims = new ClaimFile(server.getWorldPath(LevelResource.ROOT).resolve(Log.MOD_ID).resolve("claims.json"));
        } catch (IOException e) {
            // Going on as if it were empty could settle a claim wrongly.
            Log.LOGGER.error("Could not read this server's open claims, so it offers no vault. Repair the file, "
                + "or remove it: an admin of the vault then has to settle the items of any claim it held.", e);
            return;
        }
        TradeFile trades;
        try {
            trades = new TradeFile(
                server.getWorldPath(LevelResource.ROOT).resolve(Log.MOD_ID).resolve("trades.json"), config.vaultUrl());
        } catch (IOException e) {
            // Going on as if it were empty could let a trade be made twice.
            Log.LOGGER.error("Could not read this server's open trades, so it offers no vault. Repair the file, "
                + "or remove it: players then have to check their balance for a trade it held.", e);
            return;
        }
        ServerHandlers handlers = new ServerHandlers(server, config, claims, trades);
        ServerPlayNetworking.registerGlobalReceiver(Payloads.Hello.TYPE,
            (payload, context) -> handlers.hello(context.player(), payload));
        ServerPlayNetworking.registerGlobalReceiver(Payloads.Link.TYPE,
            (payload, context) -> handlers.link(context.player()));
        ServerPlayNetworking.registerGlobalReceiver(Payloads.Request.TYPE,
            (payload, context) -> handlers.request(context.player(), payload));
        ServerPlayConnectionEvents.JOIN.register((connection, sender, joined) -> handlers.joined(connection.getPlayer()));
        ServerPlayConnectionEvents.DISCONNECT.register((connection, left) -> handlers.left(connection));
        ServerLifecycleEvents.SERVER_STOPPING.register(stopping -> handlers.stop());
        handlers.start();
        // CI's server boot check waits for this line too.
        Log.LOGGER.info("This server offers the vault at {}", config.vaultUrl());
    }
}
