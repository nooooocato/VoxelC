package dev.voxelc.adapter.mixin;

import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks {@link LevelRenderer} world rendering, sky suppression, and resource teardown for VoxelC.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {

    @Shadow @Final private LevelRenderState levelRenderState;

    @Inject(method = "render", at = @At("HEAD"))
    private void voxelc$onBeforeLevelRender(
            GraphicsResourceAllocator allocator,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice fogBuffer,
            Vector4f fogColor,
            boolean renderSky,
            boolean hasPostEffects,
            CallbackInfo ci) {
        ClientFrameLifecycleBridge.onBeforeLevelRender(
                levelRenderState, cameraRenderState, fogColor, renderSky);
    }

    @Inject(method = "addSkyPass", at = @At("HEAD"), cancellable = true)
    private void voxelc$onAddSkyPassHead(
            FrameGraphBuilder builder,
            CameraRenderState cameraState,
            GpuBufferSlice fogBuffer,
            CallbackInfo ci) {
        if (ClientFrameLifecycleBridge.isGpuSkyCloudsSuppressed()) {
            ci.cancel();
        }
    }

    @Inject(
            method = "lambda$addMainPass$0",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lcom/mojang/blaze3d/platform/Lighting;setupFor(Lcom/mojang/blaze3d/platform/Lighting$Entry;)V",
                            shift = At.Shift.AFTER))
    private void voxelc$onBeforeMainPassExecute(
            GpuBufferSlice fogBuffer,
            boolean useImprovedTransparency,
            ChunkSectionsToRender sectionsToRender,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            boolean hasAlwaysOnTopGizmos,
            boolean consistentDepthRequired,
            CallbackInfo ci) {
        ClientFrameLifecycleBridge.onBeforeMainPassExecute(preparedFrame);
    }

    @Inject(method = "extractSectionDrawGroups", at = @At("HEAD"), cancellable = true)
    private void voxelc$onExtractSectionDrawGroupsHead(
            boolean sortTranslucent,
            List<?> chunkSectionInfos,
            Map<?, ?> drawGroups,
            CallbackInfoReturnable<Integer> cir) {
        if (ClientFrameLifecycleBridge.isVanillaTerrainRenderSuppressed()) {
            cir.setReturnValue(0);
        }
    }

    @Inject(method = "executeSolid", at = @At("HEAD"), cancellable = true)
    private void voxelc$onExecuteSolidHead(
            ChunkSectionsToRender sectionsToRender,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            RenderPass renderPass,
            CallbackInfo ci) {
        if (ClientFrameLifecycleBridge.consumeVanillaSolidPrepassed()) {
            ci.cancel();
        }
    }

    @Inject(
            method = "render",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
                            shift = At.Shift.AFTER))
    private void voxelc$onAfterFrameGraphExecute(
            GraphicsResourceAllocator allocator,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice fogBuffer,
            Vector4f fogColor,
            boolean renderSky,
            boolean hasPostEffects,
            CallbackInfo ci) {
        ClientFrameLifecycleBridge.onAfterFrameGraphExecute();
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void voxelc$onLevelRendererClose(CallbackInfo ci) {
        ClientFrameLifecycleBridge.onRendererClose();
    }
}
