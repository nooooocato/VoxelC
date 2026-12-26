package dev.voxelc.core.material;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.testutil.RecordingBindlessBackend;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Verifies cross-platform {@link GpuTextureFormatNegotiator} target selection and {@link
 * TierATextureArrayPoolManager} dynamic pool creation, contiguous animation allocation, pool
 * growth, free-span reuse, and 64-pool capacity guards.
 */
final class TierAPoolAndFormatNegotiatorTest {

    @Test
    void negotiatesDesktopMobileAndUncompressedFormatsCorrectly() {
        GpuTextureFormatNegotiator desktop =
                new GpuTextureFormatNegotiator(
                        new GpuTextureFormatNegotiator.CompressionCapabilities(
                                true, false, false, false));
        assertEquals(
                VK10.VK_FORMAT_BC7_SRGB_BLOCK,
                desktop.negotiateColorFormat(SpriteCompressionProfile.UASTC));
        assertEquals(
                VK10.VK_FORMAT_BC7_SRGB_BLOCK,
                desktop.negotiateColorFormat(SpriteCompressionProfile.ETC1S));
        assertEquals(
                VK10.VK_FORMAT_R8G8B8A8_SRGB,
                desktop.negotiateColorFormat(SpriteCompressionProfile.LOSSLESS));
        assertEquals(
                VK10.VK_FORMAT_BC4_UNORM_BLOCK,
                desktop.negotiateAlphaFormat(SpriteCompressionProfile.UASTC));
        assertEquals(
                VK10.VK_FORMAT_R8_UNORM,
                desktop.negotiateAlphaFormat(SpriteCompressionProfile.LOSSLESS));

        GpuTextureFormatNegotiator mobileAstcEtc =
                new GpuTextureFormatNegotiator(
                        new GpuTextureFormatNegotiator.CompressionCapabilities(
                                false, true, true, true));
        assertEquals(
                VK10.VK_FORMAT_ASTC_4x4_SRGB_BLOCK,
                mobileAstcEtc.negotiateColorFormat(SpriteCompressionProfile.UASTC));
        assertEquals(
                VK10.VK_FORMAT_EAC_R11_UNORM_BLOCK,
                mobileAstcEtc.negotiateAlphaFormat(SpriteCompressionProfile.UASTC));
        assertEquals(
                VK10.VK_FORMAT_R8G8B8A8_SRGB,
                mobileAstcEtc.negotiateColorFormat(SpriteCompressionProfile.LOSSLESS));

        GpuTextureFormatNegotiator mobileAstcOnly =
                new GpuTextureFormatNegotiator(
                        new GpuTextureFormatNegotiator.CompressionCapabilities(
                                false, true, false, true));
        assertEquals(
                VK10.VK_FORMAT_ASTC_4x4_UNORM_BLOCK,
                mobileAstcOnly.negotiateAlphaFormat(SpriteCompressionProfile.UASTC));

        GpuTextureFormatNegotiator mobileEtc2Only =
                new GpuTextureFormatNegotiator(
                        new GpuTextureFormatNegotiator.CompressionCapabilities(
                                false, false, true, true));
        assertEquals(
                VK10.VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK,
                mobileEtc2Only.negotiateColorFormat(SpriteCompressionProfile.ETC1S));
        assertEquals(
                VK10.VK_FORMAT_EAC_R11_UNORM_BLOCK,
                mobileEtc2Only.negotiateAlphaFormat(SpriteCompressionProfile.ETC1S));

        GpuTextureFormatNegotiator uncompressed =
                new GpuTextureFormatNegotiator(
                        new GpuTextureFormatNegotiator.CompressionCapabilities(
                                false, false, false, false));
        assertEquals(
                VK10.VK_FORMAT_R8G8B8A8_SRGB,
                uncompressed.negotiateColorFormat(SpriteCompressionProfile.UASTC));
        assertEquals(
                VK10.VK_FORMAT_R8_UNORM,
                uncompressed.negotiateAlphaFormat(SpriteCompressionProfile.UASTC));

        // Verify fromDevice factory picks TBDR vs IMR automatically.
        VulkanPhysicalDeviceInfo tbdrDevice =
                VulkanPhysicalDeviceInfo.builder()
                        .deviceName("Adreno")
                        .vendorId(0x5143)
                        .deviceType(VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU)
                        .apiVersion(VK10.VK_MAKE_API_VERSION(0, 1, 3, 0))
                        .maxComputeSharedMemorySize(32768)
                        .maxComputeWorkGroupInvocations(1024)
                        .subgroupSize(64)
                        .minSubgroupSize(64)
                        .maxSubgroupSize(64)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .bindlessTextures(true)
                        .shaderFloat16(true)
                        .r32SfloatStorageImage(true)
                        .textureCompressionASTC_LDR(true)
                        .textureCompressionETC2(true)
                        .build();
        GpuTextureFormatNegotiator fromTbdr =
                GpuTextureFormatNegotiator.fromDevice(tbdrDevice, GpuArchitectureTier.TBDR);
        assertEquals(
                VK10.VK_FORMAT_ASTC_4x4_SRGB_BLOCK,
                fromTbdr.negotiateColorFormat(SpriteCompressionProfile.UASTC));
        assertEquals(
                VK10.VK_FORMAT_ASTC_4x4_UNORM_BLOCK,
                fromTbdr.negotiateLdrColorFormat(SpriteCompressionProfile.UASTC));
        assertEquals(
                VK10.VK_FORMAT_EAC_R11_UNORM_BLOCK,
                fromTbdr.negotiateAlphaFormat(SpriteCompressionProfile.UASTC));

        // Verify sRGB -> UNORM mapping for LDR vanilla-parity pools preserves block byte size.
        assertEquals(
                VK10.VK_FORMAT_BC7_UNORM_BLOCK,
                GpuTextureFormatNegotiator.toUnormColorFormat(VK10.VK_FORMAT_BC7_SRGB_BLOCK));
        assertEquals(
                VK10.VK_FORMAT_R8G8B8A8_UNORM,
                GpuTextureFormatNegotiator.toUnormColorFormat(VK10.VK_FORMAT_R8G8B8A8_SRGB));
        assertEquals(
                VK10.VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK,
                GpuTextureFormatNegotiator.toUnormColorFormat(
                        VK10.VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK));
        assertEquals(
                256,
                GpuTextureFormatNegotiator.mipByteSize(VK10.VK_FORMAT_BC7_UNORM_BLOCK, 16, 16));
    }

    @Test
    void computesMipLevelsAndBlockCompressedByteSizes() {
        assertEquals(1, GpuTextureFormatNegotiator.mipLevelsFor(1, 1));
        assertEquals(5, GpuTextureFormatNegotiator.mipLevelsFor(16, 16));
        assertEquals(11, GpuTextureFormatNegotiator.mipLevelsFor(1024, 1024));

        // 16x16 BC7 = 4x4 blocks * 16B = 256B; 1x1 BC7 = 1 block * 16B = 16B.
        assertEquals(
                256, GpuTextureFormatNegotiator.mipByteSize(VK10.VK_FORMAT_BC7_SRGB_BLOCK, 16, 16));
        assertEquals(
                16, GpuTextureFormatNegotiator.mipByteSize(VK10.VK_FORMAT_BC7_SRGB_BLOCK, 1, 1));
        // 16x16 BC4 = 4x4 blocks * 8B = 128B; 2x2 BC4 = 1 block * 8B = 8B.
        assertEquals(
                128,
                GpuTextureFormatNegotiator.mipByteSize(VK10.VK_FORMAT_BC4_UNORM_BLOCK, 16, 16));
        assertEquals(
                8, GpuTextureFormatNegotiator.mipByteSize(VK10.VK_FORMAT_BC4_UNORM_BLOCK, 2, 2));
        // Uncompressed RGBA8 / R8.
        assertEquals(
                1024, GpuTextureFormatNegotiator.mipByteSize(VK10.VK_FORMAT_R8G8B8A8_SRGB, 16, 16));
        assertEquals(256, GpuTextureFormatNegotiator.mipByteSize(VK10.VK_FORMAT_R8_UNORM, 16, 16));
    }

    @Test
    void poolManagerAllocatesContiguousAnimLayersGrowsReusesAndGuards64PoolCap() {
        RecordingBindlessBackend bindlessBackend = new RecordingBindlessBackend();
        BindlessTextureRegistry bindless = new BindlessTextureRegistry(bindlessBackend);
        FakeTierABackend arrayBackend = new FakeTierABackend();
        TierATextureArrayPoolManager manager =
                new TierATextureArrayPoolManager(bindless, arrayBackend, 4, 64);

        // Allocate static 1-layer and animated 3-layer sprites in same 16x16 RGBA8 color pool.
        TierATextureArrayPoolManager.LayerAllocation stone =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_R8G8B8A8_SRGB,
                        1);
        TierATextureArrayPoolManager.LayerAllocation water =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_R8G8B8A8_SRGB,
                        3);

        assertEquals(0, stone.poolId());
        assertEquals(0, stone.baseLayer());
        assertEquals(0, water.poolId());
        assertEquals(1, water.baseLayer());
        assertEquals(3, water.layerCount());
        assertEquals(PackedTextureHandle.tierA(0, 1), water.textureHandle());
        assertFalse(water.textureHandle().isTierB());
        assertEquals(1, bindless.activeColorPoolCount());
        assertEquals(1, bindlessBackend.colorPoolUpdates().size());

        // 5th layer triggers geometric growth (4 -> 8) and updates bindless descriptor with new
        // view.
        TierATextureArrayPoolManager.LayerAllocation lava =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_R8G8B8A8_SRGB,
                        4);
        assertEquals(0, lava.poolId());
        assertEquals(4, lava.baseLayer());
        assertEquals(1, arrayBackend.growCalls.size());
        assertEquals(8, arrayBackend.growCalls.getFirst());
        assertEquals(2, bindlessBackend.colorPoolUpdates().size());
        assertNotEquals(
                bindlessBackend.colorPoolUpdates().getFirst().imageViewHandle(),
                bindlessBackend.colorPoolUpdates().get(1).imageViewHandle());

        // Release water [1..3] and verify a 2-layer allocation reuses the freed contiguous span.
        manager.releaseLayers(TierATextureArrayPoolManager.PoolKind.COLOR, water);
        TierATextureArrayPoolManager.LayerAllocation fire =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_R8G8B8A8_SRGB,
                        2);
        assertEquals(0, fire.poolId());
        assertEquals(1, fire.baseLayer());

        // Alpha pools occupy independent binding=2 pool IDs starting at 0.
        TierATextureArrayPoolManager.LayerAllocation leavesAlpha =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.ALPHA,
                        128,
                        128,
                        VK10.VK_FORMAT_BC4_UNORM_BLOCK,
                        1);
        assertEquals(0, leavesAlpha.poolId());
        assertEquals(1, bindless.activeAlphaPoolCount());
        assertEquals(1, bindlessBackend.alphaPoolUpdates().size());

        // Exhaust remaining 63 color pools (64 total distinct keys); 65th must fail safely.
        for (int i = 1; i < BindlessTextureRegistry.MAX_TIER_A_POOLS; i++) {
            Optional<TierATextureArrayPoolManager.LayerAllocation> alloc =
                    manager.tryAllocateLayers(
                            TierATextureArrayPoolManager.PoolKind.COLOR,
                            16 + i,
                            16,
                            VK10.VK_FORMAT_R8G8B8A8_SRGB,
                            1);
            assertTrue(alloc.isPresent());
            assertEquals(i, alloc.get().poolId());
        }
        assertTrue(
                manager.tryAllocateLayers(
                                TierATextureArrayPoolManager.PoolKind.COLOR,
                                512,
                                512,
                                VK10.VK_FORMAT_BC7_SRGB_BLOCK,
                                1)
                        .isEmpty());
        assertThrows(
                IllegalStateException.class,
                () ->
                        manager.allocateLayers(
                                TierATextureArrayPoolManager.PoolKind.COLOR,
                                512,
                                512,
                                VK10.VK_FORMAT_BC7_SRGB_BLOCK,
                                1));

        // Resource reload retires all pools cleanly.
        manager.resetOnResourceReload(100L);
        assertEquals(0, manager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));
        assertEquals(0, manager.poolCount(TierATextureArrayPoolManager.PoolKind.ALPHA));
        assertTrue(arrayBackend.retiredCount >= 65);
    }

    @Test
    void spillsPastTwoThousandFortyEightLayersAcrossPoolIdsAndRetiresAllSpilledPools() {
        RecordingBindlessBackend bindlessBackend = new RecordingBindlessBackend();
        BindlessTextureRegistry bindless = new BindlessTextureRegistry(bindlessBackend);
        FakeTierABackend arrayBackend = new FakeTierABackend();
        TierATextureArrayPoolManager manager =
                new TierATextureArrayPoolManager(bindless, arrayBackend);

        // Fill poolId=0 to exactly 2,048 layers (32 x 64-layer spans).
        for (int i = 0; i < 32; i++) {
            TierATextureArrayPoolManager.LayerAllocation alloc =
                    manager.allocateLayers(
                            TierATextureArrayPoolManager.PoolKind.COLOR,
                            16,
                            16,
                            VK10.VK_FORMAT_BC7_UNORM_BLOCK,
                            64);
            assertEquals(0, alloc.poolId());
            assertEquals(i * 64, alloc.baseLayer());
        }
        assertEquals(1, manager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));

        // 2,049th layer must spill seamlessly to poolId=1, baseLayer=0 instead of returning empty!
        TierATextureArrayPoolManager.LayerAllocation spilled =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_BC7_UNORM_BLOCK,
                        1);
        assertEquals(1, spilled.poolId(), "Layer > 2,048 must spill to a new poolId");
        assertEquals(0, spilled.baseLayer());
        assertEquals(PackedTextureHandle.tierA(1, 0), spilled.textureHandle());
        assertEquals(2, manager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));

        int retiredBefore = arrayBackend.retiredCount;
        manager.resetOnResourceReload(50L);
        assertEquals(0, manager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));
        assertEquals(
                retiredBefore + 2,
                arrayBackend.retiredCount,
                "Resource reload must retire every spilled pool under the same PoolKey");
    }

    @Test
    void failedAlphaRollbackAtHighWaterShrinksHighWaterLeavingZeroUndefinedHoles() {
        RecordingBindlessBackend bindlessBackend = new RecordingBindlessBackend();
        BindlessTextureRegistry bindless = new BindlessTextureRegistry(bindlessBackend);
        FakeTierABackend arrayBackend = new FakeTierABackend();
        TierATextureArrayPoolManager manager =
                new TierATextureArrayPoolManager(bindless, arrayBackend, 4, 64);

        // Allocate layer 0 (uploaded), then allocate [1..3] and roll back before upload (failed
        // companion alpha).
        TierATextureArrayPoolManager.LayerAllocation first =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_BC7_UNORM_BLOCK,
                        1);
        TierATextureArrayPoolManager.LayerAllocation rolledBack =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_BC7_UNORM_BLOCK,
                        3);
        assertEquals(0, first.baseLayer());
        assertEquals(1, rolledBack.baseLayer());

        manager.releaseLayers(TierATextureArrayPoolManager.PoolKind.COLOR, rolledBack);

        // Next 4-layer allocation triggers growth (capacity 4 -> 8): copyLayerCount MUST be 1 (only
        // layer 0),
        // proving rolled-back unuploaded layers [1..3] are never treated as
        // SHADER_READ_ONLY_OPTIMAL < highWater!
        TierATextureArrayPoolManager.LayerAllocation next =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_BC7_UNORM_BLOCK,
                        4);
        assertEquals(0, next.poolId());
        assertEquals(1, next.baseLayer(), "Rolled-back tail must shrink highWaterLayer back to 1");
        assertEquals(
                1,
                arrayBackend.lastCopyLayerCount,
                "Growth copy must only copy initialized layers [0..1), leaving zero UNDEFINED holes");
    }

    @Test
    void setCurrentFrameIsSynchronizedConsistentWithSiblingMethods() throws NoSuchMethodException {
        int mods =
                TierATextureArrayPoolManager.class
                        .getMethod("setCurrentFrame", long.class)
                        .getModifiers();
        assertTrue(
                Modifier.isSynchronized(mods),
                "TierATextureArrayPoolManager.setCurrentFrame(long) must be synchronized matching sibling methods");
    }

    private static final class FakeTierABackend
            implements TierATextureArrayPoolManager.TierAArrayBackend {
        private final AtomicLong nextHandle = new AtomicLong(0x10_000L);
        final List<Integer> growCalls = new ArrayList<>();
        int lastCopyLayerCount = -1;
        int retiredCount;

        @Override
        public TierATextureArrayPoolManager.PoolGpuHandle createPool(
                TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
            return new TierATextureArrayPoolManager.PoolGpuHandle(
                    nextHandle.getAndIncrement(),
                    nextHandle.getAndIncrement(),
                    nextHandle.getAndIncrement(),
                    layerCapacity,
                    mipLevels);
        }

        @Override
        public TierATextureArrayPoolManager.PoolGpuHandle growAndCopyPool(
                TierATextureArrayPoolManager.PoolKey key,
                TierATextureArrayPoolManager.PoolGpuHandle oldPool,
                int newLayerCapacity,
                int copyLayerCount,
                long currentFrame) {
            growCalls.add(newLayerCapacity);
            lastCopyLayerCount = copyLayerCount;
            retiredCount++;
            return new TierATextureArrayPoolManager.PoolGpuHandle(
                    nextHandle.getAndIncrement(),
                    nextHandle.getAndIncrement(),
                    oldPool.samplerHandle(),
                    newLayerCapacity,
                    oldPool.mipLevels());
        }

        @Override
        public void retirePool(TierATextureArrayPoolManager.PoolGpuHandle pool, long currentFrame) {
            retiredCount++;
        }
    }
}
