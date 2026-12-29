package dev.nategriff.mmocpg.mixin;

import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reaches the storage that saves one player's file. */
@Mixin(PlayerList.class)
public interface PlayerListAccessor {
    @Accessor("playerIo")
    PlayerDataStorage mmocpg$playerIo();
}
