package dev.voxelc.api.host;

import dev.voxelc.api.DebugViewMode;
import java.util.Objects;
import java.util.Set;

/**
 * Pure JDK 25 host graphics backend port exposing native Vulkan handles as primitive {@code long}s,
 * enabled feature capabilities, bindless sampler/image handles, and resolve-target lifecycle.
 *
 * <p>LWJGL-typed dispatchable handle wrappers ({@code VkDevice}, {@code VkPhysicalDevice}, {@code
 * VkCommandBuffer} preserving full extension {@code VKCapabilities}) extend this contract in {@code
 * voxelc-core} via {@code VulkanHostGraphicsPort}.
 */
public interface HostGraphicsPort extends AutoCloseable {

    /** Custom host image usage bit requesting {@code VK_IMAGE_USAGE_STORAGE_BIT} in Renderpearl. */
    int CUSTOM_STORAGE_IMAGE_USAGE_BIT = 1 << 8;

    /**
     * Immutable pair of native Vulkan {@code VkImageView} and {@code VkSampler} handles.
     *
     * @param imageViewHandle native {@code VkImageView} handle ({@code 0L} when unavailable)
     * @param samplerHandle native {@code VkSampler} handle ({@code 0L} when unavailable)
     */
    record SamplerImageHandles(long imageViewHandle, long samplerHandle) {
        /** Unbound / unavailable handle pair. */
        public static final SamplerImageHandles INVALID = new SamplerImageHandles(0L, 0L);

        /**
         * @return {@code true} when both view and sampler handles are non-zero.
         */
        public boolean isValid() {
            return imageViewHandle != 0L && samplerHandle != 0L;
        }
    }

    /**
     * Pure JDK descriptor of the host resolve color/depth image targets for a given viewport.
     *
     * @param colorImageHandle native {@code VkImage} color target handle
     * @param colorImageViewHandle native {@code VkImageView} color target handle
     * @param depthImageHandle native {@code VkImage} depth target handle
     * @param depthImageViewHandle native {@code VkImageView} depth target handle
     * @param width target width in pixels ({@code >= 0})
     * @param height target height in pixels ({@code >= 0})
     * @param directWriteColor {@code true} when compute shaders write directly to the host color
     *     image
     * @param directWriteDepth {@code true} when compute shaders write directly to the host depth
     *     image
     */
    record HostResolveTargetDesc(
            long colorImageHandle,
            long colorImageViewHandle,
            long depthImageHandle,
            long depthImageViewHandle,
            int width,
            int height,
            boolean directWriteColor,
            boolean directWriteDepth) {
        /** Empty / unallocated resolve target descriptor. */
        public static final HostResolveTargetDesc EMPTY =
                new HostResolveTargetDesc(0L, 0L, 0L, 0L, 0, 0, false, false);

        public HostResolveTargetDesc {
            if (width < 0 || height < 0) {
                throw new IllegalArgumentException(
                        "Resolve target dimensions must be >= 0: " + width + "x" + height);
            }
        }

        /**
         * @return {@code true} when dimensions are positive and color/depth image handles are
         *     non-zero.
         */
        public boolean isValid() {
            return width > 0
                    && height > 0
                    && colorImageHandle != 0L
                    && colorImageViewHandle != 0L
                    && depthImageHandle != 0L
                    && depthImageViewHandle != 0L;
        }
    }

    /**
     * Pure JDK primitive-array camera/projection matrix snapshot avoiding JOML leakage into {@code
     * voxelc-api}.
     *
     * @param viewProjColumnMajor16 16-element column-major view-projection matrix
     * @param camRelViewProjColumnMajor16 16-element column-major camera-relative view-projection
     *     matrix
     * @param hudProjectionColumnMajor16 16-element column-major HUD/hand projection matrix
     * @param camPosX world camera X
     * @param camPosY world camera Y
     * @param camPosZ world camera Z
     */
    record CameraMatricesSnapshot(
            float[] viewProjColumnMajor16,
            float[] camRelViewProjColumnMajor16,
            float[] hudProjectionColumnMajor16,
            double camPosX,
            double camPosY,
            double camPosZ) {
        public CameraMatricesSnapshot {
            viewProjColumnMajor16 = requireMatrix16("viewProjColumnMajor16", viewProjColumnMajor16);
            camRelViewProjColumnMajor16 =
                    requireMatrix16("camRelViewProjColumnMajor16", camRelViewProjColumnMajor16);
            hudProjectionColumnMajor16 =
                    requireMatrix16("hudProjectionColumnMajor16", hudProjectionColumnMajor16);
        }

        private static float[] requireMatrix16(String name, float[] m) {
            Objects.requireNonNull(m, name);
            if (m.length != 16) {
                throw new IllegalArgumentException(name + " must have length 16, got " + m.length);
            }
            return m.clone();
        }

        @Override
        public float[] viewProjColumnMajor16() {
            return viewProjColumnMajor16.clone();
        }

        @Override
        public float[] camRelViewProjColumnMajor16() {
            return camRelViewProjColumnMajor16.clone();
        }

        @Override
        public float[] hudProjectionColumnMajor16() {
            return hudProjectionColumnMajor16.clone();
        }
    }

    /**
     * @return {@code true} when the active host graphics backend is Vulkan.
     */
    boolean isVulkanBackendActive();

    /**
     * @return native {@code VkPhysicalDevice} handle, or {@code 0L} when unavailable.
     */
    long physicalDeviceHandle();

    /**
     * @return native {@code VkDevice} handle, or {@code 0L} when unavailable.
     */
    long deviceHandle();

    /**
     * @return active frame {@code VkCommandBuffer} handle, or {@code 0L} outside recording.
     */
    long currentCommandBufferHandle();

    /**
     * @return immutable set of enabled Vulkan/host feature identifiers.
     */
    Set<String> enabledFeatures();

    /**
     * @return {@code true} when mandatory {@code shaderInt64} + {@code shaderBufferInt64Atomics}
     *     are enabled.
     */
    boolean isBufferInt64AtomicsEnabled();

    /**
     * @return {@code true} when optional {@code shaderSharedInt64Atomics} is enabled.
     */
    boolean isSharedInt64AtomicsEnabled();

    /**
     * @return {@code true} when Vulkan 1.2 bindless descriptor indexing is enabled.
     */
    boolean isBindlessTexturesEnabled();

    /**
     * @return {@code true} when subgroup size control is enabled.
     */
    boolean isSubgroupSizeControlEnabled();

    /**
     * @return active block atlas {@code (VkImageView, VkSampler)} handles.
     */
    default SamplerImageHandles blockAtlasHandles() {
        return SamplerImageHandles.INVALID;
    }

    /**
     * @return active lightmap {@code (VkImageView, VkSampler)} handles.
     */
    default SamplerImageHandles lightmapHandles() {
        return SamplerImageHandles.INVALID;
    }

    /**
     * @return descriptor of the currently allocated host resolve targets.
     */
    default HostResolveTargetDesc activeResolveTarget() {
        return HostResolveTargetDesc.EMPTY;
    }

    /**
     * Ensures host resolve targets are allocated for {@code width x height}.
     *
     * @param width viewport width in pixels
     * @param height viewport height in pixels
     * @param diffCompareActive whether F10 diff-compare target is required
     * @param frameIndex monotonic frame index for deferred retirement
     */
    default void ensureResolveTargets(
            int width, int height, boolean diffCompareActive, long frameIndex) {}

    /** Ensures fullscreen resolve graphics pipelines are compiled from GLSL sources. */
    default void ensureResolvePipelines(
            String vertexGlsl, String overlayFragGlsl, String depthFragGlsl, String diffFragGlsl) {}

    /**
     * Resolves the world compute output onto the host's main render target.
     *
     * @param mode active view mode
     * @param diffCompare whether F10 diff-compare mode is active
     */
    default void resolveWorldToMainTarget(DebugViewMode mode, boolean diffCompare) {}

    /**
     * Resolves the First-Person Hand sub-frame output onto the host's main render target.
     *
     * @param mode active view mode
     * @param diffCompare whether F10 diff-compare mode is active
     */
    default void resolveHandToMainTarget(DebugViewMode mode, boolean diffCompare) {
        resolveWorldToMainTarget(mode, diffCompare);
    }

    @Override
    default void close() {}
}
