package dev.voxelc.adapter.mixin;

import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.voxelc.adapter.VoxelCClientMod;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks {@link LevelRenderer} world rendering and resource teardown for VoxelC.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {

    @Inject(method = "render", at = @At("HEAD"))
    private void voxelc$onBeforeLevelRender(
            GraphicsResourceAllocator allocator,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice fogBuffer,
            Vector4f fogColor,
            boolean renderSky,
            boolean renderClouds,
            CallbackInfo ci
    ) {
        Minecraft mc = Minecraft.getInstance();
        int width = mc != null && mc.gameRenderer != null && mc.gameRenderer.mainRenderTarget() != null
                ? mc.gameRenderer.mainRenderTarget().width
                : 1;
        int height = mc != null && mc.gameRenderer != null && mc.gameRenderer.mainRenderTarget() != null
                ? mc.gameRenderer.mainRenderTarget().height
                : 1;
        RenderpearlCameraExtractor.captureFrameState(cameraRenderState, fogColor, width, height);
        VoxelCClientMod.onBeforeLevelRenderFrame();
    }

    @Inject(method = "lambda$addMainPass$0", at = @At("HEAD"))
    private void voxelc$onBeforeMainPassExecute(
            GpuBufferSlice fogBuffer,
            boolean renderBlockOutline,
            ChunkSectionsToRender sectionsToRender,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            boolean hasOit,
            boolean renderClouds,
            CallbackInfo ci
    ) {
        if (!VoxelCClientMod.isDiffCompareActive()) {
            VoxelCClientMod.onLevelRenderFrame();
        }
    }

    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
                    shift = At.Shift.AFTER
            )
    )
    private void voxelc$onAfterFrameGraphExecute(
            GraphicsResourceAllocator allocator,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice fogBuffer,
            Vector4f fogColor,
            boolean renderSky,
            boolean renderClouds,
            CallbackInfo ci
    ) {
        if (VoxelCClientMod.isDiffCompareActive()) {
            VoxelCClientMod.onLevelRenderFrame();
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void voxelc$onLevelRendererClose(CallbackInfo ci) {
        VoxelCClientMod.onRendererClose();
    }
}
