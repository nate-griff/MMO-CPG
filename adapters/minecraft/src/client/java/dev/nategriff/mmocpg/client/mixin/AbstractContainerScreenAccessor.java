package dev.nategriff.mmocpg.client.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Where an inventory screen's panel is, which moves when the recipe book opens. */
@Mixin(AbstractContainerScreen.class)
public interface AbstractContainerScreenAccessor {
    @Accessor("leftPos")
    int mmocpg$leftPos();

    @Accessor("topPos")
    int mmocpg$topPos();

    @Accessor("imageWidth")
    int mmocpg$imageWidth();
}
