package dev.nategriff.mmocpg;

import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MmoCpgMod implements ClientModInitializer {
    public static final String MOD_ID = "mmocpg";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        LOGGER.info("MMO CPG vault mod initializing");
        // Task 16 wires LinkManager's saved-token load here.
        // Task 21 wires keybind/command registration here.
    }
}
