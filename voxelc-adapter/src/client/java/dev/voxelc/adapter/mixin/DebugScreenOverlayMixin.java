package dev.voxelc.adapter.mixin;

import dev.voxelc.adapter.VoxelCClientMod;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Appends pixel-width-padded VoxelC compact or detailed F7 HUD lines to Minecraft 26.3's right F3 column.
 */
@Mixin(DebugScreenOverlay.class)
public abstract class DebugScreenOverlayMixin {

    @Shadow
    @Final
    private Font font;

    @Inject(method = "extractLines", at = @At("HEAD"))
    private void voxelc$appendF3Lines(
            GuiGraphicsExtractor graphics,
            List<String> lines,
            boolean left,
            int yOffset,
            CallbackInfo ci
    ) {
        if (!left && lines != null) {
            VoxelCClientMod.appendRightF3Lines(lines, this.font::width);
        }
    }
}
