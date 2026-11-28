package dev.voxelc.adapter.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voxelc.adapter.dynamic.Stream2FeatureCapture;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts {@link QuadParticleFeatureRenderer#prepareGroup} and
 * {@link QuadParticleFeatureRenderer#executeGroup} during 3D world rendering to capture all quad
 * particles into VoxelC Stream 2 and cleanly skip suppressed vanilla draws.
 */
@Mixin(QuadParticleFeatureRenderer.class)
public abstract class QuadParticleFeatureRendererMixin {

    @Shadow
    @Final
    private List<?> groups;

    @Inject(method = "prepareGroup", at = @At("HEAD"), cancellable = true)
    private void voxelc$onPrepareParticles(
            FeatureFrameContext context,
            List<QuadParticleFeatureRenderer.Submit> submits,
            boolean strictlyOrdered,
            CallbackInfo ci) {
        if (Stream2FeatureCapture.captureParticles(submits)) {
            if (submits != null && !submits.isEmpty()) {
                this.groups.add(null);
            }
            ci.cancel();
        }
    }

    @Inject(method = "executeGroup", at = @At("HEAD"), cancellable = true)
    private void voxelc$onExecuteParticles(
            FeatureFrameContext context,
            OitStage oitStage,
            RenderPass renderPass,
            int groupIndex,
            List<QuadParticleFeatureRenderer.Submit> submits,
            boolean strictlyOrdered,
            CallbackInfo ci) {
        if (groupIndex < 0 || groupIndex >= this.groups.size() || this.groups.get(groupIndex) == null) {
            ci.cancel();
        }
    }
}
