package dev.voxelc.adapter.texture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.api.SpriteRegistration;
import dev.voxelc.api.TextureRegistryApi;
import dev.voxelc.api.VoxelCApi;
import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.material.DynamicAnimRegistry;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.texture.cache.SpriteCompileInput;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.vulkan.VK10;

/**
 * Red/Green TDD test suite for {@link TierATextureCoordinator}:
 *
 * <ul>
 *   <li>Non-blocking cold first-load async encoding with immediate Tier B fallback and Stage-0
 *       atomic swap to Tier A BC7/BC4
 *   <li>Cutout dual-pool (g_ColorArrays + g_AlphaArrays) + prebaked MacroMaskRegistry integration
 *   <li>Animated multi-frame contiguous Tier A layer spans + Plan A DynamicAnimRegistry layer-mode
 *       ticking
 *   <li>{@link TextureRegistryApi} Mod API bridge via {@link VoxelCApi#textureRegistry()}
 *   <li>Automatic Tier B fallback for unregistered, non-PoT, UV-escaping, and pool-exhausted models
 *   <li>Strict lifecycle split: {@code onWorldUnload} preserves Tier A pools, {@code
 *       onResourceReload} retires pools
 * </ul>
 */
final class TierATextureCoordinatorTest {

    private static final GpuTextureFormatNegotiator DESKTOP_BC_NEGOTIATOR =
            new GpuTextureFormatNegotiator(
                    new GpuTextureFormatNegotiator.CompressionCapabilities(
                            true, false, false, false));

    @TempDir Path tempDir;

    @AfterEach
    void tearDown() {
        VoxelCApi.resetTextureRegistry();
    }

    private record RecordedMipUpload(
            long imageHandle,
            int layerIndex,
            int mipLevel,
            int width,
            int height,
            int byteLength) {}

    private static final class RecordingPoolBackend
            implements TierATextureArrayPoolManager.TierAArrayBackend {
        long nextHandle = 100L;
        final List<TierATextureArrayPoolManager.PoolKey> createdKeys = new ArrayList<>();
        final List<TierATextureArrayPoolManager.PoolGpuHandle> retiredPools = new ArrayList<>();

        @Override
        public TierATextureArrayPoolManager.PoolGpuHandle createPool(
                TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
            createdKeys.add(key);
            long base = nextHandle;
            nextHandle += 10L;
            return new TierATextureArrayPoolManager.PoolGpuHandle(
                    base, base + 1, base + 2, layerCapacity, mipLevels);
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

    static byte[] solidRgba(int width, int height, int r, int g, int b, int a) {
        byte[] out = new byte[width * height * 4];
        for (int i = 0; i < width * height; i++) {
            out[i * 4] = (byte) r;
            out[i * 4 + 1] = (byte) g;
            out[i * 4 + 2] = (byte) b;
            out[i * 4 + 3] = (byte) a;
        }
        return out;
    }

    static byte[] halfCutoutRgba(int width, int height) {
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
    void coldFirstLoadFallsBackToTierBImmediatelyThenAtomicallyPromotesToTierABc7Bc4AtStage0()
            throws Exception {
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry =
                new BindlessTextureRegistry((slot, view, sampler) -> {});
        TierATextureArrayPoolManager poolManager =
                new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        List<RecordedMipUpload> uploads = new ArrayList<>();

        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        int leafMatId =
                blockMaterials.registerDirect(
                        MaterialEntryLayout.TINT_FOLIAGE,
                        0,
                        List.of(
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0.125f, 0.25f, 0.25f, 0.375f, 0, 1)));
        int versionBefore = blockMaterials.version();
        MaterialEntryLayout.MaterialEntry beforeEntry = blockMaterials.entry(leafMatId);
        assertTrue(
                beforeEntry.colorTexHandle().isTierB(),
                "Cold initial material must start on Tier B block atlas");

        try (TierATextureCoordinator coordinator =
                new TierATextureCoordinator(tempDir.resolve("cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager,
                    (img, layer, mip, w, h, bytes) ->
                            uploads.add(
                                    new RecordedMipUpload(
                                            img, layer, mip, w, h, bytes.remaining())),
                    DESKTOP_BC_NEGOTIATOR);

            String spriteKey = "minecraft:block/oak_leaves";
            coordinator.bindMaterialToSprite(
                    spriteKey, leafMatId, new int[] {beforeEntry.variantOffset()});

            // Submit cold 64x64 HD cutout foliage sprite non-blockingly (> 32px lossless threshold
            // -> BC7 + BC4 + MacroMask)
            byte[] leafPixels = halfCutoutRgba(64, 64);
            var future =
                    coordinator.submitSpriteForTierA(
                            new SpriteCompileInput(
                                    spriteKey,
                                    64,
                                    64,
                                    1,
                                    leafPixels,
                                    null,
                                    true,
                                    SpriteCompressionProfile.UASTC));
            assertNotNull(future);

            // Wait for background worker to finish KTX2 encoding (simulating subsequent frames)
            future.get(15, TimeUnit.SECONDS);

            // Before Stage-0 drain, material still safely renders via Tier B (zero mid-frame
            // mutation)
            assertTrue(blockMaterials.entry(leafMatId).colorTexHandle().isTierB());

            // Stage-0 frame boundary drain & atomic promotion
            int promoted =
                    coordinator.drainAndPromoteAtStage0(
                            1L, 16, blockMaterials, macroMasks, animRegistry);
            assertEquals(1, promoted);

            // Verify atomic swap to Tier A BC7 color + BC4 alpha + MacroMaskRegistry
            assertTrue(
                    blockMaterials.version() > versionBefore,
                    "Atomic swap must bump BlockMaterialRegistry version");
            MaterialEntryLayout.MaterialEntry afterEntry = blockMaterials.entry(leafMatId);
            assertTrue(
                    afterEntry.colorTexHandle().isTierA(),
                    "Promoted material color handle must be Tier A");
            assertTrue(
                    afterEntry.alphaTexHandle().isTierA(),
                    "Promoted cutout alpha handle must be Tier A");
            int macroMaskId = (afterEntry.animAndMacroId() >>> 16) & 0xFFFF;
            assertTrue(macroMaskId > 0, "Cutout foliage must register prebaked MacroMaskHeader");
            assertEquals(0.5f, macroMasks.opaqueRatio(macroMaskId), 0.02f);

            // Verify MaterialVariant preserved atlas UV rect while upgrading color handle to Tier A
            MaterialVariantLayout.MaterialVariant afterVar =
                    blockMaterials.variant(afterEntry.variantOffset());
            assertTrue(afterVar.colorTexHandle().isTierA());
            assertEquals(0.125f, afterVar.uvMinU(), 1e-6f);
            assertEquals(0.375f, afterVar.uvMaxV(), 1e-6f);

            // Verify both COLOR (BC7_UNORM for vanilla LDR gamma parity) and ALPHA (BC4_UNORM)
            // pools were created
            assertTrue(
                    poolBackend.createdKeys.stream()
                            .anyMatch(k ->
                                    k.kind() == TierATextureArrayPoolManager.PoolKind.COLOR
                                            && k.vkFormat() == VK10.VK_FORMAT_BC7_UNORM_BLOCK));
            assertTrue(
                    poolBackend.createdKeys.stream()
                            .anyMatch(k ->
                                    k.kind() == TierATextureArrayPoolManager.PoolKind.ALPHA
                                            && k.vkFormat() == VK10.VK_FORMAT_BC4_UNORM_BLOCK));
            // 64x64 has 7 mip levels (64, 32, 16, 8, 4, 2, 1) x 2 pools (color + alpha) = 14 mip
            // uploads
            assertEquals(14, uploads.size());

            // Resolving sprite inside single-sprite UV bounds returns Tier A; escaping UVs fall
            // back to Tier B
            assertTrue(coordinator.resolveHandleForSprite(spriteKey, true).isTierA());
            assertTrue(coordinator.resolveHandleForSprite(spriteKey, false).isTierB());
        }
    }

    @Test
    void modApiRegistersSpritesIntoTierAWhileUnregisteredNonPotAndUvEscapingFallBackToTierB()
            throws Exception {
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry =
                new BindlessTextureRegistry((slot, view, sampler) -> {});
        TierATextureArrayPoolManager poolManager =
                new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        try (TierATextureCoordinator coordinator =
                new TierATextureCoordinator(tempDir.resolve("mod-cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> {}, DESKTOP_BC_NEGOTIATOR);
            VoxelCApi.registerTextureRegistry(coordinator);

            TextureRegistryApi api = VoxelCApi.textureRegistry();
            assertTrue(api.isEnabled());

            // 1. Valid 16x16 2-frame animated mod sprite registered via TextureRegistryApi
            byte[] animPixels = new byte[16 * 16 * 4 * 2];
            System.arraycopy(solidRgba(16, 16, 200, 100, 50, 255), 0, animPixels, 0, 16 * 16 * 4);
            System.arraycopy(
                    solidRgba(16, 16, 50, 100, 200, 255), 0, animPixels, 16 * 16 * 4, 16 * 16 * 4);
            boolean accepted =
                    api.registerSprite(
                            new SpriteRegistration(
                                    "mymod:block/copper_lamp",
                                    16,
                                    16,
                                    animPixels,
                                    SpriteCompressionProfile.LOSSLESS,
                                    2));
            assertTrue(accepted);
            assertTrue(api.isRegistered("mymod:block/copper_lamp"));

            // 2. Non-PoT mod sprite (24x24) must NOT enter Tier A; falls back cleanly to Tier B
            boolean nonPotAccepted =
                    api.registerSprite(
                            new SpriteRegistration(
                                    "mymod:block/odd_panel",
                                    24,
                                    24,
                                    solidRgba(24, 24, 128, 128, 128, 255),
                                    null,
                                    1));
            assertFalse(
                    nonPotAccepted,
                    "Non-PoT sprites must fall back to Tier B rather than entering Tier A");
            assertTrue(coordinator.resolveHandleForSprite("mymod:block/odd_panel", true).isTierB());

            // 3. Unregistered sprite automatically falls back to Tier B
            assertTrue(
                    coordinator.resolveHandleForSprite("unknownmod:block/mystery", true).isTierB());

            // 4. UV-escaping helper rejects out-of-bounds UVs cleanly
            assertTrue(
                    TierATextureCoordinator.isUvInsideSingleSpriteBounds(
                            0.25f, 0.25f, 0.25f, 0.0f, 0.0f, 0.25f, 0.25f, 0.25f, 0.50f, 0.50f));
            assertFalse(
                    TierATextureCoordinator.isUvInsideSingleSpriteBounds(
                            0.25f, 0.25f, 0.50f, 0.0f, 0.0f, 0.25f, 0.25f, 0.25f, 0.50f, 0.50f));

            // Wait for mod sprite compilation and drain at Stage 0
            coordinator.awaitPendingForTest(15, TimeUnit.SECONDS);
            int promoted =
                    coordinator.drainAndPromoteAtStage0(
                            2L, 16, blockMaterials, macroMasks, animRegistry);
            assertEquals(1, promoted);

            PackedTextureHandle modHandle =
                    coordinator.resolveHandleForSprite("mymod:block/copper_lamp", true);
            assertTrue(modHandle.isTierA());
            assertTrue(
                    coordinator.resolveHandleForSprite("mymod:block/copper_lamp", false).isTierB());

            // Animated sprite must register a Plan-A layer-mode DynamicAnimFrame
            assertEquals(1, animRegistry.activeCount());
            coordinator.advanceAnimations(1.25f, animRegistry);
            ByteBuffer animBytes =
                    ByteBuffer.allocate(DynamicAnimFrameLayout.BYTE_SIZE)
                            .order(ByteOrder.LITTLE_ENDIAN);
            animRegistry.writeAllTo(animBytes, 0);
            DynamicAnimFrameLayout.DynamicAnimFrame frame =
                    DynamicAnimFrameLayout.readFrom(animBytes, 0);
            assertTrue(
                    frame.isLayerMode(),
                    "Tier A multi-frame sprite must use Plan A FLAG_LAYER_MODE");
            assertNotEquals(frame.layerOffsetA(), frame.layerOffsetB());
        }
    }

    @Test
    void worldUnloadPreservesTierAPoolsWhileResourceReloadRetiresPoolsAndDiscardsStaleGeneration()
            throws Exception {
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry =
                new BindlessTextureRegistry((slot, view, sampler) -> {});
        TierATextureArrayPoolManager poolManager =
                new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        try (TierATextureCoordinator coordinator =
                new TierATextureCoordinator(tempDir.resolve("lifecycle-cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> {}, DESKTOP_BC_NEGOTIATOR);

            var f1 =
                    coordinator.submitSpriteForTierA(
                            new SpriteCompileInput(
                                    "minecraft:block/stone",
                                    16,
                                    16,
                                    1,
                                    solidRgba(16, 16, 128, 128, 128, 255),
                                    null,
                                    false,
                                    SpriteCompressionProfile.UASTC));
            f1.get(15, TimeUnit.SECONDS);
            assertEquals(
                    1,
                    coordinator.drainAndPromoteAtStage0(
                            1L, 16, blockMaterials, macroMasks, animRegistry));
            assertEquals(1, poolManager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierA());

            // World unload MUST preserve Tier A pools and promoted sprites
            coordinator.onWorldUnload();
            assertEquals(
                    0,
                    poolBackend.retiredPools.size(),
                    "onWorldUnload must not retire Tier A pools");
            assertEquals(1, poolManager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierA());

            // Resource reload MUST retire Tier A pools and clear pack-scoped promoted sprites
            coordinator.onResourceReload(5L, null, null);
            assertEquals(
                    1,
                    poolBackend.retiredPools.size(),
                    "onResourceReload must retire old Tier A pools");
            assertEquals(0, poolManager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR));
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierB());
        }
    }

    @Test
    void prewarmBatchCachesOnReloadAndHonorsMcmetaAnimationTimingWithStreamingDisabled() {
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry =
                new BindlessTextureRegistry((slot, view, sampler) -> {});
        TierATextureArrayPoolManager poolManager =
                new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        byte[] animPixels = new byte[16 * 16 * 4 * 3];
        System.arraycopy(solidRgba(16, 16, 255, 0, 0, 255), 0, animPixels, 0, 16 * 16 * 4);
        System.arraycopy(
                solidRgba(16, 16, 0, 255, 0, 255), 0, animPixels, 16 * 16 * 4, 16 * 16 * 4);
        System.arraycopy(
                solidRgba(16, 16, 0, 0, 255, 255), 0, animPixels, 16 * 16 * 4 * 2, 16 * 16 * 4);
        byte[] mcmeta =
                """
                {"animation":{"frametime":10,"interpolate":true,"frames":[0,2,1]}}
                """
                        .getBytes(StandardCharsets.UTF_8);

        try (TierATextureCoordinator coordinator =
                new TierATextureCoordinator(tempDir.resolve("prewarm-cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> {}, DESKTOP_BC_NEGOTIATOR);
            coordinator.setStreamingCompilationEnabled(false);

            TierATextureCoordinator.PrewarmSummary summary =
                    coordinator.prewarmBatch(
                            List.of(
                                    new SpriteCompileInput(
                                            "minecraft:block/sea_lantern",
                                            16,
                                            16,
                                            3,
                                            animPixels,
                                            mcmeta,
                                            false,
                                            SpriteCompressionProfile.LOSSLESS)));
            assertEquals(1, summary.prewarmedCount());
            assertEquals(1, coordinator.prewarmedCount());
            assertTrue(TierATextureCoordinator.isLabPbrSidecarPath("textures/block/stone_n.png"));
            assertTrue(TierATextureCoordinator.isLabPbrSidecarPath("textures/block/stone_s.png"));
            assertFalse(TierATextureCoordinator.isLabPbrSidecarPath("textures/block/stone.png"));

            // Submitting a prewarmed sprite promotes even when runtime streaming compilation is
            // disabled
            assertNotNull(
                    coordinator.submitSpriteForTierA(
                            new SpriteCompileInput(
                                    "minecraft:block/sea_lantern",
                                    16,
                                    16,
                                    3,
                                    animPixels,
                                    mcmeta,
                                    false,
                                    SpriteCompressionProfile.LOSSLESS)));
            assertEquals(
                    1,
                    coordinator.drainAndPromoteAtStage0(
                            1L, 16, blockMaterials, macroMasks, animRegistry));

            // At t = 0.25s = 5 ticks (halfway through 10-tick frametime), frames[0]=0 ->
            // frames[1]=2, blend=0.5
            coordinator.advanceAnimations(0.25f, animRegistry);
            ByteBuffer animBytes =
                    ByteBuffer.allocate(DynamicAnimFrameLayout.BYTE_SIZE)
                            .order(ByteOrder.LITTLE_ENDIAN);
            animRegistry.writeAllTo(animBytes, 0);
            DynamicAnimFrameLayout.DynamicAnimFrame frame =
                    DynamicAnimFrameLayout.readFrom(animBytes, 0);
            assertTrue(frame.isLayerMode());
            assertEquals(0, frame.layerOffsetA());
            assertEquals(2, frame.layerOffsetB());
            assertEquals(0.5f, frame.blendFactor(), 0.01f);
        }
    }

    @Test
    void warmCachePersistsManifestAcrossSixRestartsWithoutOrphanWipe() {
        Path cacheDir = tempDir.resolve("warm-restart-cache");
        SpriteCompileInput stone =
                new SpriteCompileInput(
                        "minecraft:block/stone",
                        16,
                        16,
                        1,
                        solidRgba(16, 16, 128, 128, 128, 255),
                        null,
                        false,
                        SpriteCompressionProfile.LOSSLESS);

        for (int launch = 0; launch < 7; launch++) {
            try (TierATextureCoordinator coordinator = new TierATextureCoordinator(cacheDir, 2)) {
                coordinator.onResourceReload(0L, null, null);
                TierATextureCoordinator.PrewarmSummary summary =
                        coordinator.prewarmBatch(List.of(stone));
                assertEquals(1, summary.prewarmedCount());
                if (launch == 0) {
                    assertEquals(1, summary.freshlyEncoded());
                    assertEquals(0, summary.cacheHits());
                } else {
                    assertEquals(
                            1, summary.cacheHits(), "Launch #" + launch + " must hit disk cache");
                    assertEquals(
                            0,
                            summary.freshlyEncoded(),
                            "Launch #" + launch + " must not re-encode");
                }
            }
        }
    }

    @Test
    void cutoutAlphaClassifierSeparatesTranslucentGlassFromCutoutFoliageAndDedupsPrewarmQueue() {
        // Uniform opaque -> not cutout
        assertFalse(
                ResourcePackSpriteDecoder.isCutoutAlphaProfile(
                        solidRgba(16, 16, 128, 128, 128, 255)));
        // Uniform translucent (e.g., tinted_glass, ice, water_still) -> NOT cutout (preserve smooth
        // mips)
        assertFalse(
                ResourcePackSpriteDecoder.isCutoutAlphaProfile(
                        solidRgba(16, 16, 80, 120, 220, 76)));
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

        // Duplicate submissions of the same prewarmed sprite must not starve other sprites in
        // Stage-0 drain
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry =
                new BindlessTextureRegistry((slot, view, sampler) -> {});
        TierATextureArrayPoolManager poolManager =
                new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        SpriteCompileInput stone =
                new SpriteCompileInput(
                        "minecraft:block/stone",
                        16,
                        16,
                        1,
                        solidRgba(16, 16, 120, 120, 120, 255),
                        null,
                        false,
                        SpriteCompressionProfile.LOSSLESS);
        SpriteCompileInput dirt =
                new SpriteCompileInput(
                        "minecraft:block/dirt",
                        16,
                        16,
                        1,
                        solidRgba(16, 16, 140, 90, 50, 255),
                        null,
                        false,
                        SpriteCompressionProfile.LOSSLESS);

        try (TierATextureCoordinator coordinator =
                new TierATextureCoordinator(tempDir.resolve("dedup-queue"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> {}, DESKTOP_BC_NEGOTIATOR);
            coordinator.prewarmBatch(List.of(stone, dirt));
            for (int i = 0; i < 10; i++) {
                coordinator.submitSpriteForTierA(stone);
            }
            coordinator.submitSpriteForTierA(dirt);

            // With maxPromotions=2, BOTH stone and dirt must promote in a single Stage-0 frame
            int promoted =
                    coordinator.drainAndPromoteAtStage0(
                            1L, 2, blockMaterials, macroMasks, animRegistry);
            assertEquals(2, promoted);
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierA());
            assertTrue(coordinator.resolveHandleForSprite("minecraft:block/dirt", true).isTierA());
        }
    }

    @Test
    void warmCacheHitsPerformZeroImageIoDecodesAndEvictUploadedKtx2BlobsFromHeap()
            throws Exception {
        Path cacheDir = tempDir.resolve("hash-before-decode-cache");
        Map<Identifier, byte[]> files = new LinkedHashMap<>();
        files.put(
                Identifier.fromNamespaceAndPath("minecraft", "textures/block/stone.png"),
                encodePng(16, 16, solidRgba(16, 16, 130, 130, 130, 255)));
        files.put(
                Identifier.fromNamespaceAndPath("minecraft", "textures/block/oak_leaves.png"),
                encodePng(16, 16, halfCutoutRgba(16, 16)));
        byte[] animStrip = new byte[16 * 32 * 4];
        System.arraycopy(solidRgba(16, 16, 200, 50, 50, 255), 0, animStrip, 0, 16 * 16 * 4);
        System.arraycopy(
                solidRgba(16, 16, 50, 50, 200, 255), 0, animStrip, 16 * 16 * 4, 16 * 16 * 4);
        files.put(
                Identifier.fromNamespaceAndPath("minecraft", "textures/block/beacon_anim.png"),
                encodePng(16, 32, animStrip));
        files.put(
                Identifier.fromNamespaceAndPath(
                        "minecraft", "textures/block/beacon_anim.png.mcmeta"),
                "{\"animation\":{\"frametime\":4,\"interpolate\":true}}"
                        .getBytes(StandardCharsets.UTF_8));
        // Sidecar should be skipped without decode
        files.put(
                Identifier.fromNamespaceAndPath("minecraft", "textures/block/stone_n.png"),
                encodePng(16, 16, solidRgba(16, 16, 128, 128, 255, 255)));

        ResourceManager rm = inMemoryResourceManager(files);

        // Cold pass: all 3 eligible sprites decode and encode
        AtomicInteger coldDecodes = new AtomicInteger();
        try (TierATextureCoordinator cold = new TierATextureCoordinator(cacheDir, 2)) {
            cold.setPngDecodeObserverForTest(coldDecodes::incrementAndGet);
            TierATextureCoordinator.PreparedReload prepared = cold.prepareResourceReload(rm, null);
            assertEquals(3, prepared.summary().freshlyEncoded());
            assertEquals(0, prepared.summary().cacheHits());
            assertEquals(1, prepared.summary().skippedSidecars());
            assertEquals(
                    3, coldDecodes.get(), "Cold cache misses must decode each eligible PNG once");
            cold.applyPreparedResourceReload(1L, prepared);
            assertEquals(3, cold.prewarmedCount());
        }

        // Warm pass: 100% index.txt compressed-PNG hash hit -> ZERO ImageIO.read decodes!
        AtomicInteger warmDecodes = new AtomicInteger();
        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry =
                new BindlessTextureRegistry((slot, view, sampler) -> {});
        TierATextureArrayPoolManager poolManager =
                new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        try (TierATextureCoordinator warm = new TierATextureCoordinator(cacheDir, 2)) {
            warm.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> {}, DESKTOP_BC_NEGOTIATOR);
            warm.setPngDecodeObserverForTest(warmDecodes::incrementAndGet);

            TierATextureCoordinator.PreparedReload prepared = warm.prepareResourceReload(rm, null);
            assertEquals(
                    3,
                    prepared.summary().cacheHits(),
                    "Warm reload must hit all 3 sprites via index.txt");
            assertEquals(0, prepared.summary().freshlyEncoded());
            assertEquals(
                    0, warmDecodes.get(), "Warm cache hits must perform ZERO ImageIO.read decodes");

            warm.applyPreparedResourceReload(2L, prepared);
            assertEquals(3, warm.prewarmedCount());

            // Queue and promote all 3 -> prewarmedArtifacts must evict uploaded .ktx2 byte[]
            // payloads!
            warm.queuePrewarmedForPromotionForTest("minecraft:block/stone");
            warm.queuePrewarmedForPromotionForTest("minecraft:block/oak_leaves");
            warm.queuePrewarmedForPromotionForTest("minecraft:block/beacon_anim");
            int promoted =
                    warm.drainAndPromoteAtStage0(3L, 8, blockMaterials, macroMasks, animRegistry);
            assertEquals(3, promoted);
            assertEquals(
                    0,
                    warm.prewarmedCount(),
                    "Uploaded .ktx2 byte[] artifacts must be evicted from prewarmedArtifacts immediately");
            assertTrue(warm.isRegistered("minecraft:block/stone"));
            assertTrue(warm.resolveHandleForSprite("minecraft:block/oak_leaves", true).isTierA());
            assertEquals(
                    1,
                    animRegistry.activeCount(),
                    "Warm cache hit must preserve .mcmeta animation spec without decoding PNG");
        }
    }

    @Test
    void progressMilestonesEmitEveryTenPercentOrTwoHundredSpritesWhenFreshlyEncoded() {
        assertFalse(TierATextureCoordinator.shouldEmitProgressMilestone(0, 1000, 0, 0));
        assertFalse(TierATextureCoordinator.shouldEmitProgressMilestone(50, 1000, 0, 0));
        assertTrue(
                TierATextureCoordinator.shouldEmitProgressMilestone(100, 1000, 0, 0),
                "10% boundary must emit milestone");
        assertFalse(TierATextureCoordinator.shouldEmitProgressMilestone(150, 1000, 100, 1));
        assertTrue(
                TierATextureCoordinator.shouldEmitProgressMilestone(200, 1000, 100, 1),
                "20% boundary must emit milestone");
        assertTrue(
                TierATextureCoordinator.shouldEmitProgressMilestone(200, 5000, 0, 0),
                "200 newly encoded sprites must emit milestone even before 10%");
    }

    @Test
    void stalePreparedReloadIsRejectedAndClosedWithoutOverwritingNewerReload() throws Exception {
        Path cacheDir = tempDir.resolve("stale-reload-cache");
        Map<Identifier, byte[]> oldFiles =
                Map.of(
                        Identifier.fromNamespaceAndPath(
                                "minecraft", "textures/block/old_block.png"),
                        encodePng(16, 16, solidRgba(16, 16, 100, 100, 100, 255)));
        Map<Identifier, byte[]> newFiles =
                Map.of(
                        Identifier.fromNamespaceAndPath(
                                "minecraft", "textures/block/new_block.png"),
                        encodePng(16, 16, solidRgba(16, 16, 200, 200, 200, 255)));

        try (TierATextureCoordinator coordinator = new TierATextureCoordinator(cacheDir, 1)) {
            TierATextureCoordinator.PreparedReload stalePrepared =
                    coordinator.prepareResourceReload(inMemoryResourceManager(oldFiles), null);
            TierATextureCoordinator.PreparedReload freshPrepared =
                    coordinator.prepareResourceReload(inMemoryResourceManager(newFiles), null);

            coordinator.applyPreparedResourceReload(1L, freshPrepared);
            assertTrue(coordinator.isRegistered("minecraft:block/new_block"));
            assertFalse(coordinator.isRegistered("minecraft:block/old_block"));

            // Attempting to apply an out-of-order stale PreparedReload must close it without
            // clobbering newer state.
            assertFalse(coordinator.applyPreparedResourceReload(2L, stalePrepared));
            assertTrue(
                    coordinator.isRegistered("minecraft:block/new_block"),
                    "Stale PreparedReload must NOT overwrite newer applied reload");
            assertFalse(coordinator.isRegistered("minecraft:block/old_block"));
        }
    }

    @Test
    void fallbackNullResourceReloadDoesNotInvalidateInFlightRealReloadOrDesyncAnimSlots()
            throws Exception {
        Path cacheDir = tempDir.resolve("fallback-anim-race");
        byte[] animStrip = new byte[16 * 32 * 4];
        for (int i = 0; i < animStrip.length; i += 4) {
            animStrip[i] = (byte) 64;
            animStrip[i + 1] = (byte) 180;
            animStrip[i + 2] = (byte) 240;
            animStrip[i + 3] = (byte) 255;
        }
        Map<Identifier, byte[]> realPack =
                Map.of(
                        Identifier.fromNamespaceAndPath(
                                "minecraft", "textures/block/water_flow.png"),
                        encodePng(16, 32, animStrip),
                        Identifier.fromNamespaceAndPath(
                                "minecraft", "textures/block/water_flow.png.mcmeta"),
                        "{\"animation\":{\"frametime\":2}}".getBytes(StandardCharsets.UTF_8),
                        Identifier.fromNamespaceAndPath("minecraft", "textures/block/stone.png"),
                        encodePng(16, 16, solidRgba(16, 16, 128, 128, 128, 255)));

        try (TierATextureCoordinator coordinator = new TierATextureCoordinator(cacheDir, 1)) {
            RecordingPoolBackend poolBackend = new RecordingPoolBackend();
            BindlessTextureRegistry bindlessRegistry =
                    new BindlessTextureRegistry((slot, view, sampler) -> {});
            TierATextureArrayPoolManager pools =
                    new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
            coordinator.attachGpuBackend(
                    pools,
                    (imageHandle, baseLayer, mipLevel, width, height, data) -> {},
                    DESKTOP_BC_NEGOTIATOR);

            DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();
            MacroMaskRegistry maskRegistry = new MacroMaskRegistry();
            BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();

            // 1. Real PreparableReloadListener prepares off-thread.
            TierATextureCoordinator.PreparedReload realPrepared =
                    coordinator.prepareResourceReload(inMemoryResourceManager(realPack), null);

            // 2. Before real apply runs, Stage-0 atlas diff fires fallback
            // prepareResourceReload(null) + apply.
            TierATextureCoordinator.PreparedReload fallbackPrepared =
                    coordinator.prepareResourceReload(null, null);
            assertTrue(coordinator.applyPreparedResourceReload(1L, fallbackPrepared));
            animRegistry.clear();

            // 3. One animated sprite promotes and registers animSlot=1 before the real apply
            // arrives.
            coordinator.submitSpriteForTierA(
                    new SpriteCompileInput(
                            "minecraft:block/water_flow",
                            16,
                            16,
                            2,
                            animStrip,
                            "{\"animation\":{\"frametime\":2}}".getBytes(StandardCharsets.UTF_8),
                            false,
                            null));
            coordinator.awaitPendingForTest(10, TimeUnit.SECONDS);
            assertEquals(
                    1,
                    coordinator.drainAndPromoteAtStage0(
                            2L, 8, blockMaterials, maskRegistry, animRegistry));
            assertEquals(1, animRegistry.activeCount());

            // 4. Queued real PreparedReload applies: must NOT be rejected as stale, and clearing
            // animRegistry
            //    afterward must never leave stale animSlot=1 in coordinator.advanceAnimations!
            assertTrue(
                    coordinator.applyPreparedResourceReload(3L, realPrepared),
                    "Null-ResourceManager fallback must not invalidate an in-flight real PreparedReload");
            animRegistry.clear();
            coordinator.advanceAnimations(0.5f, animRegistry);
            assertTrue(
                    coordinator.isRegistered("minecraft:block/water_flow"),
                    "Real PreparedReload prewarmed sprites must remain registered");

            // 5. Even when a genuinely stale real reload is rejected, resetGpuStateForRegistryClear
            // keeps
            //    animatedSprites in lockstep with DynamicAnimRegistry.clear() while preserving
            // prewarmed sprites.
            TierATextureCoordinator.PreparedReload olderReal =
                    coordinator.prepareResourceReload(inMemoryResourceManager(realPack), null);
            TierATextureCoordinator.PreparedReload newerReal =
                    coordinator.prepareResourceReload(inMemoryResourceManager(realPack), null);
            assertTrue(coordinator.applyPreparedResourceReload(4L, newerReal));
            animRegistry.clear();
            coordinator.queuePrewarmedForPromotionForTest("minecraft:block/water_flow");
            assertEquals(
                    1,
                    coordinator.drainAndPromoteAtStage0(
                            5L, 8, blockMaterials, maskRegistry, animRegistry));
            assertEquals(1, animRegistry.activeCount());

            assertFalse(coordinator.applyPreparedResourceReload(6L, olderReal));
            coordinator.resetGpuStateForRegistryClear(6L);
            animRegistry.clear();
            coordinator.advanceAnimations(1.0f, animRegistry);
            assertTrue(
                    coordinator.isRegistered("minecraft:block/stone"),
                    "resetGpuStateForRegistryClear must preserve unpromoted newer prewarmed sprites");
            assertNull(
                    coordinator.promotedSprite("minecraft:block/water_flow"),
                    "resetGpuStateForRegistryClear must clear stale promoted GPU/anim handles");
        }
    }

    @Test
    void missingKtx2OnLazyWarmHitClearsSubmissionStateForSelfHealingReencode() throws Exception {
        Path cacheDir = tempDir.resolve("lazy-corrupt-selfheal");
        byte[] stoneRgba = solidRgba(16, 16, 128, 128, 128, 255);
        Map<Identifier, byte[]> packFiles =
                Map.of(
                        Identifier.fromNamespaceAndPath("minecraft", "textures/block/stone.png"),
                        encodePng(16, 16, stoneRgba));
        ResourceManager rm = inMemoryResourceManager(packFiles);

        try (TierATextureCoordinator cold = new TierATextureCoordinator(cacheDir, 1)) {
            TierATextureCoordinator.PreparedReload prepared = cold.prepareResourceReload(rm, null);
            assertEquals(1, prepared.summary().freshlyEncoded());
            cold.applyPreparedResourceReload(1L, prepared);
        }

        // Delete the cached .ktx2 file on disk while keeping index.txt intact so lookupSourceIndex
        // hits
        // but lazy Stage-0 disk read fails and must self-heal instead of sticking on
        // submittedGenerationByKey.
        try (var stream = Files.walk(cacheDir)) {
            stream.filter(p -> p.toString().endsWith(".ktx2"))
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ex) {
                            throw new RuntimeException(ex);
                        }
                    });
        }

        RecordingPoolBackend poolBackend = new RecordingPoolBackend();
        BindlessTextureRegistry bindlessRegistry =
                new BindlessTextureRegistry((slot, view, sampler) -> {});
        TierATextureArrayPoolManager poolManager =
                new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        try (TierATextureCoordinator warm = new TierATextureCoordinator(cacheDir, 1)) {
            warm.attachGpuBackend(
                    poolManager, (img, layer, mip, w, h, bytes) -> {}, DESKTOP_BC_NEGOTIATOR);
            TierATextureCoordinator.PreparedReload prepared = warm.prepareResourceReload(rm, null);
            assertEquals(1, prepared.summary().cacheHits());
            warm.applyPreparedResourceReload(2L, prepared);

            warm.queuePrewarmedForPromotionForTest("minecraft:block/stone");
            int firstPromote =
                    warm.drainAndPromoteAtStage0(3L, 8, blockMaterials, macroMasks, animRegistry);
            assertEquals(
                    0,
                    firstPromote,
                    "Deleted .ktx2 must safely fall back to Tier B without throwing");
            assertEquals(0, warm.prewarmedCount(), "Failed lazy warm entry must be evicted");

            // Self-healing re-submission MUST NOT be blocked by stale submittedGenerationByKey!
            var healed =
                    warm.submitSpriteForTierA(
                            new SpriteCompileInput(
                                    "minecraft:block/stone",
                                    16,
                                    16,
                                    1,
                                    stoneRgba,
                                    null,
                                    false,
                                    null));
            assertNotNull(
                    healed,
                    "Self-healing re-submission must not be blocked after lazy disk-read miss");
            healed.get(10, TimeUnit.SECONDS);
            int healedPromote =
                    warm.drainAndPromoteAtStage0(4L, 8, blockMaterials, macroMasks, animRegistry);
            assertEquals(1, healedPromote, "Self-healed sprite must promote cleanly to Tier A");
            assertTrue(warm.resolveHandleForSprite("minecraft:block/stone", true).isTierA());
        }
    }

    @Test
    void grayscalePngDecodesRawChannelBytesWithoutJavaCsGrayGammaLift() throws Exception {
        // Reproduce Minecraft's colorType=0 grayscale PNGs (grass_block_top.png, stone.png):
        // BufferedImage.getRGB() lifts gray=128 -> ~186 via CS_GRAY->CS_sRGB, turning grass neon
        // green!
        BufferedImage grayImg = new BufferedImage(16, 16, BufferedImage.TYPE_BYTE_GRAY);
        var raster = grayImg.getRaster();
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                raster.setSample(x, y, 0, (x == 0 && y == 0) ? 128 : 96);
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(grayImg, "PNG", baos);
        byte[] grayPng = baos.toByteArray();

        ResourceManager rm =
                inMemoryResourceManager(
                        Map.of(
                                Identifier.fromNamespaceAndPath(
                                        "minecraft", "textures/block/grass_block_top.png"),
                                grayPng));
        var id = Identifier.fromNamespaceAndPath("minecraft", "textures/block/grass_block_top.png");
        var res = rm.getResource(id).orElseThrow();
        var candidate = ResourcePackSpriteDecoder.inspectResourceHeader(rm, id, res);
        assertNotNull(candidate);
        SpriteCompileInput decoded =
                ResourcePackSpriteDecoder.decodeCandidateToCompileInput(candidate, null);
        assertNotNull(decoded);

        byte[] rgba = decoded.rgba8Pixels();
        assertEquals(
                128,
                rgba[0] & 0xFF,
                "Grayscale pixel 128 R must remain 128 (no CS_GRAY gamma lift to ~186)");
        assertEquals(128, rgba[1] & 0xFF, "Grayscale pixel 128 G must remain 128");
        assertEquals(128, rgba[2] & 0xFF, "Grayscale pixel 128 B must remain 128");
        assertEquals(255, rgba[3] & 0xFF, "Opaque grayscale pixel A must be 255");
        assertEquals(
                96, rgba[4] & 0xFF, "Grayscale pixel 96 R must remain 96 (no CS_GRAY gamma lift)");

        // Also verify 3-byte BGR and 4-byte ABGR channel order stays R, G, B, A verbatim
        BufferedImage abgr = new BufferedImage(4, 4, BufferedImage.TYPE_4BYTE_ABGR);
        abgr.setRGB(0, 0, 0x80123456); // A=0x80, R=0x12, G=0x34, B=0x56
        byte[] abgrOut = ResourcePackSpriteDecoder.extractRawRgba8(abgr, 4, 4);
        assertEquals(0x12, abgrOut[0] & 0xFF, "TYPE_4BYTE_ABGR R channel");
        assertEquals(0x34, abgrOut[1] & 0xFF, "TYPE_4BYTE_ABGR G channel");
        assertEquals(0x56, abgrOut[2] & 0xFF, "TYPE_4BYTE_ABGR B channel");
        assertEquals(0x80, abgrOut[3] & 0xFF, "TYPE_4BYTE_ABGR A channel");
    }

    static byte[] encodePng(int width, int height, byte[] rgba) throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        int idx = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int r = rgba[idx++] & 0xFF;
                int g = rgba[idx++] & 0xFF;
                int b = rgba[idx++] & 0xFF;
                int a = rgba[idx++] & 0xFF;
                img.setRGB(x, y, (a << 24) | (r << 16) | (g << 8) | b);
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", baos);
        return baos.toByteArray();
    }

    static ResourceManager inMemoryResourceManager(Map<Identifier, byte[]> entries) {
        return new ResourceManager() {
            @Override
            public Set<String> getNamespaces() {
                return Set.of("minecraft");
            }

            @Override
            public Optional<Resource> getResource(Identifier id) {
                byte[] bytes = entries.get(id);
                if (bytes == null) {
                    return Optional.empty();
                }
                return Optional.of(new Resource(null, () -> new ByteArrayInputStream(bytes)));
            }

            @Override
            public List<Resource> getResourceStack(Identifier id) {
                return getResource(id).map(List::of).orElse(List.of());
            }

            @Override
            public Map<Identifier, Resource> listResources(String prefix, Selector selector) {
                Map<Identifier, Resource> out = new LinkedHashMap<>();
                for (Map.Entry<Identifier, byte[]> e : entries.entrySet()) {
                    if (e.getKey().getPath().startsWith(prefix + "/")
                            && selector.isIncluded(e.getKey())) {
                        byte[] bytes = e.getValue();
                        out.put(
                                e.getKey(),
                                new Resource(null, () -> new ByteArrayInputStream(bytes)));
                    }
                }
                return out;
            }

            @Override
            public Map<Identifier, List<Resource>> listResourceStacks(
                    String prefix, Selector selector) {
                return Map.of();
            }

            @Override
            public Stream<PackResources> listPacks() {
                return Stream.empty();
            }
        };
    }
}
