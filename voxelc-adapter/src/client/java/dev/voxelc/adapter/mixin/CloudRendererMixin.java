package dev.voxelc.adapter.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses Vanilla {@link CloudRenderer} draws when VoxelC's GPU {@code ENV_SKY_CLOUDS} pass is active.
 */
@Mixin(CloudRenderer.class)
public abstract class CloudRendererMixin {

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void voxelc$onRenderHead(
            CloudStatus status,
            RenderPass renderPass,
            CallbackInfo ci
    ) {
        if (ClientFrameLifecycleBridge.isVanillaCloudsSuppressed()) {
            ci.cancel();
        }
    }

    @Inject(method = "renderOit", at = @At("HEAD"), cancellable = true)
    private void voxelc$onRenderOitHead(
            CloudStatus status,
            OitStage stage,
            GpuTextureView depthView,
            OitRenderPassProvider.Parameters params,
            CallbackInfo ci
    ) {
        if (ClientFrameLifecycleBridge.isVanillaCloudsSuppressed()) {
            ci.cancel();
        }
    }
}
