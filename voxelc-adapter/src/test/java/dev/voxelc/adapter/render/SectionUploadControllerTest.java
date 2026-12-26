package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.streaming.SectionSourceKind;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.SectionPos;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SectionUploadController} covering Chebyshev eviction distance and CPU-side
 * quad/occupancy/light/biome buffer packing.
 */
final class SectionUploadControllerTest {

    @Test
    void chebyshevDistXzComputesMaxAxisDeltaIgnoringY() {
        assertEquals(
                0,
                SectionUploadController.chebyshevDistXz(
                        new VmaRegionArena.SectionKey(3, 10, -2), 3, -2));
        assertEquals(
                5,
                SectionUploadController.chebyshevDistXz(
                        new VmaRegionArena.SectionKey(8, -4, 0), 3, -2));
        assertEquals(
                4,
                SectionUploadController.chebyshevDistXz(
                        new VmaRegionArena.SectionKey(3, 10, -2), 3, -6));
    }

    @Test
    void drainWithDualBudgetUnconditionallyDrainsMultiSectionSyncEditsPast2MsBudget() {
        SubchunkExtractor.BlockClassification solid = SubchunkExtractor.BlockClassification.SOLID;
        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        return (x == 0 && y == 0 && z == 0)
                                ? solid
                                : SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xF0;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }
                };
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            coordinator.enqueueSectionSync(
                    0, 0, 0, () -> SubchunkExtractor.extract(source, palette));
            coordinator.enqueueSectionSync(
                    0, 1, 0, () -> SubchunkExtractor.extract(source, palette));
            coordinator.enqueueSectionSync(
                    0, 2, 0, () -> SubchunkExtractor.extract(source, palette));

            AtomicInteger calls = new AtomicInteger();
            List<TerrainCoordinator.CompletedSection> drained = new ArrayList<>();
            int count =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            16,
                            SectionUploadController.DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                            1024L * 1024L,
                            2L * 1024L * 1024L,
                            () -> 0L,
                            () ->
                                    calls.getAndIncrement() == 0
                                            ? 0L
                                            : 10_000_000L, // jump +10ms past 2ms immediately
                            drained::add);
            assertEquals(3, count);
            assertEquals(
                    3,
                    drained.size(),
                    "Multi-section piston compileSync queue must drain unconditionally without 2ms truncation");
        }
    }

    @Test
    void packsVoxelAndGeneralQuadsAndSectionMetadataBuffersViaBackgroundPacker() {
        SectionUploadController controller = new SectionUploadController();
        boolean[] solid = new boolean[VoxelCoords.PADDED_VOLUME];
        solid[VoxelCoords.paddedIndex(0, 0, 0)] = true;
        boolean[] aoSolid = new boolean[VoxelCoords.PADDED_VOLUME];
        boolean[] lightBlocking = new boolean[VoxelCoords.PADDED_VOLUME];
        byte[] light = new byte[VoxelCoords.PADDED_VOLUME];
        light[5] = (byte) 0xAB;
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        palette[0] = 0x11223344;
        palette[2] = 0x55667788;
        SectionSnapshot snap =
                new SectionSnapshot(
                        solid,
                        aoSolid,
                        lightBlocking,
                        light,
                        palette,
                        1,
                        (_, _, _, _) -> new SectionSnapshot.FaceMaterial(1, 0, false));
        GeneralQuadLayout.GeneralQuad gq =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        0,
                        1f,
                        0f,
                        0f,
                        0xFFFFFFFF,
                        0f,
                        1f,
                        0f,
                        0,
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);
        SubchunkExtractor.ExtractedSection ext =
                new SubchunkExtractor.ExtractedSection(
                        snap,
                        new long[VoxelCoords.OCCUPANCY_WORDS],
                        Stream1QuadList.of(List.of(gq)),
                        0,
                        0);

        PackedSectionPayload packed =
                SectionPayloadPacker.packDirect(ext.snapshot(), ext.stream1().quads(), true);
        assertEquals(6 * QuadData.BYTE_SIZE, packed.voxelQuads().length);
        assertEquals(GeneralQuadLayout.BYTE_SIZE, packed.generalQuads().length);
        assertEquals((byte) 0xAB, packed.lightGrid()[5]);
        assertEquals(3 * Integer.BYTES, packed.biomePaletteBytes());
        ByteBuffer paletteBuf =
                ByteBuffer.wrap(packed.biomePalette()).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x11223344, paletteBuf.getInt(0));
        assertEquals(0x55667788, paletteBuf.getInt(2 * Integer.BYTES));

        // Verify SectionUploadController reuses BackgroundSectionPacker when packed == null
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 64, 4);
                TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            TerrainCoordinator.CompletedSection unpacked =
                    new TerrainCoordinator.CompletedSection(0, 1, 2, coordinator.worldEpoch(), ext);
            coordinator.drainPendingUploads(1);
            boolean uploaded = controller.uploadCompletedSectionForTest(arena, unpacked, 0, 0, 1L);
            assertTrue(uploaded);
            assertEquals(1, arena.residentCount());
        }
    }

    @Test
    void uploadsDirEndsAndStrictUniformLightInto64ByteSectionMeta() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaRegionArena arena = new VmaRegionArena(backend, 64, 4);

        byte[] uniformLight = new byte[VoxelCoords.PADDED_VOLUME];
        Arrays.fill(uniformLight, (byte) 0xD3); // sky=13, block=3
        SectionMetaLayout.LightUniformity detectedUniform =
                SectionMetaLayout.detectUniformLight(uniformLight);
        assertTrue(detectedUniform.uniform());
        assertEquals(0xD3, detectedUniform.packedLightByte());

        int[] dirEnds = {1, 2, 4, 4, 7, 9};
        SectionMetaLayout.Stream0LayoutHints hints =
                SectionMetaLayout.Stream0LayoutHints.of(dirEnds, detectedUniform);

        ByteBuffer quads =
                ByteBuffer.allocate(9 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer empty = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer lightBuf = ByteBuffer.wrap(uniformLight).order(ByteOrder.LITTLE_ENDIAN);

        var sec =
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(0, 1, 2),
                                        1L,
                                        _ -> true,
                                        _ -> 0)
                                .voxelQuads(quads, 9)
                                .generalQuads(empty, 0)
                                .lightGrid(lightBuf)
                                .biomePalette(empty)
                                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                .stream1Bounds(SectionMetaLayout.Stream1Bounds.EMPTY)
                                .stream0Hints(hints)
                                .build());

        ByteBuffer metaBuf = backend.poolBuffer(ArenaPoolId.SECTION_META);
        SectionMetaLayout.SectionMeta written =
                SectionMetaLayout.readFrom(
                        metaBuf, sec.sectionSlot() * SectionMetaLayout.BYTE_SIZE);
        assertTrue(SectionMetaLayout.hasUniformLight(written.lodAndFlags()));
        assertEquals(
                3, SectionMetaLayout.unpackUniformBlockLight(written.uniformLightAndReserved()));
        assertEquals(
                13, SectionMetaLayout.unpackUniformSkyLight(written.uniformLightAndReserved()));
        assertEquals(SectionMetaLayout.packDirEndPair(1, 2), written.voxelDirEnd01());
        assertEquals(SectionMetaLayout.packDirEndPair(4, 4), written.voxelDirEnd23());
        assertEquals(SectionMetaLayout.packDirEndPair(7, 9), written.voxelDirEnd45());

        uniformLight[17] = (byte) 0xE3;
        SectionMetaLayout.LightUniformity varied =
                SectionMetaLayout.detectUniformLight(uniformLight);
        assertFalse(varied.uniform());
        SectionMetaLayout.Stream0LayoutHints variedHints =
                SectionMetaLayout.Stream0LayoutHints.of(dirEnds, varied);
        arena.uploadSection(
                SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(1, 1, 2), 2L, _ -> true, _ -> 0)
                        .voxelQuads(quads, 9)
                        .generalQuads(empty, 0)
                        .lightGrid(ByteBuffer.wrap(uniformLight).order(ByteOrder.LITTLE_ENDIAN))
                        .biomePalette(empty)
                        .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                        .stream1Bounds(SectionMetaLayout.Stream1Bounds.EMPTY)
                        .stream0Hints(variedHints)
                        .build());
        SectionMetaLayout.SectionMeta variedMeta =
                SectionMetaLayout.readFrom(metaBuf, SectionMetaLayout.BYTE_SIZE);
        assertFalse(SectionMetaLayout.hasUniformLight(variedMeta.lodAndFlags()));
        assertEquals(
                0, SectionMetaLayout.unpackUniformBlockLight(variedMeta.uniformLightAndReserved()));
        assertEquals(
                0, SectionMetaLayout.unpackUniformSkyLight(variedMeta.uniformLightAndReserved()));
        assertEquals(
                SectionMetaLayout.BIOME_PALETTE_SLOT_NONE,
                SectionMetaLayout.unpackBiomePaletteSlot(variedMeta.uniformLightAndReserved()));
    }

    @Test
    void notifiesTransientBlockRemovalForBothNonEmptyAndEmptyUploadsWithTimestamp()
            throws Exception {
        SubchunkExtractor.BlockClassification solid = SubchunkExtractor.BlockClassification.SOLID;
        SubchunkExtractor.SubchunkSource solidSource =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        return (x == 1 && y == 1 && z == 1)
                                ? solid
                                : SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xF0;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }
                };
        SubchunkExtractor.SubchunkSource emptySource =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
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
                        return false;
                    }
                };
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);

        List<long[]> removals = new ArrayList<>();
        SectionUploadController controller =
                new SectionUploadController(
                        new SectionCompileHooks(),
                        (sectionNode, compileStartNanos) ->
                                removals.add(new long[] {sectionNode, compileStartNanos}));

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 64, 8);
                TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            long syncStartNs = 123_456_789L;
            long asyncStartNs = 987_654_321L;

            // 1. Sync non-empty section upload (e.g. falling block landed) -> notifies removal.
            coordinator.enqueueSectionSync(
                    2, 4, -3, syncStartNs, () -> SubchunkExtractor.extract(solidSource, palette));
            TerrainCoordinator.CompletedSection syncSec = coordinator.pollSyncUpload();
            assertEquals(syncStartNs, syncSec.compileStartNanos());
            assertTrue(controller.uploadCompletedSectionForTest(arena, syncSec, 0, 0, 1L));
            assertEquals(1, removals.size());
            assertEquals(SectionPos.asLong(2, 4, -3), removals.getFirst()[0]);
            assertEquals(syncStartNs, removals.getFirst()[1]);

            // 2. Async priority empty-section upload (e.g. creative-mode break of sole block) ->
            // still notifies removal!
            coordinator.enqueueSection(
                    2,
                    4,
                    -3,
                    true,
                    asyncStartNs,
                    () -> SubchunkExtractor.extract(emptySource, palette));
            TerrainCoordinator.CompletedSection asyncSec = null;
            for (int i = 0; i < 100 && asyncSec == null; i++) {
                asyncSec = coordinator.pollPriorityUpload();
                if (asyncSec == null) {
                    Thread.sleep(5);
                }
            }
            assertEquals(asyncStartNs, asyncSec.compileStartNanos());
            assertFalse(controller.uploadCompletedSectionForTest(arena, asyncSec, 0, 0, 2L));
            assertEquals(2, removals.size());
            assertEquals(SectionPos.asLong(2, 4, -3), removals.get(1)[0]);
            assertEquals(asyncStartNs, removals.get(1)[1]);

            // 3. Zero compileStartNanos must skip transient removal notification.
            coordinator.enqueueSectionSync(
                    5, 0, 5, 0L, () -> SubchunkExtractor.extract(solidSource, palette));
            TerrainCoordinator.CompletedSection zeroTsSec = coordinator.pollSyncUpload();
            assertTrue(controller.uploadCompletedSectionForTest(arena, zeroTsSec, 0, 0, 3L));
            assertEquals(2, removals.size());
        }
    }

    @Test
    void liveWorldNonZeroLodNeverUploadsToGpuAndPreservesLiveLod0() throws Exception {
        List<long[]> removals = new ArrayList<>();
        SectionUploadController controller =
                new SectionUploadController(
                        new SectionCompileHooks(),
                        (sectionNode, compileStartNanos) ->
                                removals.add(new long[] {sectionNode, compileStartNanos}));

        SubchunkExtractor.SubchunkSource solidSource =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        return (x == 1 && y == 4 && z == 1)
                                ? SubchunkExtractor.BlockClassification.SOLID
                                : SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xF0;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }
                };
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        var macroSec =
                new MacroVoxelDownsampler.DownsampledSection(
                        2,
                        new int[] {0x00000001, 0x00000002},
                        1,
                        new int[] {0xFFFFFFFF},
                        1,
                        0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        Stream1QuadList.EMPTY,
                        new int[0],
                        null,
                        List.of());
        var macroPayload =
                SectionPayloadPacker.packMacroSection(macroSec, (short) 0x7FFF, (byte) 0xF0);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 64, 8);
                TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            // Upload live LOD 0 first.
            coordinator.enqueueSectionSync(
                    8, 16, 0, 0L, () -> SubchunkExtractor.extract(solidSource, palette));
            assertTrue(
                    controller.uploadCompletedSectionForTest(
                            arena, coordinator.pollSyncUpload(), 8, 0, 1L));
            int slot = arena.findSectionSlot(8, 16, 0);
            assertTrue(slot >= 0);
            assertEquals(0, arena.sectionLodAtSlot(slot));

            // 1. Live-chunk .vclod guard (SectionSourceKind.VCLOD_CACHE) must NOT overwrite live
            // LOD 0.
            coordinator.enqueuePackedSection(
                    8, 16, 0, true, 0L, SectionSourceKind.VCLOD_CACHE, () -> macroPayload);
            TerrainCoordinator.CompletedSection liveGuardSec = null;
            for (int i = 0; i < 100 && liveGuardSec == null; i++) {
                liveGuardSec = coordinator.pollPriorityUpload();
                if (liveGuardSec == null) Thread.sleep(5);
            }
            assertFalse(controller.uploadCompletedSectionForTest(arena, liveGuardSec, 8, 0, 2L));
            assertEquals(0, arena.sectionLodAtSlot(arena.findSectionSlot(8, 16, 0)));

            // 2. Live-world pipeline invariant: SectionSourceKind.LIVE_WORLD must NEVER upload
            // lodLevel > 0 to GPU.
            coordinator.enqueuePackedSection(
                    8, 16, 0, true, 0L, SectionSourceKind.LIVE_WORLD, () -> macroPayload);
            TerrainCoordinator.CompletedSection blockedMacroSec = null;
            for (int i = 0; i < 100 && blockedMacroSec == null; i++) {
                blockedMacroSec = coordinator.pollPriorityUpload();
                if (blockedMacroSec == null) Thread.sleep(5);
            }
            assertFalse(
                    controller.uploadCompletedSectionForTest(arena, blockedMacroSec, 8, -17, 3L),
                    "SectionSourceKind.LIVE_WORLD must NEVER bypass RadialHorizonQuadtreeStreamer to upload LOD > 0");
            assertEquals(
                    0,
                    arena.sectionLodAtSlot(arena.findSectionSlot(8, 16, 0)),
                    "Rejected LIVE_WORLD LOD > 0 must leave existing resident slot intact");
            assertEquals(
                    0,
                    removals.size(),
                    "Zero compileStartNanos must never trigger transient block removal");
        }
    }

    @Test
    void unloadedVclodCacheDowngradesStaleLod0WhenLiveChunkIsUnloadedWhileProtectingLiveChunks()
            throws Exception {
        AtomicBoolean liveLoaded = new AtomicBoolean(true);
        SectionUploadController controller =
                new SectionUploadController(new SectionCompileHooks(), (_, _) -> {});
        controller.setLiveChunkLoadedChecker((cx, cz) -> liveLoaded.get());

        SubchunkExtractor.SubchunkSource solidSource =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        return (x == 1 && y == 4 && z == 1)
                                ? SubchunkExtractor.BlockClassification.SOLID
                                : SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xF0;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }
                };
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        var lod1Sec =
                new MacroVoxelDownsampler.DownsampledSection(
                        1,
                        new int[] {0x00000001, 0x00000002},
                        1,
                        new int[] {0xFFFFFFFF},
                        1,
                        0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        Stream1QuadList.EMPTY,
                        new int[0],
                        null,
                        List.of());
        var lod1Payload =
                SectionPayloadPacker.packMacroSection(lod1Sec, (short) 0x7FFF, (byte) 0xF0);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 64, 8);
                TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            coordinator.enqueueSectionSync(
                    8, 16, 0, 0L, () -> SubchunkExtractor.extract(solidSource, palette));
            assertTrue(
                    controller.uploadCompletedSectionForTest(
                            arena, coordinator.pollSyncUpload(), 8, 0, 1L));
            assertEquals(0, arena.sectionLodAtSlot(arena.findSectionSlot(8, 16, 0)));

            // While chunk is live-loaded, VCLOD_CACHE must NOT overwrite LOD 0.
            coordinator.enqueuePackedSection(
                    8, 16, 0, true, 0L, SectionSourceKind.VCLOD_CACHE, () -> lod1Payload);
            TerrainCoordinator.CompletedSection blockedSec = null;
            for (int i = 0; i < 100 && blockedSec == null; i++) {
                blockedSec = coordinator.pollPriorityUpload();
                if (blockedSec == null) Thread.sleep(5);
            }
            assertFalse(
                    controller.uploadCompletedSectionForTest(arena, blockedSec, 8, 0, 2L),
                    "Live-loaded LOD 0 chunk must never be overwritten by VCLOD_CACHE");
            assertEquals(0, arena.sectionLodAtSlot(arena.findSectionSlot(8, 16, 0)));

            // Once chunk unloads from ClientChunkCache, SectionUploadController (strictly L0_LIVE
            // pipe)
            // still rejects LOD > 0 (horizon nodes are exclusively owned by
            // NestedMonotoneResidencyController
            // via AdapterHorizonArenaPort), and rejects late-arriving LOD 0 uploads after L0 column
            // eviction.
            liveLoaded.set(false);
            coordinator.enqueuePackedSection(
                    8, 16, 0, true, 0L, SectionSourceKind.VCLOD_CACHE, () -> lod1Payload);
            TerrainCoordinator.CompletedSection unloadSec = null;
            for (int i = 0; i < 100 && unloadSec == null; i++) {
                unloadSec = coordinator.pollPriorityUpload();
                if (unloadSec == null) Thread.sleep(5);
            }
            assertFalse(
                    controller.uploadCompletedSectionForTest(arena, unloadSec, 8, -20, 3L),
                    "SectionUploadController must reject all LOD > 0 uploads (owned exclusively by AdapterHorizonArenaPort)");
            arena.evictChunkColumn(8, 0);
            assertEquals(-1, arena.findSectionSlot(8, 16, 0));

            // Late-arriving in-flight LOD 0 for an already-unloaded chunk must be dropped (never
            // re-install stale LOD 0!).
            coordinator.enqueueSectionSync(
                    8, 16, 0, 0L, () -> SubchunkExtractor.extract(solidSource, palette));
            assertFalse(
                    controller.uploadCompletedSectionForTest(
                            arena, coordinator.pollSyncUpload(), 8, -20, 4L),
                    "Late LOD 0 upload for an already-unloaded chunk must be rejected");
            assertEquals(
                    -1,
                    arena.findSectionSlot(8, 16, 0),
                    "Rejected late LOD 0 upload must leave evicted L0_LIVE slot absent");
        }
    }

    @Test
    void stage1BudgetsStayBoundedAndMinTwoUploadsPreventsStarvation() throws Exception {
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_SNAP_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1SnapshotBudgetNanos(
                        false, false, 400_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_SOLVER_BUDGET_MIN_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1SnapshotBudgetNanos(
                        false, false, -10_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_BOOTSTRAP_SNAP_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1SnapshotBudgetNanos(
                        true, false, 100_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_TELEPORT_SNAP_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1SnapshotBudgetNanos(
                        false, true, 500_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_UPLOAD_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1UploadBudgetNanos(
                        false, false, 400_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_TELEPORT_UPLOAD_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1UploadBudgetNanos(
                        false, true, 500_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_BOOTSTRAP_UPLOAD_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1UploadBudgetNanos(
                        true, false, 100_000L));
        assertEquals(
                0L,
                WorldStreamingStage1Coordinator.resolveStage1SolverBudgetNanos(
                        true, false, 100_000L),
                "Cold initial bootstrap retains unbounded solver budget");
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_TELEPORT_SOLVER_BUDGET_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1SolverBudgetNanos(
                        false, true, 500_000L),
                "Post-teleport grace bounds solver to 900 us (4x Pass #11) to stop multi-ms spikes without starving VVL catchup");
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_SOLVER_BUDGET_MAX_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1SolverBudgetNanos(
                        false, false, 500_000L));

        PackedSectionPayload emptyPayload = SectionPayloadPacker.emptyAirPayload(0);
        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            for (int i = 0; i < 5; i++) {
                coordinator.enqueuePackedSection(
                        i, 4, 0, false, 0L, SectionSourceKind.LIVE_WORLD, () -> emptyPayload);
            }
            for (int wait = 0; wait < 100 && coordinator.pendingUploadCount() < 5; wait++) {
                Thread.sleep(5);
            }
            AtomicInteger ticks = new AtomicInteger();
            List<TerrainCoordinator.CompletedSection> drained = new ArrayList<>();
            int count =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            16,
                            100_000L,
                            1024L * 1024L,
                            2L * 1024L * 1024L,
                            () -> 0L,
                            () -> ticks.getAndIncrement() == 0 ? 0L : 500_000L,
                            () -> false,
                            SectionUploadController.MIN_UPLOADS_BEFORE_TIME_BUDGET,
                            drained::add);
            assertEquals(
                    2,
                    count,
                    "Min-2 upload floor must prevent starvation while still bounding burst uploads");
            assertEquals(2, drained.size());
        }
    }
}
