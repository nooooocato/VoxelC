package dev.voxelc.adapter.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Cancels vanilla terrain group drawing in {@link ChunkSectionsToRender#renderGroup} whenever
 * VoxelC vanilla suppression is effective and VoxelC has live resident sections ready.
 */
@Mixin(ChunkSectionsToRender.class)
public abstract class ChunkSectionsToRenderMixin {

    @Inject(method = "renderGroup", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressVanillaTerrainGroup(
            ChunkSectionLayerGroup group,
            RenderPass renderPass,
            GpuSampler sampler,
            GpuTextureView lightmap,
            boolean useOutline,
            CallbackInfo ci
    ) {
        if (ClientFrameLifecycleBridge.isVanillaTerrainRenderSuppressed()) {
            ci.cancel();
        }
    }

    @Inject(method = "renderOit", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressVanillaTerrainOit(
            GpuSampler sampler,
            OitStage stage,
            OitRenderPassProvider.Parameters params,
            GpuTextureView lightmap,
            GpuTextureView depth,
            CallbackInfo ci
    ) {
        if (ClientFrameLifecycleBridge.isVanillaTerrainRenderSuppressed()) {
            ci.cancel();
        }
    }
}
