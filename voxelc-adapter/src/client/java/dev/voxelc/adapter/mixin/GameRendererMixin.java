package dev.voxelc.adapter.mixin;

import dev.voxelc.adapter.VoxelCClientMod;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brackets 3D world rendering in {@link GameRenderer#renderLevel()} for VoxelC frame lifecycle hooks.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void voxelc$onBeginRenderLevel(CallbackInfo ci) {
        VoxelCClientMod.onBeginWorldRender();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void voxelc$onEndRenderLevel(CallbackInfo ci) {
        VoxelCClientMod.onEndWorldRender();
    }
}
