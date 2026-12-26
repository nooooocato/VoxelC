package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.dynamic.DynamicCategory;
import dev.voxelc.adapter.dynamic.DynamicCollectionController;
import dev.voxelc.adapter.world.FluidQuadExtractor;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionSnapshot;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Phase 3 TDD integration tests verifying fluid quads, cutout alpha masks, animated sprite
 * metadata, and Stream 2 dynamic quads flow into {@link VoxelCRegistrySync} and {@link
 * VoxelCGpuBridge} upload buffers.
 */
final class Phase3RegistriesAndStreamsTest {

    @Test
    void fluidBlockEmitsStream1TranslucentQuadsThroughSubchunkExtractor() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        if (x == 4 && y == 4 && z == 4) {
                            return SubchunkExtractor.BlockClassification.fluid(
                                    FluidQuadExtractor.FluidKind.WATER, 0.875f, 0xFF3F76E4);
                        }
                        return SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xF0;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(0, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return true;
                    }
                };

        SubchunkExtractor.ExtractedSection extracted = SubchunkExtractor.extract(source, palette);
        assertFalse(
                extracted.stream1Quads().isEmpty(),
                "Exposed water cell must emit Stream 1 fluid GeneralQuads");
        assertTrue(
                extracted.stream1Quads().stream()
                        .allMatch(q ->
                                GeneralQuadLayout.renderLayer(q.packedMeta())
                                        == GeneralQuadLayout.LAYER_TRANSLUCENT),
                "Water fluid quads must be tagged LAYER_TRANSLUCENT");
    }

    @Test
    void registrySyncUploadsDirtyCutoutAlphaMasksIncrementallyToArenaPool() {
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        byte[] alpha = new byte[16 * 16];
        Arrays.fill(alpha, (byte) 255);
        int maskId =
                sync.macroMaskRegistry()
                        .registerOrGet(
                                "minecraft:block/oak_leaves",
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                16,
                                16,
                                alpha,
                                false);
        assertEquals(1, maskId);

        Map<ArenaPoolId, List<Long>> offsets = new EnumMap<>(ArenaPoolId.class);
        Map<ArenaPoolId, Integer> totalBytes = new EnumMap<>(ArenaPoolId.class);
        ArenaPoolBackend backend =
                new ArenaPoolBackend() {
                    @Override
                    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {}

                    @Override
                    public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
                        offsets.computeIfAbsent(pool, _ -> new ArrayList<>()).add(dstByteOffset);
                        totalBytes.merge(pool, src.remaining(), Integer::sum);
                    }

                    @Override
                    public void destroyAll() {}
                };

        int uploadedFirst = sync.syncMacroMasks(backend);
        assertEquals(1, uploadedFirst);
        assertEquals(
                MacroMaskHeaderLayout.BYTE_SIZE, totalBytes.get(ArenaPoolId.MACRO_MASK_HEADER));
        assertEquals(List.of(0L), offsets.get(ArenaPoolId.MACRO_MASK_HEADER));
        assertEquals(Integer.BYTES, totalBytes.get(ArenaPoolId.MACRO_MASK_WORD));
        assertEquals(List.of(0L), offsets.get(ArenaPoolId.MACRO_MASK_WORD));

        // Second sync without new registrations must be a no-op
        assertEquals(0, sync.syncMacroMasks(backend));

        // Register a second mask -> must upload header at byte offset 16 and word at offset 4
        int maskId2 =
                sync.macroMaskRegistry()
                        .registerOrGet(
                                "minecraft:block/short_grass",
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                16,
                                16,
                                alpha,
                                false);
        assertEquals(2, maskId2);
        assertEquals(1, sync.syncMacroMasks(backend));
        assertEquals(
                List.of(0L, (long) MacroMaskHeaderLayout.BYTE_SIZE),
                offsets.get(ArenaPoolId.MACRO_MASK_HEADER));
        assertEquals(List.of(0L, (long) Integer.BYTES), offsets.get(ArenaPoolId.MACRO_MASK_WORD));
    }

    @Test
    void registrySyncPacksDynamicAnimFramesAndDrivesStream2CollectionLifecycle() {
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        int animSlot =
                sync.dynamicAnimRegistry()
                        .register(
                                "minecraft:block/water_still",
                                new DynamicAnimFrameLayout.DynamicAnimFrame(
                                        0.0f, 0.0f, 0.0f, 0.0625f, 0.0625f, 0.0625f, 0.5f, 1));
        assertEquals(1, animSlot);

        ByteBuffer animBuf = sync.packDynamicAnimFrames();
        assertEquals(DynamicAnimFrameLayout.BYTE_SIZE, animBuf.remaining());
        DynamicAnimFrameLayout.DynamicAnimFrame decoded =
                DynamicAnimFrameLayout.readFrom(animBuf, 0);
        assertEquals(0.5f, decoded.blendFactor(), 1e-6f);

        DynamicCollectionController ctrl = sync.dynamicCollectionController();
        assertFalse(ctrl.shouldIntercept(DynamicCategory.ENTITY));

        sync.beginDynamicFrame(10L);
        assertTrue(ctrl.shouldIntercept(DynamicCategory.ENTITY));
        sync.recordDynamicQuad(
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        1f,
                        0f,
                        GeneralQuadLayout.packMeta(
                                GeneralQuadLayout.LAYER_OPAQUE,
                                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                                false,
                                true,
                                false,
                                false,
                                2,
                                false,
                                0),
                        1f,
                        0f,
                        0f,
                        0xFFFFFFFF,
                        0f,
                        1f,
                        0f,
                        0x00F0,
                        0f,
                        0f,
                        0.0625f,
                        0f,
                        0f,
                        0.0625f,
                        0,
                        0));
        int uploadedBytes = sync.endDynamicFrameAndUpload();
        assertEquals(GeneralQuadLayout.BYTE_SIZE, uploadedBytes);
        assertEquals(GeneralQuadLayout.BYTE_SIZE, sync.lastDynamicUploadBytes());
        assertFalse(ctrl.shouldIntercept(DynamicCategory.ENTITY));
    }

    @Test
    void gpuSessionExposesPhase3RegistrySync() {
        try (GpuRenderSession session = new GpuRenderSession()) {
            assertNotNull(
                    session.registrySync(), "GpuRenderSession must expose VoxelCRegistrySync");
        }
    }
}
