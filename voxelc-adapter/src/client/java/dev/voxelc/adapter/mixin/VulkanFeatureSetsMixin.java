package dev.voxelc.adapter.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.voxelc.adapter.backend.vulkan.VoxelCFeatureSets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Registers VoxelC's optional {@link FeatureSet}s into Renderpearl's {@link
 * VulkanFeatureSets#optionalFeatureSets()} so {@code shaderInt64}, {@code
 * shaderBufferInt64Atomics}, and optional compute features are requested during Vulkan logical
 * device creation (Spec Section 3.7).
 */
@Mixin(value = VulkanFeatureSets.class, remap = false)
public abstract class VulkanFeatureSetsMixin {

    @Inject(method = "optionalFeatureSets", at = @At("RETURN"), cancellable = true)
    private static void voxelc$appendOptionalFeatureSets(
            CallbackInfoReturnable<Set<FeatureSet>> cir) {
        Set<FeatureSet> merged = new LinkedHashSet<>(cir.getReturnValue());
        merged.addAll(VoxelCFeatureSets.allOptionalFeatureSets());
        cir.setReturnValue(Collections.unmodifiableSet(merged));
    }
}
