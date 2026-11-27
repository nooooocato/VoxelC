package dev.voxelc.adapter.mixin;

import dev.voxelc.adapter.VoxelCClientMod;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brackets 3D world rendering in {@link GameRenderer#renderLevel()} and captures the final
 * per-frame level projection matrix (including view bobbing and dynamic FOV).
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void voxelc$onBeginRenderLevel(CallbackInfo ci) {
        VoxelCClientMod.onBeginWorldRender();
    }

    @ModifyArg(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"
            ),
            index = 0
    )
    private Matrix4f voxelc$captureLevelProjectionMatrix(Matrix4f projection) {
        RenderpearlCameraExtractor.captureProjectionMatrix(projection);
        return projection;
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void voxelc$onEndRenderLevel(CallbackInfo ci) {
        VoxelCClientMod.onEndWorldRender();
    }
}
