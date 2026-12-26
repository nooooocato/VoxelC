package dev.voxelc.adapter.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.adapter.ClientFrameLifecycleBridge;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Intercepts {@link RenderTypeFeatureRenderer#getVertexBuilder(RenderType)} during 3D world
 * preparation to capture entities, mobs, block entities, items, flames, shadows, and moving blocks
 * into VoxelC Stream 2.
 */
@Mixin(RenderTypeFeatureRenderer.class)
public abstract class RenderTypeFeatureRendererMixin<Submit extends SubmitNode> {

    @Inject(method = "getVertexBuilder", at = @At("HEAD"), cancellable = true)
    private void voxelc$onGetVertexBuilderHead(
            RenderType renderType, CallbackInfoReturnable<VertexConsumer> cir) {
        VertexConsumer captured =
                ClientFrameLifecycleBridge.tryCaptureSuppressed(
                        (FeatureRenderer<?>) (Object) this, renderType);
        if (captured != null) {
            cir.setReturnValue(captured);
        }
    }

    @Inject(method = "getVertexBuilder", at = @At("RETURN"), cancellable = true)
    private void voxelc$onGetVertexBuilderReturn(
            RenderType renderType, CallbackInfoReturnable<VertexConsumer> cir) {
        VertexConsumer original = cir.getReturnValue();
        VertexConsumer wrapped =
                ClientFrameLifecycleBridge.wrapTeeIfActive(
                        (FeatureRenderer<?>) (Object) this, renderType, original);
        if (wrapped != original) {
            cir.setReturnValue(wrapped);
        }
    }

    @Inject(method = "prepareGroup", at = @At("RETURN"))
    private void voxelc$onPrepareGroupReturn(
            FeatureFrameContext context,
            List<Submit> submits,
            boolean strictlyOrdered,
            CallbackInfo ci) {
        ClientFrameLifecycleBridge.flushDynamicBatch();
    }
}
