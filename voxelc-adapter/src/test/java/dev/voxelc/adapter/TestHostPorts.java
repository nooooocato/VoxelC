package dev.voxelc.adapter;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.api.host.HostGraphicsPort;
import java.util.Set;

/**
 * Shared headless test doubles for {@link HostGraphicsPort} and {@link VoxelCControlController.ClientRuntimeHooks}.
 */
public final class TestHostPorts {

    private TestHostPorts() {
    }

    public static VoxelCControlController.ClientRuntimeHooks noopHooks() {
        return new VoxelCControlController.ClientRuntimeHooks() {
            @Override
            public boolean rebuildSections() {
                return true;
            }

            @Override
            public boolean reloadShadersImmediate() {
                return true;
            }

            @Override
            public boolean queueShaderReloadNextFrame() {
                return true;
            }
        };
    }

    public static HostGraphicsPort fakeGraphicsPort(
            boolean vulkanActive,
            boolean int64Atomics,
            long deviceHandle,
            long commandBufferHandle
    ) {
        return new HostGraphicsPort() {
            @Override
            public boolean isVulkanBackendActive() {
                return vulkanActive;
            }

            @Override
            public long physicalDeviceHandle() {
                return deviceHandle != 0L ? deviceHandle + 1L : 0L;
            }

            @Override
            public long deviceHandle() {
                return deviceHandle;
            }

            @Override
            public long currentCommandBufferHandle() {
                return commandBufferHandle;
            }

            @Override
            public Set<String> enabledFeatures() {
                return int64Atomics ? Set.of("shaderInt64", "shaderBufferInt64Atomics") : Set.of();
            }

            @Override
            public boolean isBufferInt64AtomicsEnabled() {
                return int64Atomics;
            }

            @Override
            public boolean isSharedInt64AtomicsEnabled() {
                return false;
            }

            @Override
            public boolean isBindlessTexturesEnabled() {
                return false;
            }

            @Override
            public boolean isSubgroupSizeControlEnabled() {
                return false;
            }
        };
    }
}
