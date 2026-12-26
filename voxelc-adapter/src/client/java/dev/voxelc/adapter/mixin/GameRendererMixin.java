package dev.voxelc.adapter.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brackets 3D world and first-person hand rendering in {@link GameRenderer}, captures per-frame
 * level and 3D HUD projection matrices, and propagates level teardown on {@code resetData}.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void voxelc$onBeginRenderLevel(CallbackInfo ci) {
        ClientFrameLifecycleBridge.onBeginWorldRender();
    }

    @ModifyArg(
            method = "renderLevel",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"),
            index = 0)
    private Matrix4f voxelc$captureLevelProjectionMatrix(Matrix4f projection) {
        return ClientFrameLifecycleBridge.captureLevelProjectionMatrix(projection);
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void voxelc$onEndRenderLevel(CallbackInfo ci) {
        ClientFrameLifecycleBridge.onEndWorldRender();
    }

    @ModifyArg(
            method = "render3dHud",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lnet/minecraft/client/renderer/Projection;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"),
            index = 0)
    private Projection voxelc$captureHudProjectionMatrix(Projection projection) {
        return ClientFrameLifecycleBridge.captureHudProjection(projection);
    }

    @Inject(method = "renderItemInHand", at = @At("HEAD"))
    private void voxelc$onBeginRenderItemInHand(
            CameraRenderState cameraState,
            PlayerRenderState playerState,
            GpuTextureView depthView,
            CallbackInfo ci) {
        ClientFrameLifecycleBridge.onBeginFirstPersonHand();
    }

    @Inject(method = "renderItemInHand", at = @At("RETURN"))
    private void voxelc$onEndRenderItemInHand(
            CameraRenderState cameraState,
            PlayerRenderState playerState,
            GpuTextureView depthView,
            CallbackInfo ci) {
        ClientFrameLifecycleBridge.onEndFirstPersonHand();
    }

    @Inject(method = "bobView", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressBobViewDuringPoseLock(CallbackInfo ci) {
        if (ClientFrameLifecycleBridge.isPoseLockActive()) {
            ci.cancel();
        }
    }

    @Inject(method = "resetData", at = @At("HEAD"))
    private void voxelc$onResetData(CallbackInfo ci) {
        ClientFrameLifecycleBridge.onWorldUnload();
    }
}
