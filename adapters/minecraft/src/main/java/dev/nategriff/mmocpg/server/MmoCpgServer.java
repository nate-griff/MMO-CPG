package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.Log;
import dev.nategriff.mmocpg.net.Payloads;
import net.fabricmc.api.DedicatedServerModInitializer;

/** Entry point on a dedicated server. Singleplayer and LAN worlds never run it. */
public class MmoCpgServer implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        Payloads.register();
        PlayerData.init();
        // CI's server boot check waits for this line (ci-minecraft.yml).
        Log.LOGGER.info("MMO CPG vault mod loaded on a dedicated server");
    }
}
