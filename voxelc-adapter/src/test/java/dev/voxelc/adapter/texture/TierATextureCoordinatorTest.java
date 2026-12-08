package dev.voxelc.adapter.texture;

import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.api.SpriteRegistration;
import dev.voxelc.api.TextureRegistryApi;
import dev.voxelc.api.VoxelCApi;
import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.material.DynamicAnimRegistry;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.texture.cache.SpriteCompileInput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.vulkan.VK10;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red/Green TDD test suite for {@link TierATextureCoordinator}:
 * <ul>
 *   <li>Non-blocking cold first-load async encoding with immediate Tier B fallback and Stage-0 atomic swap to Tier A BC7/BC4</li>
 *   <li>Cutout dual-pool (g_ColorArrays + g_AlphaArrays) + prebaked MacroMaskRegistry integration</li>
 *   <li>Animated multi-frame contiguous Tier A layer spans + Plan A DynamicAnimRegistry layer-mode ticking</li>
 *   <li>{@link TextureRegistryApi} Mod API bridge via {@link VoxelCApi#textureRegistry()}</li>
 *   <li>Automatic Tier B fallback for unregistered, non-PoT, UV-escaping, and pool-exhausted models</li>
 *   <li>Strict lifecycle split: {@code onWorldUnload} preserves Tier A pools, {@code onResourceReload} retires pools</li>
 * </ul>
 */
final class TierATextureCoordinatorTest {

    private static final GpuTextureFormatNegotiator DESKTOP_BC_NEGOTIATOR =
            new GpuTextureFormatNegotiator(
                    new GpuTextureFormatNegotiator.CompressionCapabilities(true, false, false, false));

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        VoxelCApi.resetTextureRegistry();
    }

    private record RecordedMipUpload(
            long imageHandle, int layerIndex, int mipLevel, int width, int height, int byteLength) {
    }

    private static final class RecordingPoolBackend implements TierATextureArrayPoolManager.TierAArrayBackend {
        long nextHandle = 100L;
        final List<TierATextureArrayPoolManager.PoolKey> createdKeys = new ArrayList<>();
        final List<TierATextureArrayPoolManager.PoolGpuHandle> retiredPools = new ArrayList<>();

        @Override
        public TierATextureArrayPoolManager.PoolGpuHandle createPool(
                TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
            createdKeys.add(key);
            long base = nextHandle;
            nextHandle += 10L;
            return new TierATextureArrayPoolManager.PoolGpuHandle(base, base + 1, base + 2, layerCapacity, mipLevels);
        }

        @Override
        public TierATextureArrayPoolManager.PoolGpuHandle growAndCopyPool(
                TierATextureArrayPoolManager.PoolKey key,
                TierATextureArrayPoolManager.PoolGpuHandle oldPool,
                int newLayerCapacity,
                int copyLayerCount,
                long currentFrame) {
            long base = nextHandle;
            nextHandle += 10L;
            return new TierATextureArrayPoolManager.PoolGpuHandle(
                    base, base + 1, oldPool.samplerHandle(), newLayerCapacity, oldPool.mipLevels());
        }

        @Override
        public void retirePool(TierATextureArrayPoolManager.PoolGpuHandle pool, long currentFrame) {
            retiredPools.add(pool);
        }
    }

    private static byte[] solidRgba(int width, int height, int r, int g, int b, int a) {
        byte[] out = new byte[width * height * 4];
        for (int i = 0; i < width * height; i++) {
            out[i * 4] = (byte) r;
            out[i * 4 + 1] = (byte) g;
            out[i * 4 + 2] = (byte) b;
            out[i * 4 + 3] = (byte) a;
        }
        return out;
    }

    private static byte[] halfCutoutRgba(int width, int height) {
        byte[] out = new byte[width * height * 4];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int idx = (y * width + x) * 4;
                boolean opaque = y < height / 2;
                out[idx] = 40;
                out[idx + 1] = (byte) 160;
                out[idx + 2] = 50;
                out[idx + 3] = opaque ? (byte) 255 : 0;
            }
        }
        return out;
    }

    @Test
    void coldFirstLoadFallsBackToTierBImmediatelyThenAtomicallyPromotesToTierABc7Bc4AtStage0() throws Exception {
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry = new BindlessTextureRegistry((slot, view, sampler) -> { });
        TierATextureArrayPoolManager poolManager = new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        List<RecordedMipUpload> uploads = new ArrayList<>();

        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        int leafMatId = blockMaterials.registerDirect(
                MaterialEntryLayout.TINT_FOLIAGE,
                0,
                List.of(MaterialTable.WeightedVariantInput.blockAtlas(0.125f, 0.25f, 0.25f, 0.375f, 0, 1)));
        int versionBefore = blockMaterials.version();
        MaterialEntryLayout.MaterialEntry beforeEntry = blockMaterials.entry(leafMatId);
        assertTrue(beforeEntry.colorTexHandle().isTierB(), "Cold initial material must start on Tier B block atlas");

        try (TierATextureCoordinator coordinator = new TierATextureCoordinator(tempDir.resolve("cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager,
                    (img, layer, mip, w, h, bytes) ->
                            uploads.add(new RecordedMipUpload(img, layer, mip, w, h, bytes.remaining())),
                    DESKTOP_BC_NEGOTIATOR);

            String spriteKey = "minecraft:block/oak_leaves";
            coordinator.bindMaterialToSprite(spriteKey, leafMatId, new int[]{beforeEntry.variantOffset()});

            // Submit cold 64x64 HD cutout foliage sprite non-blockingly (> 32px lossless threshold -> BC7 + BC4 + MacroMask)
            byte[] leafPixels = halfCutoutRgba(64, 64);
            var future = coordinator.submitSpriteForTierA(new SpriteCompileInput(
                    spriteKey, 64, 64, 1, leafPixels, null, true, SpriteCompressionProfile.UASTC));
            assertNotNull(future);

            // Wait for background worker to finish KTX2 encoding (simulating subsequent frames)
            future.get(15, TimeUnit.SECONDS);

            // Before Stage-0 drain, material still safely renders via Tier B (zero mid-frame mutation)
            assertTrue(blockMaterials.entry(leafMatId).colorTexHandle().isTierB());

            // Stage-0 frame boundary drain & atomic promotion
            int promoted = coordinator.drainAndPromoteAtStage0(
                    1L, 16, blockMaterials, macroMasks, animRegistry);
            assertEquals(1, promoted);

            // Verify atomic swap to Tier A BC7 color + BC4 alpha + MacroMaskRegistry
            assertTrue(blockMaterials.version() > versionBefore, "Atomic swap must bump BlockMaterialRegistry version");
            MaterialEntryLayout.MaterialEntry afterEntry = blockMaterials.entry(leafMatId);
            assertTrue(afterEntry.colorTexHandle().isTierA(), "Promoted material color handle must be Tier A");
            assertTrue(afterEntry.alphaTexHandle().isTierA(), "Promoted cutout alpha handle must be Tier A");
            int macroMaskId = (afterEntry.animAndMacroId() >>> 16) & 0xFFFF;
            assertTrue(macroMaskId > 0, "Cutout foliage must register prebaked MacroMaskHeader");
            assertEquals(0.5f, macroMasks.opaqueRatio(macroMaskId), 0.02f);

            // Verify MaterialVariant preserved atlas UV rect while upgrading color handle to Tier A
            MaterialVariantLayout.MaterialVariant afterVar = blockMaterials.variant(afterEntry.variantOffset());
            assertTrue(afterVar.colorTexHandle().isTierA());
            assertEquals(0.125f, afterVar.uvMinU(), 1e-6f);
            assertEquals(0.375f, afterVar.uvMaxV(), 1e-6f);

            // Verify both COLOR (BC7_UNORM for vanilla LDR gamma parity) and ALPHA (BC4_UNORM) pools were created
            assertTrue(poolBackend.createdKeys.stream().anyMatch(k ->
                    k.kind() == TierATextureArrayPoolManager.PoolKind.COLOR
                            && k.vkFormat() == VK10.VK_FORMAT_BC7_UNORM_BLOCK));
            assertTrue(poolBackend.createdKeys.stream().anyMatch(k ->
                    k.kind() == TierATextureArrayPoolManager.PoolKind.ALPHA
                            && k.vkFormat() == VK10.VK_FORMAT_BC4_UNORM_BLOCK));
            // 64x64 has 7 mip levels (64, 32, 16, 8, 4, 2, 1) x 2 pools (color + alpha) = 14 mip uploads
            assertEquals(14, uploads.size());

            // Resolving sprite inside single-sprite UV bounds returns Tier A; escaping UVs fall back to Tier B
            assertTrue(coordinator.resolveHandleForSprite(spriteKey, true).isTierA());
            assertTrue(coordinator.resolveHandleForSprite(spriteKey, false).isTierB());
        }
    }

    @Test
    void modApiRegistersSpritesIntoTierAWhileUnregisteredNonPotAndUvEscapingFallBackToTierB() throws Exception {
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry = new BindlessTextureRegistry((slot, view, sampler) -> { });
        TierATextureArrayPoolManager poolManager = new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        try (TierATextureCoordinator coordinator = new TierATextureCoordinator(tempDir.resolve("mod-cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> { }, DESKTOP_BC_NEGOTIATOR);
            VoxelCApi.registerTextureRegistry(coordinator);

            TextureRegistryApi api = VoxelCApi.textureRegistry();
            assertTrue(api.isEnabled());

            // 1. Valid 16x16 2-frame animated mod sprite registered via TextureRegistryApi
            byte[] animPixels = new byte[16 * 16 * 4 * 2];
            System.arraycopy(solidRgba(16, 16, 200, 100, 50, 255), 0, animPixels, 0, 16 * 16 * 4);
            System.arraycopy(solidRgba(16, 16, 50, 100, 200, 255), 0, animPixels, 16 * 16 * 4, 16 * 16 * 4);
            boolean accepted = api.registerSprite(new SpriteRegistration(
                    "mymod:block/copper_lamp", 16, 16, animPixels, SpriteCompressionProfile.LOSSLESS, 2));
            assertTrue(accepted);
            assertTrue(api.isRegistered("mymod:block/copper_lamp"));

            // 2. Non-PoT mod sprite (24x24) must NOT enter Tier A; falls back cleanly to Tier B
            boolean nonPotAccepted = api.registerSprite(new SpriteRegistration(
                    "mymod:block/odd_panel", 24, 24, solidRgba(24, 24, 128, 128, 128, 255), null, 1));
            assertFalse(nonPotAccepted, "Non-PoT sprites must fall back to Tier B rather than entering Tier A");
            assertTrue(coordinator.resolveHandleForSprite("mymod:block/odd_panel", true).isTierB());

            // 3. Unregistered sprite automatically falls back to Tier B
            assertTrue(coordinator.resolveHandleForSprite("unknownmod:block/mystery", true).isTierB());

            // 4. UV-escaping helper rejects out-of-bounds UVs cleanly
            assertTrue(TierATextureCoordinator.isUvInsideSingleSpriteBounds(
                    0.25f, 0.25f, 0.25f, 0.0f, 0.0f, 0.25f,
                    0.25f, 0.25f, 0.50f, 0.50f));
            assertFalse(TierATextureCoordinator.isUvInsideSingleSpriteBounds(
                    0.25f, 0.25f, 0.50f, 0.0f, 0.0f, 0.25f,
                    0.25f, 0.25f, 0.50f, 0.50f));

            // Wait for mod sprite compilation and drain at Stage 0
            coordinator.awaitPendingForTest(15, TimeUnit.SECONDS);
            int promoted = coordinator.drainAndPromoteAtStage0(
                    2L, 16, blockMaterials, macroMasks, animRegistry);
            assertEquals(1, promoted);

            PackedTextureHandle modHandle = coordinator.resolveHandleForSprite("mymod:block/copper_lamp", true);
            assertTrue(modHandle.isTierA());
            assertTrue(coordinator.resolveHandleForSprite("mymod:block/copper_lamp", false).isTierB());

            // Animated sprite must register a Plan-A layer-mode DynamicAnimFrame
            assertEquals(1, animRegistry.activeCount());
            coordinator.advanceAnimations(1.25f, animRegistry);
            ByteBuffer animBytes = ByteBuffer.allocate(DynamicAnimFrameLayout.BYTE_SIZE)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            animRegistry.writeAllTo(animBytes, 0);
            DynamicAnimFrameLayout.DynamicAnimFrame frame = DynamicAnimFrameLayout.readFrom(animBytes, 0);
            assertTrue(frame.isLayerMode(), "Tier A multi-frame sprite must use Plan A FLAG_LAYER_MODE");
            assertNotEquals(frame.layerOffsetA(), frame.layerOffsetB());
        }
    }

    @Test
    void worldUnloadPreservesTierAPoolsWhileResourceReloadRetiresPoolsAndDiscardsStaleGeneration() throws Exception {
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry = new BindlessTextureRegistry((slot, view, sampler) -> { });
        TierATextureArrayPoolManager poolManager = new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        try (TierATextureCoordinator coordinator = new TierATextureCoordinator(tempDir.resolve("lifecycle-cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> { }, DESKTOP_BC_NEGOTIATOR);

            var f1 = coordinator.submitSpriteForTierA(new SpriteCompileInput(
                    "minecraft:block/stone", 16, 16, 1,
                    solidRgba(16, 16, 128, 128, 128, 255), null, false, SpriteCompressionProfile.UASTC));
            f1.get(15, TimeUnit.SECONDS);
            assertEquals(1, coordinator.drainAndPromoteAtStage0(1L, 16, blockMaterials, macroMasks, animRegistry));
            assertEquals(1, poolManager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierA());

            // World unload MUST preserve Tier A pools and promoted sprites
            coordinator.onWorldUnload();
            assertEquals(0, poolBackend.retiredPools.size(), "onWorldUnload must not retire Tier A pools");
            assertEquals(1, poolManager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierA());

            // Resource reload MUST retire Tier A pools and clear pack-scoped promoted sprites
            coordinator.onResourceReload(5L, null, null);
            assertEquals(1, poolBackend.retiredPools.size(), "onResourceReload must retire old Tier A pools");
            assertEquals(0, poolManager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierB());
        }
    }

    @Test
    void prewarmBatchCachesOnReloadAndHonorsMcmetaAnimationTimingWithStreamingDisabled() {
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry = new BindlessTextureRegistry((slot, view, sampler) -> { });
        TierATextureArrayPoolManager poolManager = new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        byte[] animPixels = new byte[16 * 16 * 4 * 3];
        System.arraycopy(solidRgba(16, 16, 255, 0, 0, 255), 0, animPixels, 0, 16 * 16 * 4);
        System.arraycopy(solidRgba(16, 16, 0, 255, 0, 255), 0, animPixels, 16 * 16 * 4, 16 * 16 * 4);
        System.arraycopy(solidRgba(16, 16, 0, 0, 255, 255), 0, animPixels, 16 * 16 * 4 * 2, 16 * 16 * 4);
        byte[] mcmeta = """
                {"animation":{"frametime":10,"interpolate":true,"frames":[0,2,1]}}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8);

        try (TierATextureCoordinator coordinator = new TierATextureCoordinator(tempDir.resolve("prewarm-cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> { }, DESKTOP_BC_NEGOTIATOR);
            coordinator.setStreamingCompilationEnabled(false);

            TierATextureCoordinator.PrewarmSummary summary = coordinator.prewarmBatch(List.of(
                    new SpriteCompileInput(
                            "minecraft:block/sea_lantern", 16, 16, 3, animPixels, mcmeta, false,
                            SpriteCompressionProfile.LOSSLESS)));
            assertEquals(1, summary.prewarmedCount());
            assertEquals(1, coordinator.prewarmedCount());
            assertTrue(TierATextureCoordinator.isLabPbrSidecarPath("textures/block/stone_n.png"));
            assertTrue(TierATextureCoordinator.isLabPbrSidecarPath("textures/block/stone_s.png"));
            assertFalse(TierATextureCoordinator.isLabPbrSidecarPath("textures/block/stone.png"));

            // Submitting a prewarmed sprite promotes even when runtime streaming compilation is disabled
            assertNotNull(coordinator.submitSpriteForTierA(new SpriteCompileInput(
                    "minecraft:block/sea_lantern", 16, 16, 3, animPixels, mcmeta, false,
                    SpriteCompressionProfile.LOSSLESS)));
            assertEquals(1, coordinator.drainAndPromoteAtStage0(1L, 16, blockMaterials, macroMasks, animRegistry));

            // At t = 0.25s = 5 ticks (halfway through 10-tick frametime), frames[0]=0 -> frames[1]=2, blend=0.5
            coordinator.advanceAnimations(0.25f, animRegistry);
            ByteBuffer animBytes = ByteBuffer.allocate(DynamicAnimFrameLayout.BYTE_SIZE)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            animRegistry.writeAllTo(animBytes, 0);
            DynamicAnimFrameLayout.DynamicAnimFrame frame = DynamicAnimFrameLayout.readFrom(animBytes, 0);
            assertTrue(frame.isLayerMode());
            assertEquals(0, frame.layerOffsetA());
            assertEquals(2, frame.layerOffsetB());
            assertEquals(0.5f, frame.blendFactor(), 0.01f);
        }
    }

    @Test
    void warmCachePersistsManifestAcrossSixRestartsWithoutOrphanWipe() {
        Path cacheDir = tempDir.resolve("warm-restart-cache");
        SpriteCompileInput stone = new SpriteCompileInput(
                "minecraft:block/stone", 16, 16, 1,
                solidRgba(16, 16, 128, 128, 128, 255), null, false, SpriteCompressionProfile.LOSSLESS);

        for (int launch = 0; launch < 7; launch++) {
            try (TierATextureCoordinator coordinator = new TierATextureCoordinator(cacheDir, 2)) {
                coordinator.onResourceReload(0L, null, null);
                TierATextureCoordinator.PrewarmSummary summary = coordinator.prewarmBatch(List.of(stone));
                assertEquals(1, summary.prewarmedCount());
                if (launch == 0) {
                    assertEquals(1, summary.freshlyEncoded());
                    assertEquals(0, summary.cacheHits());
                } else {
                    assertEquals(1, summary.cacheHits(), "Launch #" + launch + " must hit disk cache");
                    assertEquals(0, summary.freshlyEncoded(), "Launch #" + launch + " must not re-encode");
                }
            }
        }
    }

    @Test
    void cutoutAlphaClassifierSeparatesTranslucentGlassFromCutoutFoliageAndDedupsPrewarmQueue() {
        // Uniform opaque -> not cutout
        assertFalse(ResourcePackSpriteDecoder.isCutoutAlphaProfile(solidRgba(16, 16, 128, 128, 128, 255)));
        // Uniform translucent (e.g., tinted_glass, ice, water_still) -> NOT cutout (preserve smooth mips)
        assertFalse(ResourcePackSpriteDecoder.isCutoutAlphaProfile(solidRgba(16, 16, 80, 120, 220, 76)));
        // Framed stained glass (opaque 1px border + translucent interior) -> NOT cutout
        byte[] stainedGlass = solidRgba(16, 16, 60, 90, 200, 76);
        for (int i = 0; i < 16; i++) {
            stainedGlass[i * 4 + 3] = (byte) 255;
            stainedGlass[((15 * 16) + i) * 4 + 3] = (byte) 255;
        }
        assertFalse(ResourcePackSpriteDecoder.isCutoutAlphaProfile(stainedGlass));
        // Binary cutout foliage (opaque leaves + alpha=0 holes) -> cutout
        byte[] leaves = solidRgba(16, 16, 50, 160, 40, 255);
        for (int i = 0; i < 64; i++) {
            leaves[i * 4 + 3] = 0;
        }
        assertTrue(ResourcePackSpriteDecoder.isCutoutAlphaProfile(leaves));

        // Duplicate submissions of the same prewarmed sprite must not starve other sprites in Stage-0 drain
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry = new BindlessTextureRegistry((slot, view, sampler) -> { });
        TierATextureArrayPoolManager poolManager = new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        SpriteCompileInput stone = new SpriteCompileInput(
                "minecraft:block/stone", 16, 16, 1,
                solidRgba(16, 16, 120, 120, 120, 255), null, false, SpriteCompressionProfile.LOSSLESS);
        SpriteCompileInput dirt = new SpriteCompileInput(
                "minecraft:block/dirt", 16, 16, 1,
                solidRgba(16, 16, 140, 90, 50, 255), null, false, SpriteCompressionProfile.LOSSLESS);

        try (TierATextureCoordinator coordinator = new TierATextureCoordinator(tempDir.resolve("dedup-queue"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> { }, DESKTOP_BC_NEGOTIATOR);
            coordinator.prewarmBatch(List.of(stone, dirt));
            for (int i = 0; i < 10; i++) {
                coordinator.submitSpriteForTierA(stone);
            }
            coordinator.submitSpriteForTierA(dirt);

            // With maxPromotions=2, BOTH stone and dirt must promote in a single Stage-0 frame
            int promoted = coordinator.drainAndPromoteAtStage0(1L, 2, blockMaterials, macroMasks, animRegistry);
            assertEquals(2, promoted);
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierA());
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/dirt", true).isTierA());
        }
    }
}
