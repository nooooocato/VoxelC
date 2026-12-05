package dev.voxelc.adapter.mixin.accessor;

import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the underlying {@link GpuDeviceBackend} from Renderpearl's {@link FrontendGpuDevice}.
 */
@Mixin(value = FrontendGpuDevice.class, remap = false)
public interface FrontendGpuDeviceAccessor {

    /**
     * Returns the active Renderpearl backend (e.g. {@code VulkanDevice} or OpenGL backend).
     *
     * @return backend device implementation
     */
    @Accessor("backend")
    GpuDeviceBackend voxelc$getBackend();
}
