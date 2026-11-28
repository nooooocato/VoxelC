package dev.voxelc.adapter.mixin;

import dev.voxelc.adapter.dynamic.Stream2FeatureCapture;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts {@link QuadParticleFeatureRenderer#prepareGroup} during 3D world preparation to
 * capture all quad particles into VoxelC Stream 2.
 */
@Mixin(QuadParticleFeatureRenderer.class)
public abstract class QuadParticleFeatureRendererMixin {

    @Inject(method = "prepareGroup", at = @At("HEAD"), cancellable = true)
    private void voxelc$onPrepareParticles(
            FeatureFrameContext context,
            List<QuadParticleFeatureRenderer.Submit> submits,
            boolean strictlyOrdered,
            CallbackInfo ci) {
        if (Stream2FeatureCapture.captureParticles(submits)) {
            ci.cancel();
        }
    }
}
