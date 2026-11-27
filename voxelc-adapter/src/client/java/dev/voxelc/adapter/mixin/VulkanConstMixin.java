package dev.voxelc.adapter.mixin;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.voxelc.adapter.port.VulkanBackendPort;
import org.lwjgl.vulkan.VK10;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Appends {@code VK_IMAGE_USAGE_STORAGE_BIT} whenever Renderpearl textures are created with
 * VoxelC's custom usage bit ({@link VulkanBackendPort#CUSTOM_STORAGE_IMAGE_USAGE_BIT}, Spec Section 3.7).
 */
@Mixin(value = VulkanConst.class, remap = false)
public abstract class VulkanConstMixin {

    @Inject(method = "textureUsageToVk", at = @At("RETURN"), cancellable = true)
    private static void voxelc$appendStorageUsageBit(
            int usage,
            GpuFormat format,
            CallbackInfoReturnable<Integer> cir
    ) {
        if ((usage & VulkanBackendPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT) != 0) {
            cir.setReturnValue(cir.getReturnValueI() | VK10.VK_IMAGE_USAGE_STORAGE_BIT);
        }
    }
}
