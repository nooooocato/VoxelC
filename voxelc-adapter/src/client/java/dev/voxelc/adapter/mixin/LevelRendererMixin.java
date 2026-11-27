package dev.voxelc.adapter.mixin;

import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.voxelc.adapter.VoxelCClientMod;
import net.minecraft.client.renderer.LevelRenderer;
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
        VoxelCClientMod.onLevelRenderFrame();
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void voxelc$onLevelRendererClose(CallbackInfo ci) {
        VoxelCClientMod.onRendererClose();
    }
}
