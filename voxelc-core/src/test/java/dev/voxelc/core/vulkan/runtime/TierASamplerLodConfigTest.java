package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.testutil.RecordingBindlessBackend;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Verifies Tier A {@code VkSampler} wiring for {@code mipLodBias} and {@code maxAnisotropy},
 * zero-reupload live sampler refresh, 3-frame deferred sampler retirement, and feature-gated
 * anisotropy clamping.
 */
final class TierASamplerLodConfigTest {

    private record SamplerCreation(
            int mipLevels, float mipLodBias, int maxAnisotropy, long handle) {}

    @Test
    void samplerRefreshReplacesLiveSamplersWithoutRecreatingPoolImagesAndRetiresAfterThreeFrames() {
        List<SamplerCreation> createdSamplers = new ArrayList<>();
        List<Long> destroyedSamplers = new ArrayList<>();
        int[] imageCreateCount = new int[1];
        long[] nextHandle = {100L};

        VulkanTierAArrayBackend.VulkanOps spyOps =
                new VulkanTierAArrayBackend.VulkanOps() {
                    @Override
                    public VulkanTierAArrayBackend.ImageAndView createArrayImageAndView(
                            TierATextureArrayPoolManager.PoolKey key,
                            int mipLevels,
                            int layerCapacity) {
                        imageCreateCount[0]++;
                        long h = nextHandle[0]++;
                        return new VulkanTierAArrayBackend.ImageAndView(h, h + 1000L, h + 2000L);
                    }

                    @Override
                    public long createArraySampler(
                            int mipLevels, float mipLodBias, int maxAnisotropy) {
                        long h = nextHandle[0]++;
                        createdSamplers.add(
                                new SamplerCreation(mipLevels, mipLodBias, maxAnisotropy, h));
                        return h;
                    }

                    @Override
                    public void destroyImageAndView(long image, long allocation, long imageView) {}

                    @Override
                    public void destroySampler(long sampler) {
                        destroyedSamplers.add(sampler);
                    }

                    @Override
                    public VulkanTierAArrayBackend.StagingAllocation stageCoalescedBytes(
                            List<VulkanTierAArrayBackend.StagedUploadRegion> regions,
                            int totalBytes) {
                        return new VulkanTierAArrayBackend.StagingAllocation(1L, () -> {});
                    }

                    @Override
                    public void recordCopyArrayLayers(
                            Object cmd, long s, long d, int w, int h, int m, int l) {}

                    @Override
                    public void recordSingleSubresourceUpload(
                            Object cmd, long img, int l, int m, int w, int h, long sb, long off) {}

                    @Override
                    public void recordBatchedUploads(
                            Object cmd,
                            long sb,
                            List<VulkanTierAArrayBackend.StagedUploadRegion> r) {}
                };

        RecordingBindlessBackend bindlessBackend = new RecordingBindlessBackend();
        BindlessTextureRegistry bindlessRegistry = new BindlessTextureRegistry(bindlessBackend);
        try (VulkanTierAArrayBackend backend = new VulkanTierAArrayBackend(spyOps)) {
            assertTrue(backend.configureSampler(-0.25f, 4));
            assertFalse(
                    backend.configureSampler(-0.25f, 4),
                    "Identical sampler params must be a no-op");

            TierATextureArrayPoolManager mgr =
                    new TierATextureArrayPoolManager(bindlessRegistry, backend);
            mgr.allocateLayers(
                    TierATextureArrayPoolManager.PoolKind.COLOR,
                    16,
                    16,
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    1);
            backend.flushPendingOperationsInternal("cmd", 0L);

            assertEquals(1, imageCreateCount[0]);
            assertEquals(1, createdSamplers.size());
            assertEquals(-0.25f, createdSamplers.getFirst().mipLodBias(), 1e-6f);
            assertEquals(4, createdSamplers.getFirst().maxAnisotropy());
            long firstSampler = createdSamplers.getFirst().handle();

            // Update sampler config -> refreshes sampler in-place with ZERO pool image recreation
            assertTrue(backend.configureSampler(-0.75f, 8));
            int refreshed = mgr.refreshAllPoolSamplers(10L);
            backend.flushPendingOperationsInternal("cmd", 10L);

            assertEquals(1, refreshed);
            assertEquals(
                    1,
                    imageCreateCount[0],
                    "Sampler refresh must NOT recreate VkImage / re-encode KTX2");
            assertEquals(2, createdSamplers.size());
            assertEquals(-0.75f, createdSamplers.get(1).mipLodBias(), 1e-6f);
            assertEquals(8, createdSamplers.get(1).maxAnisotropy());
            assertNotEquals(firstSampler, createdSamplers.get(1).handle());
            assertEquals(
                    2,
                    bindlessBackend.colorPoolUpdates().size(),
                    "Set 2 descriptor must republish new sampler");
            assertEquals(
                    createdSamplers.get(1).handle(),
                    bindlessBackend.colorPoolUpdates().get(1).samplerHandle());

            // Old sampler stays alive during 3-frame in-flight window, destroyed at frame 10 + 3 =
            // 13
            backend.flushPendingOperationsInternal("cmd", 12L);
            assertTrue(destroyedSamplers.isEmpty());
            backend.flushPendingOperationsInternal("cmd", 13L);
            assertEquals(List.of(firstSampler), destroyedSamplers);
        }
    }

    @Test
    void liveTierAVulkanOpsGatesAnisotropyOnDeviceFeatureAndLimit() {
        assertEquals(1.0f, LiveTierAVulkanOps.resolveEffectiveAnisotropy(16, 16.0f, false), 1e-6f);
        assertEquals(1.0f, LiveTierAVulkanOps.resolveEffectiveAnisotropy(1, 16.0f, true), 1e-6f);
        assertEquals(4.0f, LiveTierAVulkanOps.resolveEffectiveAnisotropy(8, 4.0f, true), 1e-6f);
        assertEquals(16.0f, LiveTierAVulkanOps.resolveEffectiveAnisotropy(32, 16.0f, true), 1e-6f);
    }
}
