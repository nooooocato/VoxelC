package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * L0 tests for Track {@code U3} {@code FR-4} {@link VclodV5Codec}: verifies 28 B header splitting
 * ({@code geometryEpoch} hard-drop vs {@code opticalPolicyHash} soft-serve {@code STALE}), shared
 * page {@code MaterialKey} + quantized {@code BiomePalette}, per-node {@code 1 B} {@code
 * nodeFullOpaque8}, {@code 2 m <= 256c} / {@code 4..16 m <= 512c} disk budget, CRC32 validation,
 * and zero-Java-heap off-heap {@code 16 B MacroCard16 -> 80 B GeneralQuad} decode.
 */
final class VclodV5CodecTest {

    @Test
    void headerHardDropsOnGeometryEpochMismatchAndSoftServesStaleOnOpticalPolicyHashMismatch() {
        ByteBuffer hdr =
                ByteBuffer.allocateDirect(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(hdr, 0, 2, 0xCAFE_BABEL, 4, 512, 0x12345678);

        VclodV5Codec.PageHeader valid =
                VclodV5Codec.parseAndValidateHeader(hdr, 0, 2, 0xCAFE_BABEL);
        assertEquals(VclodV5Codec.HeaderStatus.VALID, valid.status());
        assertTrue(valid.isUsable());
        assertFalse(valid.isStale());

        VclodV5Codec.PageHeader stale =
                VclodV5Codec.parseAndValidateHeader(hdr, 0, 2, 0xDEAD_BEEFL);
        assertEquals(VclodV5Codec.HeaderStatus.STALE_OPTICAL_POLICY, stale.status());
        assertTrue(
                stale.isUsable(),
                "Optical policy hash mismatch must soft-serve STALE while rebaking");
        assertTrue(stale.isStale());

        VclodV5Codec.PageHeader dropped =
                VclodV5Codec.parseAndValidateHeader(hdr, 0, 3, 0xCAFE_BABEL);
        assertEquals(VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH, dropped.status());
        assertFalse(dropped.isUsable(), "Geometry epoch mismatch must hard-drop");

        // Enforce disk budget: LOD 1 (2 m) <= 256c, LOD 2..4 (4..16 m) <= 512c.
        assertTrue(VclodV5Codec.isLodAllowedAtRadiusChunks(1, 256));
        assertFalse(
                VclodV5Codec.isLodAllowedAtRadiusChunks(1, 257),
                "2 m LOD 1 must reject beyond 256c");
        assertTrue(VclodV5Codec.isLodAllowedAtRadiusChunks(2, 512));
        assertTrue(VclodV5Codec.isLodAllowedAtRadiusChunks(4, 512));
        assertFalse(VclodV5Codec.isLodAllowedAtRadiusChunks(4, 513));
    }

    @Test
    void batchedPageRoundTripsStream0MacroCard16AndNodeFullOpaque8IntoOffHeapScratch() {
        long nk0 = PackedNodeKey.fromSection(1, 4, 4, 8);
        long nk1 = PackedNodeKey.fromSection(1, 6, 4, 8);

        int vq0W0 = QuadData.packWord0Raw(0, 2, 0, 4, 4, 2, 0xF0, true);
        int vq0W1 = QuadData.packWord1Raw(15, false, false, 1, 3, 1);
        int[] voxelQuads0 = {vq0W0, vq0W1};

        int cardW0 = MacroCard16.packW0(4, 8, 12, 4, MacroCard16.BIAS_HULL_OUTSET);
        int cardW1 = MacroCard16.packW1(8, 12, 22, GeneralQuadLayout.LAYER_CUTOUT, true, false);
        int cardW2 = MacroCard16.packW2(0x79C05A, MacroCard16.encodeSurvivalDistMeters(390.0f));
        int cardW3 =
                MacroCard16.packW3(
                        15,
                        4,
                        0,
                        0,
                        0,
                        MacroCard16.PRIO_P1_FENCE_GRATE,
                        1,
                        false,
                        false,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5);
        int[] cards0 = {cardW0, cardW1, cardW2, cardW3};

        int[] localBiome0 = {0xFFFFFFFF, 0xFF79C05A};
        int[] localBiome1 = {
            0xFFFFFFFF, 0xFF79C15B
        }; // near-identical -> shares quantized page palette slot!

        VclodV5Codec.PageNodeEntry e0 =
                new VclodV5Codec.PageNodeEntry(
                        nk0,
                        (byte) 1,
                        (byte) 0xA5,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 96,
                        voxelQuads0,
                        cards0,
                        localBiome0);
        VclodV5Codec.PageNodeEntry e1 =
                new VclodV5Codec.PageNodeEntry(
                        nk1,
                        (byte) 1,
                        (byte) 0xFF,
                        (byte) 0xE2,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 80,
                        new int[] {vq0W0, vq0W1},
                        new int[0],
                        localBiome1);

        VclodCodec.ReusableByteBuffer out = new VclodCodec.ReusableByteBuffer(4096);
        int rawLen =
                VclodV5Codec.encodeRawPage(List.of(e0, e1), VclodCodec.IDENTITY_KEY_LOOKUP, out);
        ByteBuffer rawDirect = ByteBuffer.allocateDirect(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        rawDirect.put(out.array(), 0, rawLen);
        rawDirect.flip();

        int crc = VclodV5Codec.computeCrc32(rawDirect, 0, rawLen);
        assertEquals(crc, VclodV5Codec.computeCrc32(rawDirect, 0, rawLen));

        // 1. Heap round-trip verifies lossless MacroCard16, nodeFullOpaque8, and shared
        // BiomePalette deduplication.
        VclodV5Codec.DecodedPage decoded =
                VclodV5Codec.decodeRawPage(
                        rawDirect, 0, rawLen, 2, VclodCodec.IDENTITY_ID_RESOLVER);
        assertEquals(
                2,
                decoded.sharedBiomePaletteCount(),
                "Near-identical biome colors across 2 nodes must deduplicate into shared page BiomePalette");
        assertEquals(2, decoded.nodes().size());
        assertEquals((byte) 0xA5, decoded.nodes().getFirst().nodeFullOpaque8());
        assertEquals((byte) 0xFF, decoded.nodes().get(1).nodeFullOpaque8());
        assertArrayEquals(cards0, decoded.nodes().getFirst().macroCards16());
        assertEquals(64, decoded.nodes().getFirst().minWorldY());
        assertEquals(96, decoded.nodes().getFirst().maxWorldY());

        // 2. Off-heap decode directly expands 16 B MacroCard16 -> 80 B GeneralQuad into direct
        // ByteBuffer.
        VclodV5Codec.OffHeapPageDecodeScratch scratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        int count =
                VclodV5Codec.decodeRawPageIntoOffHeap(
                        rawDirect, 0, rawLen, 2, VclodCodec.IDENTITY_ID_RESOLVER, null, scratch);
        assertEquals(2, count);
        assertEquals(1, scratch.entryVoxelQuadCount(0));
        assertEquals(1, scratch.entryGeneralQuadCount(0));
        assertEquals(GeneralQuadLayout.BYTE_SIZE, scratch.generalQuadBuffer().remaining());
        GeneralQuadLayout.GeneralQuad expanded =
                MacroCard16.readGeneralQuad(scratch.generalQuadBuffer(), 0);
        assertEquals(22, GeneralQuadLayout.materialId(expanded.packedMeta()));
        assertEquals(1, (expanded.auxFlags() >>> 24) & 0xF);

        // 3. Steady-state zero-Java-heap off-heap decode verification via ThreadMXBean.
        ThreadMXBean tmx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (tmx.isThreadAllocatedMemorySupported() && tmx.isThreadAllocatedMemoryEnabled()) {
            // Warm up cache + JIT.
            for (int w = 0; w < 8; w++) {
                VclodV5Codec.decodeRawPageIntoOffHeap(
                        rawDirect, 0, rawLen, 2, VclodCodec.IDENTITY_ID_RESOLVER, null, scratch);
                VclodV5Codec.computeCrc32(rawDirect, 0, rawLen, scratch.reusableCrc32());
            }
            long tid = Thread.currentThread().threadId();
            long before = tmx.getThreadAllocatedBytes(tid);
            for (int r = 0; r < 10; r++) {
                VclodV5Codec.computeCrc32(rawDirect, 0, rawLen, scratch.reusableCrc32());
                VclodV5Codec.decodeRawPageIntoOffHeap(
                        rawDirect, 0, rawLen, 2, VclodCodec.IDENTITY_ID_RESOLVER, null, scratch);
            }
            long after = tmx.getThreadAllocatedBytes(tid);
            assertEquals(
                    0L,
                    after - before,
                    "Steady-state off-heap .vclod v5 decode + CRC32 must allocate strictly 0 B on Java heap");
        }
    }

    @Test
    void rollupStream0Quads2x2x2FoldsAllEightChildOctantsNotJustRepresentative() {
        VclodV5Codec.PageNodeEntry[] kids = new VclodV5Codec.PageNodeEntry[8];
        // Place distinct solid top quads in octant 0 (ox=0,oy=0,oz=0) and octant 7
        // (ox=1,oy=1,oz=1).
        QuadData q0 =
                new QuadData(
                        2, 2, 2, 2, 2, QuadDirection.UP, 3, 3, 3, 3, false, 11, false, 0, false, 0);
        QuadData q7 =
                new QuadData(
                        4, 4, 4, 2, 2, QuadDirection.UP, 3, 3, 3, 3, false, 22, false, 0, false, 0);
        kids[0] =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(1, 0, 0, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 0,
                        (short) 31,
                        new int[] {q0.packWord0(), q0.packWord1()},
                        new int[0],
                        new int[] {0xFFFFFFFF});
        kids[7] =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(1, 2, 2, 2),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 32,
                        (short) 63,
                        new int[] {q7.packWord0(), q7.packWord1()},
                        new int[0],
                        new int[] {0xFFFFFFFF});

        VclodV5Codec.RolledUpStream0 rolled = VclodV5Codec.rollupStream0Quads2x2x2(kids, 2);
        int[] vq = rolled.packedVoxelQuads();
        boolean sawMat11 = false;
        boolean sawMat22 = false;
        for (int i = 0; i + 1 < vq.length; i += 2) {
            int mat = vq[i + 1] & 0xFFFF;
            if (mat == 11) sawMat11 = true;
            if (mat == 22) sawMat22 = true;
        }
        assertTrue(
                sawMat11 && sawMat22,
                "2x2x2 Stream-0 rollup must preserve geometry from all occupied child octants (saw 11="
                        + sawMat11
                        + ", 22="
                        + sawMat22
                        + ")");
    }

    @Test
    void multiChunkLod1Shift0RollupPreservesAllEightOctantsThroughLod4() {
        // Build a 4x4 chunk (64 m) grid of 16 distinct LOD 1 nodeShift=0 (16 m) sections at sy=4..5
        // so every 32 m octant inside the 64 m LOD 2 parent has distinct geometry and MacroCard16
        // proxies.
        List<VclodV5Codec.PageNodeEntry> lod1Shift0 = new ArrayList<>();
        Set<Integer> expectedMaterials = new HashSet<>();
        int nextMat = 101;
        for (int sy = 4; sy <= 5; sy++) {
            for (int sz = 0; sz < 4; sz++) {
                for (int sx = 0; sx < 4; sx++) {
                    int mat = nextMat++;
                    expectedMaterials.add(mat);
                    // Cover the full 8x8 horizontal slab (0..7) at y=0..3 inside this 16m LOD 1
                    // section.
                    QuadData topQ =
                            new QuadData(
                                    0,
                                    3,
                                    0,
                                    8,
                                    8,
                                    QuadDirection.UP,
                                    3,
                                    3,
                                    3,
                                    3,
                                    false,
                                    mat,
                                    false,
                                    0,
                                    false,
                                    0);
                    int cardW0 = MacroCard16.packW0(8, 12, 8, 4, MacroCard16.BIAS_NONE);
                    int cardW1 =
                            MacroCard16.packW1(
                                    8, 8, mat, GeneralQuadLayout.LAYER_CUTOUT, true, false);
                    int cardW2 =
                            MacroCard16.packW2(
                                    0xFFFFFF, MacroCard16.encodeSurvivalDistMeters(380.0f));
                    int cardW3 =
                            MacroCard16.packW3(
                                    15,
                                    0,
                                    0,
                                    0,
                                    0,
                                    MacroCard16.PRIO_P1_FENCE_GRATE,
                                    1,
                                    false,
                                    false,
                                    GeneralQuadLayout.ALPHA_CUTOFF_0_5);
                    lod1Shift0.add(
                            new VclodV5Codec.PageNodeEntry(
                                    PackedNodeKey.fromSection(0, sx, sy, sz),
                                    (byte) 1,
                                    (byte) 0,
                                    (byte) 0xF0,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    (short) (sy << 4),
                                    (short) ((sy << 4) + 15),
                                    new int[] {topQ.packWord0(), topQ.packWord1()},
                                    new int[] {cardW0, cardW1, cardW2, cardW3},
                                    new int[] {0xFFFFFFFF}));
                }
            }
        }

        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(lod1Shift0, 2);
        assertEquals(
                1, lod2.size(), "4x2x4 shift-0 sections must fold into 1 LOD 2 (64 m) super-node");
        VclodV5Codec.PageNodeEntry node2 = lod2.getFirst();
        assertEquals(2, PackedNodeKey.nodeShift(node2.nodeKey()));
        Set<Integer> seenMaterials = new HashSet<>();
        int[] vq2 = node2.packedVoxelQuads();
        for (int i = 0; i + 1 < vq2.length; i += 2) {
            seenMaterials.add(vq2[i + 1] & 0xFFFF);
        }
        // Every single one of the 32 distinct shift-0 sections (16 chunks x 2 Y levels, 8 octants
        // per 32 m) must survive!
        assertEquals(
                expectedMaterials.size(),
                seenMaterials.size(),
                "LOD 1 (shift 0) -> LOD 2 (shift 2) rollup lost octants: expected "
                        + expectedMaterials.size()
                        + " distinct materials, got "
                        + seenMaterials.size());
        // Verify MacroCard16 cards from multiple 16m octants survived with non-overlapping shifted
        // origins > 128 Q (32 m).
        int[] cards2 = node2.macroCards16();
        assertTrue(
                cards2.length >= 16 * MacroCard16.INT_STRIDE,
                "Expected cards from across the 4x4 chunk footprint, got " + (cards2.length / 4));
        boolean sawFarHalfX = false;
        boolean sawFarHalfZ = false;
        for (int i = 0; i + 3 < cards2.length; i += 4) {
            if (MacroCard16.unpackOxQ(cards2[i]) >= 128) sawFarHalfX = true;
            if (MacroCard16.unpackOzQ(cards2[i]) >= 128) sawFarHalfZ = true;
        }
        assertTrue(
                sawFarHalfX && sawFarHalfZ,
                "LOD 2 MacroCard16 origins must span full 64 m extent (>= 128 Q on X and Z)");

        // Continue rolling up to LOD 3 and LOD 4 cleanly.
        List<VclodV5Codec.PageNodeEntry> lod3 = VclodV5Codec.rollupLodLevel(lod2, 3);
        assertEquals(1, lod3.size());
        assertEquals(3, PackedNodeKey.nodeShift(lod3.getFirst().nodeKey()));
        assertTrue(
                lod3.getFirst().packedVoxelQuads().length >= 2,
                "LOD 3 must preserve Stream-0 geometry");
        assertEquals(0, lod3.getFirst().macroCards16().length, "LOD 3 stays 100% Stream 0");

        List<VclodV5Codec.PageNodeEntry> lod4 = VclodV5Codec.rollupLodLevel(lod3, 4);
        assertEquals(1, lod4.size());
        assertEquals(4, PackedNodeKey.nodeShift(lod4.getFirst().nodeKey()));
        assertTrue(
                lod4.getFirst().packedVoxelQuads().length >= 2,
                "LOD 4 must preserve Stream-0 geometry");
    }

    private static float evalGpuTopDropMeters(
            int topDrop4, boolean macroFluidInset, int cellShift) {
        if (cellShift == 0) {
            return 0.0f;
        }
        float cellScale = (float) (1 << cellShift);
        return (topDrop4 & 0xF) * (cellScale * 0.0625f)
                + (macroFluidInset ? QuadData.FLUID_SURFACE_INSET_METERS : 0.0f);
    }

    private static BlockStateDescriptorTable terrainAndWaterDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        b.set(
                1,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF888888,
                0f,
                0f);
        b.set(
                2,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0,
                0,
                1.0f,
                12,
                13,
                0,
                0xFF909090,
                0f,
                0f);
        b.set(
                3,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                11,
                11,
                0,
                0xFFB8B8B8,
                0f,
                0f);
        return b.build();
    }

    private static List<VclodV5Codec.PageNodeEntry> buildFlatLod1TileNxN(
            BlockStateDescriptorTable table,
            int sectionY,
            int localMaxBlockY,
            int surfaceStateId,
            int baseStateId,
            int sideChunks) {
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = -1; z <= 16; z++) {
            for (int x = -1; x <= 16; x++) {
                for (int y = -1; y <= localMaxBlockY; y++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] =
                            (y == localMaxBlockY) ? surfaceStateId : baseStateId;
                }
            }
        }
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        sectionY,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        states,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection ds =
                MacroVoxelDownsampler.downsampleSectionSnapshot(snap, 1, table, 0xFF45B040);
        int[] trimmedPal = Arrays.copyOf(ds.biomePalette(), ds.biomePaletteCount());
        List<VclodV5Codec.PageNodeEntry> out = new ArrayList<>(sideChunks * sideChunks);
        for (int sz = 0; sz < sideChunks; sz++) {
            for (int sx = 0; sx < sideChunks; sx++) {
                out.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, sectionY, sz),
                                (byte) 1,
                                (byte) 0,
                                ds.uniformLight(),
                                ds.visibilityMask(),
                                (short) (sectionY << 4),
                                (short) ((sectionY << 4) + 15),
                                ds.packedVoxelQuads(),
                                ds.macroCards16(),
                                trimmedPal));
            }
        }
        return out;
    }

    private static List<VclodV5Codec.PageNodeEntry> buildFlatLod1Tile4x4(
            BlockStateDescriptorTable table,
            int sectionY,
            int localMaxBlockY,
            int surfaceStateId,
            int baseStateId) {
        return buildFlatLod1TileNxN(
                table, sectionY, localMaxBlockY, surfaceStateId, baseStateId, 4);
    }

    private static float maxUpWorldY(VclodV5Codec.PageNodeEntry node, int lod) {
        int originY = PackedNodeKey.originSectionY(node.nodeKey()) << 4;
        float lodScale = (float) (1 << lod);
        float maxY = Float.NEGATIVE_INFINITY;
        int[] vq = node.packedVoxelQuads();
        for (int i = 0; i + 1 < vq.length; i += 2) {
            QuadData q = QuadData.unpack(vq[i], vq[i + 1]);
            if (q.direction() == QuadDirection.UP) {
                float topY =
                        originY
                                + (q.y() + 1) * lodScale
                                - evalGpuTopDropMeters(q.topDrop4(), q.centerOccluded(), lod);
                if (topY > maxY) {
                    maxY = topY;
                }
            }
        }
        return maxY;
    }

    @Test
    void lod1ToLod4RollupPreservesExactSolidElevationAndWaterSurfaceLevelWithoutCliffsOrGaps() {
        BlockStateDescriptorTable table = terrainAndWaterDescriptors();

        // 1. Solid flat terrain at every height modulo 8 inside sy=4 (Y=64..71) MUST keep exact top
        // Y (Y+1.0 m)
        // across LOD 1 -> LOD 2 -> LOD 3 -> LOD 4 with 0.0 m cliff step!
        for (int ly = 0; ly < 8; ly++) {
            float expectedTopY = 64.0f + ly + 1.0f;
            List<VclodV5Codec.PageNodeEntry> lod1 = buildFlatLod1Tile4x4(table, 4, ly, 2, 1);
            assertEquals(
                    expectedTopY,
                    maxUpWorldY(lod1.getFirst(), 1),
                    1e-4f,
                    "LOD 1 solid topY mismatch at ly=" + ly);

            List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(lod1, 2);
            assertEquals(1, lod2.size());
            assertEquals(
                    expectedTopY,
                    maxUpWorldY(lod2.getFirst(), 2),
                    1e-4f,
                    "LOD 1->2 rollup introduced steep solid cliff step at Y=" + (64 + ly));

            List<VclodV5Codec.PageNodeEntry> lod3 = VclodV5Codec.rollupLodLevel(lod2, 3);
            assertEquals(1, lod3.size());
            assertEquals(
                    expectedTopY,
                    maxUpWorldY(lod3.getFirst(), 3),
                    1e-4f,
                    "LOD 2->3 rollup introduced solid cliff step at Y=" + (64 + ly));

            List<VclodV5Codec.PageNodeEntry> lod4 = VclodV5Codec.rollupLodLevel(lod3, 4);
            assertEquals(1, lod4.size());
            assertEquals(
                    expectedTopY,
                    maxUpWorldY(lod4.getFirst(), 4),
                    1e-4f,
                    "LOD 3->4 rollup introduced solid cliff step at Y=" + (64 + ly));
        }

        // 2. Full 8x8 chunk (128 m) ocean water at sea level Y=62 (sy=3, ly=14 -> odd cy=7)
        // AND mountain lake Y=128 (sy=8, ly=0 -> even cy=0) MUST stay at exact Vanilla MC 26.3
        // water level
        // (Y + 8/9 - 0.001 = Y + 0.8878889 m) across LOD 1 -> LOD 2 -> LOD 3 (0.0 m gap!) and cull
        // horizontal water side faces!
        int[][] waterCases = {{3, 14}, {8, 0}};
        for (int[] wc : waterCases) {
            int sy = wc[0];
            int ly = wc[1];
            float expectedWaterTopY = (sy << 4) + ly + (1.0f - QuadData.FLUID_SURFACE_INSET_METERS);
            List<VclodV5Codec.PageNodeEntry> lod1 = buildFlatLod1TileNxN(table, sy, ly, 3, 3, 8);
            assertEquals(
                    expectedWaterTopY,
                    maxUpWorldY(lod1.getFirst(), 1),
                    1e-4f,
                    "LOD 1 water topY mismatch");

            List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(lod1, 2);
            assertEquals(4, lod2.size());
            assertEquals(
                    expectedWaterTopY,
                    maxUpWorldY(lod2.getFirst(), 2),
                    1e-4f,
                    "LOD 1->2 water surface dropped / broke parity at Y=" + ((sy << 4) + ly));

            List<VclodV5Codec.PageNodeEntry> lod3 = VclodV5Codec.rollupLodLevel(lod2, 3);
            assertEquals(1, lod3.size());
            assertEquals(
                    expectedWaterTopY,
                    maxUpWorldY(lod3.getFirst(), 3),
                    1e-4f,
                    "LOD 2->3 water surface gap detected at Y=" + ((sy << 4) + ly));

            for (VclodV5Codec.PageNodeEntry waterNode : List.of(lod2.getFirst(), lod3.getFirst())) {
                int[] vq = waterNode.packedVoxelQuads();
                boolean sawUpWater = false;
                for (int i = 0; i + 1 < vq.length; i += 2) {
                    QuadData q = QuadData.unpack(vq[i], vq[i + 1]);
                    assertFalse(
                            q.direction() != QuadDirection.UP
                                    && q.direction() != QuadDirection.DOWN,
                            "Rolled-up full ocean tile must cull horizontal side faces, saw "
                                    + q.direction());
                    if (q.direction() == QuadDirection.UP) {
                        sawUpWater = true;
                        assertTrue(
                                q.centerOccluded(),
                                "LOD 2/3 water UP quad must preserve FLAG_MACRO_FLUID_INSET");
                    }
                }
                assertTrue(sawUpWater, "Expected water UP quad at LOD " + waterNode.lodLevel());
            }

            List<VclodV5Codec.PageNodeEntry> lod4 = VclodV5Codec.rollupLodLevel(lod3, 4);
            assertEquals(1, lod4.size());
            assertEquals(
                    expectedWaterTopY,
                    maxUpWorldY(lod4.getFirst(), 4),
                    1e-4f,
                    "LOD 4 water surface must match exact 62.8879m parity via word1[16] macroFluidInset");
        }

        // 2b. fine1m (16^3, 1m cells) ocean water at even Y=62 (sy=3, ly=14) MUST preserve exact
        // 62.8879m
        // elevation (0.0m lift!) across BOTH zero-I/O foldSingleFine1mTo2m AND LOD 1 -> 2 -> 3 -> 4
        // rollup.
        {
            int sy = 3;
            int ly = 14;
            float expectedWaterTopY = (sy << 4) + ly + (1.0f - QuadData.FLUID_SURFACE_INSET_METERS);
            QuadData fineWaterUp =
                    new QuadData(
                            0,
                            ly,
                            0,
                            16,
                            16,
                            QuadDirection.UP,
                            3,
                            3,
                            3,
                            3,
                            true,
                            11,
                            true,
                            1,
                            false,
                            0);
            int[] fineQuads = {fineWaterUp.packWord0(), fineWaterUp.packWord1()};
            int[] finePal = {0xFFFFFFFF, 0x2843D5EE};
            List<VclodV5Codec.PageNodeEntry> fineLod1 = new ArrayList<>();
            for (int cz = 0; cz < 4; cz++) {
                for (int cx = 0; cx < 4; cx++) {
                    long nk = PackedNodeKey.fromSection(0, cx, sy, cz);
                    fineLod1.add(
                            new VclodV5Codec.PageNodeEntry(
                                    nk,
                                    (byte) 1,
                                    (byte) 0,
                                    (byte) 0xF0,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    (short) (sy << 4),
                                    (short) ((sy << 4) + 15),
                                    fineQuads,
                                    new int[0],
                                    finePal,
                                    new byte[0],
                                    true));
                }
            }
            // Path A: zero-I/O foldSingleFine1mPageNodeTo2m (LOD 1 fine1m -> LOD 1 2m)
            VclodV5Codec.PageNodeEntry folded2m =
                    VclodV5Codec.foldSingleFine1mPageNodeTo2m(fineLod1.getFirst());
            assertFalse(folded2m.fine1m(), "Folded entry must be 2m (fine1m=false)");
            assertEquals(
                    expectedWaterTopY,
                    maxUpWorldY(folded2m, 1),
                    1e-4f,
                    "foldSingleFine1mPageNodeTo2m must NOT lift even-Y fine1m water from 62.8879m to 63.8879m");

            // Path B: direct LOD 1 fine1m -> LOD 2 -> LOD 3 -> LOD 4 rollup
            List<VclodV5Codec.PageNodeEntry> fineLod2 = VclodV5Codec.rollupLodLevel(fineLod1, 2);
            assertEquals(1, fineLod2.size());
            assertEquals(
                    expectedWaterTopY,
                    maxUpWorldY(fineLod2.getFirst(), 2),
                    1e-4f,
                    "LOD 1(fine1m)->2 rollup must NOT lift even-Y water from 62.8879m to 63.8879m");
            List<VclodV5Codec.PageNodeEntry> fineLod3 = VclodV5Codec.rollupLodLevel(fineLod2, 3);
            assertEquals(1, fineLod3.size());
            assertEquals(
                    expectedWaterTopY,
                    maxUpWorldY(fineLod3.get(0), 3),
                    1e-4f,
                    "LOD 2->3 rollup of fine1m water must stay at exact 62.8879m");
            List<VclodV5Codec.PageNodeEntry> fineLod4 = VclodV5Codec.rollupLodLevel(fineLod3, 4);
            assertEquals(1, fineLod4.size());
            assertEquals(
                    expectedWaterTopY,
                    maxUpWorldY(fineLod4.get(0), 4),
                    1e-4f,
                    "LOD 3->4 rollup of fine1m water must stay at exact 62.8879m");
        }

        // 3. Mixed shoreline inside same 4 m LOD 2 cell: higher solid grass (Y=63, top=64.0) next
        // to water (Y=62, top=62.8879)
        // must keep solid elevation (64.0 m) without fluidInset contamination.
        VclodV5Codec.PageNodeEntry[] mixed = new VclodV5Codec.PageNodeEntry[8];
        QuadData grassQ =
                new QuadData(
                        0, 7, 0, 1, 1, QuadDirection.UP, 3, 3, 3, 3, true, 12, false, 1, false, 0);
        QuadData waterQ =
                new QuadData(
                        1,
                        7,
                        0,
                        1,
                        1,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        true,
                        11,
                        true,
                        2,
                        false,
                        QuadData.packScaledTopDrop4(1, 2));
        mixed[0] =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(1, 0, 2, 0),
                        (byte) 1,
                        (byte) 0x0F,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 48,
                        (short) 63,
                        new int[] {
                            waterQ.packWord0(),
                            waterQ.packWord1(),
                            grassQ.packWord0(),
                            grassQ.packWord1()
                        },
                        new int[0],
                        new int[] {0xFFFFFFFF, 0xFF45B040, 0x643F76E4});
        VclodV5Codec.RolledUpStream0 mixedRolled = VclodV5Codec.rollupStream0Quads2x2x2(mixed, 2);
        boolean sawCleanSolidShore = false;
        int[] mvq = mixedRolled.packedVoxelQuads();
        for (int i = 0; i + 1 < mvq.length; i += 2) {
            QuadData q = QuadData.unpack(mvq[i], mvq[i + 1]);
            if (q.direction() == QuadDirection.UP && q.x() == 0 && q.y() == 3 && q.z() == 0) {
                assertEquals(
                        12,
                        q.materialId(),
                        "Higher solid shore must beat lower water in same 4 m cell");
                assertEquals(
                        0,
                        q.topDrop4(),
                        "Solid shore at Y=63 must keep exact topDrop4=0 without fluidInset");
                sawCleanSolidShore = true;
            }
        }
        assertTrue(sawCleanSolidShore, "Expected rolled-up shoreline grass UP quad at (0, 3, 0)");
    }

    @Test
    void encodeRawPageKeepsFloraSplatInTerrainQuantDomainAndDecodeDropsZeroMatCards() {
        // Two flora-splat colors with covAlpha=0x80 that differ in 5-5-5 terrain RGB (r5=15 vs 14)
        // but COLLIDE in 4-4-4 water quantization (r4=7 vs 7).
        int floraArgbA = 0x8078C058;
        int floraArgbB = 0x8070C058;
        QuadData floraA =
                new QuadData(
                        0, 0, 0, 1, 1, QuadDirection.UP, 3, 3, 3, 3, true, 12, false, 1, true, 0);
        QuadData floraB =
                new QuadData(
                        1, 0, 0, 1, 1, QuadDirection.UP, 3, 3, 3, 3, true, 12, false, 2, true, 0);
        // Include one MacroCard16 whose MaterialKey will resolve to 0 (missing in switched resource
        // pack).
        int cardW0 =
                MacroCard16.packW0(4, 4, 4, MacroCard16.ORIENT_DIAGONAL_A, MacroCard16.BIAS_NONE);
        int cardW1 = MacroCard16.packW1(4, 16, 99, GeneralQuadLayout.LAYER_CUTOUT, true, true);
        int cardW2 = MacroCard16.packW2(0xFFFFFF, 0xFF);
        int cardW3 =
                MacroCard16.packW3(
                        15, 0, 0, 0, 0, MacroCard16.PRIO_P2_BAMBOO_VINE, 0, false, false, 1);

        VclodV5Codec.PageNodeEntry node =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        new int[] {
                            floraA.packWord0(),
                            floraA.packWord1(),
                            floraB.packWord0(),
                            floraB.packWord1()
                        },
                        new int[] {cardW0, cardW1, cardW2, cardW3},
                        new int[] {0xFFFFFFFF, floraArgbA, floraArgbB});

        VclodCodec.ReusableByteBuffer buf = new VclodCodec.ReusableByteBuffer(4096);
        int rawLen = VclodV5Codec.encodeRawPage(List.of(node), VclodCodec.IDENTITY_KEY_LOOKUP, buf);

        ByteBuffer rawDirect = ByteBuffer.allocateDirect(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        rawDirect.put(buf.array(), 0, rawLen).flip();

        VclodV5Codec.DecodedPage decoded =
                VclodV5Codec.decodeRawPage(
                        rawDirect, 0, rawLen, 1, VclodCodec.IDENTITY_ID_RESOLVER);
        VclodV5Codec.PageNodeEntry out = decoded.nodes().getFirst();
        QuadData outA = QuadData.unpack(out.packedVoxelQuads()[0], out.packedVoxelQuads()[1]);
        QuadData outB = QuadData.unpack(out.packedVoxelQuads()[2], out.packedVoxelQuads()[3]);
        assertTrue(
                outA.biomeColorIdx() != outB.biomeColorIdx(),
                "FLAG_FLORA_SPLAT entries must use 5-5-5 terrain quantization, NOT 4-4-4 water quantization");

        // Off-heap decode where mat 99 resolves to 0 must cleanly drop the sentinel card (0
        // GeneralQuads).
        VclodV5Codec.OffHeapPageDecodeScratch scratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        VclodV5Codec.decodeRawPageIntoOffHeap(
                rawDirect,
                0,
                rawLen,
                1,
                key ->
                        "mat:99".equals(key.spriteKey())
                                ? 0
                                : VclodCodec.IDENTITY_ID_RESOLVER.resolveMaterialId(key),
                null,
                scratch);
        assertEquals(
                0,
                scratch.entryGeneralQuadCount(0),
                "Decoded MacroCard16 whose MaterialKey resolves to 0 must be dropped instead of emitting missingno");
    }

    @Test
    void unresolvedNegativeMaterialIdMapsToZeroNot65535And16BitCardMatIdSurvivesRoundTrip() {
        int highMat = 5000; // > 4095 (exceeds 12-bit page palette index)
        QuadData q =
                new QuadData(
                        0, 0, 0, 1, 1, QuadDirection.UP, 3, 3, 3, 3, false, 12, false, 0, false, 0);
        int cardW0 =
                MacroCard16.packW0(4, 4, 4, MacroCard16.ORIENT_DIAGONAL_A, MacroCard16.BIAS_NONE);
        int cardW1 = MacroCard16.packW1(4, 16, highMat, GeneralQuadLayout.LAYER_CUTOUT, true, true);
        int cardW2 = MacroCard16.packW2(0xFFFFFF, 0xFF);
        int cardW3 =
                MacroCard16.packRuntimeMatHi4(
                        MacroCard16.packW3(
                                15,
                                0,
                                0,
                                0,
                                0,
                                MacroCard16.PRIO_P2_BAMBOO_VINE,
                                0,
                                false,
                                false,
                                1),
                        highMat);
        VclodV5Codec.PageNodeEntry node =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        new int[] {q.packWord0(), q.packWord1()},
                        new int[] {cardW0, cardW1, cardW2, cardW3},
                        new int[] {0xFFFFFFFF});

        VclodCodec.ReusableByteBuffer buf = new VclodCodec.ReusableByteBuffer(4096);
        int rawLen = VclodV5Codec.encodeRawPage(List.of(node), VclodCodec.IDENTITY_KEY_LOOKUP, buf);
        ByteBuffer rawDirect = ByteBuffer.allocateDirect(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        rawDirect.put(buf.array(), 0, rawLen).flip();

        // 1. Negative resolver result (-1) must map to 0 (NEVER 65535 / 4095).
        VclodV5Codec.OffHeapPageDecodeScratch negScratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        VclodV5Codec.decodeRawPageIntoOffHeap(rawDirect, 0, rawLen, 1, _ -> -1, null, negScratch);
        assertEquals(
                0,
                negScratch.entryGeneralQuadCount(0),
                "Unresolved (-1) card material must drop, not map to 4095");
        int decodedW1 = negScratch.voxelQuadBuffer().getInt(4);
        assertEquals(
                0, decodedW1 & 0xFFFF, "Unresolved (-1) voxel material must map to 0, not 65535");

        // 2. High 16-bit runtime materialId (5000) must survive off-heap decode & 80B GeneralQuad
        // expansion intact.
        VclodV5Codec.OffHeapPageDecodeScratch hiScratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        VclodV5Codec.decodeRawPageIntoOffHeap(
                rawDirect, 0, rawLen, 1, VclodCodec.IDENTITY_ID_RESOLVER, null, hiScratch, false);
        assertEquals(1, hiScratch.entryGeneralQuadCount(0));
        int[] packedCard = new int[4];
        ByteBuffer mcBuf = hiScratch.macroCardBuffer();
        for (int i = 0; i < 4; i++) {
            packedCard[i] = mcBuf.getInt(i * 4);
        }
        assertEquals(
                highMat,
                MacroCard16.unpackRuntimeMatId16(packedCard[1], packedCard[3]),
                "MacroCard16 in-memory high bits must preserve runtime materialId >= 4096");
        MacroCard16.ExpandedGeneralBytes expanded =
                MacroCard16.expandToPackedGeneralBytes(packedCard, 1, null);
        assertEquals(1, expanded.generalQuadCount());
        var gq =
                MacroCard16.readGeneralQuad(
                        ByteBuffer.wrap(expanded.generalQuads()).order(ByteOrder.LITTLE_ENDIAN), 0);
        assertEquals(
                highMat,
                (gq.packedMeta() >>> 16) & 0xFFFF,
                "Expanded 80B GeneralQuad must preserve full 16-bit materialId 5000");
    }

    @Test
    void rollupLod2PreservesEmissiveBlk4AndSky4AndGuardsBuriedSolidCollapseWithSixNeighbors() {
        // Build a LOD 1 node with night-lit emissive quad (sky4=2, blk4=14).
        int nightLight = QuadData.packMacroFaceLight(2, 14);
        int w0 = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), nightLight, false);
        int w1 = QuadData.packWord1Raw(10, false, false, 0, 3, 0);
        VclodV5Codec.PageNodeEntry litChild =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(1, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) nightLight,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 95,
                        new int[] {w0, w1},
                        new int[0],
                        new int[] {0xFFFFFFFF});
        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(List.of(litChild), 2);
        assertEquals(1, lod2.size());
        int[] vq2 = lod2.getFirst().packedVoxelQuads();
        assertTrue(vq2.length >= 2);
        assertEquals(
                14,
                QuadData.unpackMacroBlk4(vq2[0]),
                "LOD 2 rollup must preserve night blk4=14 emission");
        assertEquals(
                2,
                QuadData.unpackMacroSky4(vq2[0]),
                "LOD 2 rollup must preserve sky4=2 darkness instead of 0xF0");

        // Buried-solid check: single exposed 0xFF parent retains quads, while a 3x3x3-surrounded
        // center collapses to 0.
        List<VclodV5Codec.PageNodeEntry> singleFullKids = new ArrayList<>();
        for (int oy = 0; oy < 2; oy++) {
            for (int oz = 0; oz < 2; oz++) {
                for (int ox = 0; ox < 2; ox++) {
                    singleFullKids.add(
                            new VclodV5Codec.PageNodeEntry(
                                    PackedNodeKey.fromSection(1, ox * 2, oy * 2, oz * 2),
                                    (byte) 1,
                                    (byte) 0xFF,
                                    (byte) 0x00,
                                    (short) 0,
                                    (short) 0,
                                    (short) 31,
                                    new int[] {w0, w1},
                                    new int[0],
                                    new int[] {0xFFFFFFFF}));
                }
            }
        }
        List<VclodV5Codec.PageNodeEntry> exposed = VclodV5Codec.rollupLodLevel(singleFullKids, 2);
        assertEquals(1, exposed.size());
        assertEquals((byte) 0xFF, exposed.getFirst().nodeFullOpaque8());
        assertTrue(
                exposed.getFirst().packedVoxelQuads().length > 0,
                "Exposed 0xFF super-node without 6 opaque neighbors must retain its watertight hull");

        // Center parent at (4, 4, 4) surrounded by 6 cardinal 0xFF parent neighbors collapses to 0
        // quads.
        List<VclodV5Codec.PageNodeEntry> surroundedKids = new ArrayList<>();
        int[][] parentOrigins = {
            {4, 4, 4}, {8, 4, 4}, {0, 4, 4}, {4, 8, 4}, {4, 0, 4}, {4, 4, 8}, {4, 4, 0}
        };
        for (int[] po : parentOrigins) {
            for (int oy = 0; oy < 2; oy++) {
                for (int oz = 0; oz < 2; oz++) {
                    for (int ox = 0; ox < 2; ox++) {
                        surroundedKids.add(
                                new VclodV5Codec.PageNodeEntry(
                                        PackedNodeKey.fromSection(
                                                1, po[0] + ox * 2, po[1] + oy * 2, po[2] + oz * 2),
                                        (byte) 1,
                                        (byte) 0xFF,
                                        (byte) 0x00,
                                        (short) 0,
                                        (short) 0,
                                        (short) 31,
                                        new int[] {w0, w1},
                                        new int[0],
                                        new int[] {0xFFFFFFFF}));
                    }
                }
            }
        }
        List<VclodV5Codec.PageNodeEntry> rolled = VclodV5Codec.rollupLodLevel(surroundedKids, 2);
        long centerKey = PackedNodeKey.fromSection(2, 4, 4, 4);
        VclodV5Codec.PageNodeEntry center =
                rolled.stream().filter(n -> n.nodeKey() == centerKey).findFirst().orElseThrow();
        assertEquals(
                0,
                center.packedVoxelQuads().length,
                "Buried 0xFF super-node with all 6 opaque cardinal neighbors must collapse to 0 quads");
    }

    @Test
    void malformedVclodV5AndInboxHeadersRejectOversizedCountsWithoutOom() {
        ByteBuffer badV5 =
                ByteBuffer.allocate(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(
                badV5, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L, Integer.MAX_VALUE, 32, 0);
        VclodV5Codec.PageHeader parsed =
                VclodV5Codec.parseAndValidateHeader(
                        badV5, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L);
        assertEquals(
                VclodV5Codec.HeaderStatus.INVALID_HEADER,
                parsed.status(),
                "Oversized entryCount exceeding rawLen / NODE_HEADER_BYTES must be rejected as INVALID_HEADER");

        // Corrupt inbox batch with valid CRC32 over empty body but pageCount = Integer.MAX_VALUE.
        byte[] badInbox = new byte[VclodInboxBatchCodec.HEADER_BYTES];
        ByteBuffer ib = ByteBuffer.wrap(badInbox).order(ByteOrder.LITTLE_ENDIAN);
        ib.putInt(0, VclodInboxBatchCodec.MAGIC);
        ib.putShort(4, (short) VclodInboxBatchCodec.FORMAT_VERSION);
        ib.putShort(6, (short) VclodV5Codec.CURRENT_GEOMETRY_EPOCH);
        ib.putLong(8, 0L);
        ib.putInt(16, Integer.MAX_VALUE);
        ib.putInt(20, 0);
        ib.putInt(24, 0); // CRC32 of 0-byte body is 0
        assertThrows(
                IllegalArgumentException.class,
                () -> VclodInboxBatchCodec.decode(badInbox, VclodV5Codec.CURRENT_GEOMETRY_EPOCH));
    }

    @Test
    void
            lod2RollupPreservesOuterAqueductFluidWallNextToAirNeighborWhileCullingInternalOceanFaces() {
        BlockStateDescriptorTable table = terrainAndWaterDescriptors();
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);
        int[] waterStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        int[] groundStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 14; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    waterStates[VoxelSectionSnapshot.index(x, y, z)] = 3;
                }
            }
        }
        for (int y = -1; y <= 15; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    groundStates[VoxelSectionSnapshot.index(x, y, z)] = 1;
                }
            }
        }
        VoxelSectionSnapshot waterSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        waterStates,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        VoxelSectionSnapshot groundSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        groundStates,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection waterDs =
                MacroVoxelDownsampler.downsampleSectionSnapshot(waterSnap, 1, table, 0xFF45B040);
        MacroVoxelDownsampler.DownsampledSection groundDs =
                MacroVoxelDownsampler.downsampleSectionSnapshot(groundSnap, 1, table, 0xFF45B040);
        int[] waterPal = Arrays.copyOf(waterDs.biomePalette(), waterDs.biomePaletteCount());
        int[] groundPal = Arrays.copyOf(groundDs.biomePalette(), groundDs.biomePaletteCount());

        List<VclodV5Codec.PageNodeEntry> lod1 = new ArrayList<>();
        // Elevated aqueduct water across sx=-4..3 at sy=4, cz=0..3 + low ground at sx=4..7, sy=3
        // (air at sy=4)
        for (int sz = 0; sz < 4; sz++) {
            for (int sx = -4; sx < 4; sx++) {
                lod1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 4, sz),
                                (byte) 1,
                                (byte) 0,
                                waterDs.uniformLight(),
                                waterDs.visibilityMask(),
                                (short) 64,
                                (short) 79,
                                waterDs.packedVoxelQuads(),
                                waterDs.macroCards16(),
                                waterPal));
            }
            for (int sx = 4; sx < 8; sx++) {
                lod1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 3, sz),
                                (byte) 1,
                                (byte) 0,
                                groundDs.uniformLight(),
                                groundDs.visibilityMask(),
                                (short) 48,
                                (short) 63,
                                groundDs.packedVoxelQuads(),
                                groundDs.macroCards16(),
                                groundPal));
            }
        }

        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(lod1, 2);
        long aqueductEastNodeKey = PackedNodeKey.fromSection(2, 0, 4, 0);
        VclodV5Codec.PageNodeEntry eastNode =
                lod2.stream()
                        .filter(n -> n.nodeKey() == aqueductEastNodeKey)
                        .findFirst()
                        .orElseThrow();

        int eastWalls = 0;
        int westWalls = 0;
        int[] vq = eastNode.packedVoxelQuads();
        for (int i = 0; i + 1 < vq.length; i += 2) {
            QuadData q = QuadData.unpack(vq[i], vq[i + 1]);
            if (q.direction() == QuadDirection.EAST && q.x() == 15) {
                eastWalls++;
            } else if (q.direction() == QuadDirection.WEST && q.x() == 0) {
                westWalls++;
            }
        }
        assertTrue(
                eastWalls > 0,
                "Exposed +X outer aqueduct wall next to known air column (sy=4 above sx=4..7,sy=3) must survive at LOD 2");
        assertEquals(
                0,
                westWalls,
                "Internal -X shared ocean border between water super-nodes (-4..0 and 0..4) must stay culled");
    }

    @Test
    void volumetricSidecarDrivesPorterDuffRollupForInteriorCavernWallsAndSixCardinalMaterials() {
        // Construct a single LOD 1 shift=0 section whose quads only show top/side crust, while its
        // Epoch-4 VolumetricSidecar carries a 42% volFill solid floor/wall and an interior 1m
        // river.
        long[] solidMask = new long[8];
        long[] fluidMask = new long[8];
        long[] optMask = new long[8];
        int[] optWords = new int[16];
        int optIdx = 0;
        // Occupy y=0 (solid rock volFill=0.45 at x=0..7, z=0..3) and y=0 river (z=4, x=0..3).
        for (int cz = 0; cz < 4; cz++) {
            for (int cx = 0; cx < 2; cx++) {
                int bitPos = (cz << 3) | cx;
                solidMask[0] |= 1L << bitPos;
                optMask[0] |= 1L << bitPos;
                optWords[optIdx++] =
                        VolumetricSidecar.packCellOpticalWord4B(
                                15,
                                7,
                                15,
                                VolumetricSidecar.quantizeUnit4(0.45f),
                                0,
                                0,
                                VolumetricSidecar.ROLE_SOLID);
            }
        }
        for (int cx = 0; cx < 4; cx++) {
            int bitPos = (4 << 3) | cx;
            fluidMask[0] |= 1L << bitPos;
            optMask[0] |= 1L << bitPos;
            optWords[optIdx++] =
                    VolumetricSidecar.packCellOpticalWord4B(
                            12, 12, 12, 12, 0, 0, VolumetricSidecar.ROLE_FLUID);
        }
        byte[] sidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solidMask,
                                fluidMask,
                                solidMask[0] | fluidMask[0],
                                0L,
                                optMask,
                                Arrays.copyOf(optWords, optIdx),
                                false));
        // Empty Stream-0 quads (simulating interior geometry carried by sidecar masks) + 1 fallback
        // solid quad.
        QuadData eastWall =
                new QuadData(
                        1,
                        0,
                        0,
                        1,
                        1,
                        QuadDirection.EAST,
                        3,
                        3,
                        3,
                        3,
                        false,
                        15,
                        false,
                        0,
                        false,
                        0);
        VclodV5Codec.PageNodeEntry lod1Node =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        new int[] {eastWall.packWord0(), eastWall.packWord1()},
                        new int[0],
                        new int[] {0xFFFFFFFF, 0xFF3F76E4},
                        sidecar);

        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(List.of(lod1Node), 2);
        assertEquals(1, lod2.size());
        VclodV5Codec.PageNodeEntry n2 = lod2.getFirst();
        boolean sawFloorUp = false;
        boolean sawWaterUp = false;
        int[] vq = n2.packedVoxelQuads();
        for (int i = 0; i + 1 < vq.length; i += 2) {
            QuadData q = QuadData.unpack(vq[i], vq[i + 1]);
            if (q.direction() == QuadDirection.UP) {
                if (q.centerOccluded()) {
                    sawWaterUp = true;
                } else {
                    sawFloorUp = true;
                }
            }
        }
        assertTrue(
                sawFloorUp,
                "Sidecar solidCellMask512 (volFill=0.45) must survive volumetric PorterDuff LOD 2 rollup");
        assertTrue(
                sawWaterUp,
                "Sidecar fluidMask512 exposed river must survive volumetric PorterDuff LOD 2 rollup");
    }

    @Test
    void submergedSidecarWaterOccludesNeighborAndPreservesFluidMaterial() {
        final int matSand = 15;
        final int matWater = 195;

        long[] lowerSolid = new long[8];
        long[] lowerFluid = new long[8];
        long[] lowerOptMask = new long[8];
        int[] lowerOptWords = new int[512];
        int lowerOptIdx = 0;
        for (int cy = 0; cy < 8; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    long bit = 1L << ((cz << 3) | cx);
                    lowerSolid[cy] |= bit;
                    if (cy >= 3) {
                        lowerFluid[cy] |= bit;
                        lowerOptMask[cy] |= bit;
                        lowerOptWords[lowerOptIdx++] =
                                VolumetricSidecar.packCellOpticalWord4B(
                                        14, 14, 14, 14, 0, 0, VolumetricSidecar.ROLE_FLUID);
                    }
                }
            }
        }
        byte[] lowerSidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                lowerSolid,
                                lowerFluid,
                                ~0L,
                                ~0L,
                                lowerOptMask,
                                Arrays.copyOf(lowerOptWords, lowerOptIdx),
                                false));

        long[] upperSolid = new long[8];
        long[] upperFluid = new long[8];
        long[] upperOptMask = new long[8];
        int[] upperOptWords = new int[512];
        int upperOptIdx = 0;
        for (int cy = 0; cy < 8; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    long bit = 1L << ((cz << 3) | cx);
                    upperSolid[cy] |= bit;
                    upperFluid[cy] |= bit;
                    upperOptMask[cy] |= bit;
                    upperOptWords[upperOptIdx++] =
                            VolumetricSidecar.packCellOpticalWord4B(
                                    14, 14, 14, 14, 0, 0, VolumetricSidecar.ROLE_FLUID);
                }
            }
        }
        byte[] upperSidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                upperSolid,
                                upperFluid,
                                ~0L,
                                0L,
                                upperOptMask,
                                Arrays.copyOf(upperOptWords, upperOptIdx),
                                false));

        // sy=2 has grass/sand quads (grass biomeTint=true, non-water -> must NOT pollute
        // fluidMat!).
        QuadData grassTop =
                new QuadData(
                        0,
                        2,
                        0,
                        8,
                        8,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        true,
                        matSand,
                        false,
                        1,
                        false,
                        0);
        // sy=3 has exposed water top quads at cy=7 (inter-section side water quads culled at LOD
        // 1).
        QuadData waterTop =
                new QuadData(
                        0,
                        7,
                        0,
                        8,
                        8,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        true,
                        matWater,
                        false,
                        2,
                        false,
                        9);
        int[] pal = new int[] {0xFFFFFFFF, 0xFF79C05A, 0xFF3F76E4};

        List<VclodV5Codec.PageNodeEntry> pageKids = new ArrayList<>();
        // North (sx=0..3, sz=0..3) and South (sx=0..3, sz=4..7) adjacent ocean columns:
        for (int sz = 0; sz < 8; sz++) {
            for (int sx = 0; sx < 4; sx++) {
                pageKids.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 2, sz),
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 32,
                                (short) 47,
                                new int[] {grassTop.packWord0(), grassTop.packWord1()},
                                new int[0],
                                pal,
                                lowerSidecar));
                pageKids.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 3, sz),
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 48,
                                (short) 63,
                                new int[] {waterTop.packWord0(), waterTop.packWord1()},
                                new int[0],
                                pal,
                                upperSidecar));
            }
        }
        // Known dry low column at East (sx=4..7, sy=0, sz=0..3) so North tile's +X (x=15) water
        // wall IS exposed to air!
        QuadData lowSand =
                new QuadData(
                        0,
                        2,
                        0,
                        8,
                        8,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        false,
                        matSand,
                        false,
                        0,
                        false,
                        0);
        for (int sz = 0; sz < 4; sz++) {
            for (int sx = 4; sx < 8; sx++) {
                pageKids.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 0, sz),
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 0,
                                (short) 15,
                                new int[] {lowSand.packWord0(), lowSand.packWord1()},
                                new int[0],
                                pal));
            }
        }

        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(pageKids, 2);
        long northKey = PackedNodeKey.fromSection(2, 0, 0, 0);
        VclodV5Codec.PageNodeEntry northNode =
                lod2.stream().filter(n -> n.nodeKey() == northKey).findFirst().orElseThrow();

        int spuriousSouthWalls = 0;
        int spuriousSandWaterWalls = 0;
        int exposedEastWaterWalls = 0;
        boolean submergedWaterInsetBug = false;
        int[] vq = northNode.packedVoxelQuads();
        for (int i = 0; i + 1 < vq.length; i += 2) {
            QuadData q = QuadData.unpack(vq[i], vq[i + 1]);
            if (q.direction() == QuadDirection.SOUTH && q.z() == 15 && q.y() + q.height() > 10) {
                spuriousSouthWalls++;
            }
            if (q.direction() == QuadDirection.EAST && q.x() == 15 && q.y() >= 10) {
                exposedEastWaterWalls++;
                if (q.materialId() != matWater) {
                    spuriousSandWaterWalls++;
                }
                if (q.y() <= 11 && q.centerOccluded()) {
                    submergedWaterInsetBug = true;
                }
            }
        }
        assertEquals(
                0,
                spuriousSouthWalls,
                "Submerged shared +Z ocean border (z=15) must stay occluded via VolumetricSidecar without water curtains or holes");
        assertTrue(
                exposedEastWaterWalls > 0,
                "Exposed +X coastline water wall must survive against known dry air column");
        assertEquals(
                0,
                spuriousSandWaterWalls,
                "Submerged sidecar ROLE_FLUID cells must use resolved fluid material, never childFallbackMat sand");
        assertFalse(
                submergedWaterInsetBug,
                "Submerged sy=2 cy=7 water cells beneath sy=3 water must not inherit exposed FLAG_FLUID_INSET");

        // Top-drop fluid step test (cliffRims yaw35): full-height fluid (drop4=0, wY=64m) adjacent
        // to
        // dropped ocean surface (drop4=9 -> 63m) must emit its -Z step wall while matching
        // 63m<->63m stays culled.
        QuadData fullWaterTop =
                new QuadData(
                        0,
                        7,
                        0,
                        8,
                        8,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        true,
                        matWater,
                        false,
                        2,
                        false,
                        0);
        List<VclodV5Codec.PageNodeEntry> stepKids = new ArrayList<>();
        for (int sz = 0; sz < 4; sz++) {
            for (int sx = 0; sx < 4; sx++) {
                stepKids.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 3, sz),
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 48,
                                (short) 63,
                                new int[] {waterTop.packWord0(), waterTop.packWord1()},
                                new int[0],
                                pal,
                                upperSidecar));
            }
        }
        for (int sz = 4; sz < 8; sz++) {
            for (int sx = 0; sx < 4; sx++) {
                QuadData topQ = (sz == 4 && sx == 1) ? fullWaterTop : waterTop;
                stepKids.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 3, sz),
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 48,
                                (short) 63,
                                new int[] {topQ.packWord0(), topQ.packWord1()},
                                new int[0],
                                pal,
                                upperSidecar));
            }
        }
        List<VclodV5Codec.PageNodeEntry> stepLod2 = VclodV5Codec.rollupLodLevel(stepKids, 2);
        long southStepKey = PackedNodeKey.fromSection(2, 0, 0, 4);
        VclodV5Codec.PageNodeEntry southStepNode =
                stepLod2.stream()
                        .filter(n -> n.nodeKey() == southStepKey)
                        .findFirst()
                        .orElseThrow();
        int stepNorthWallsOnFullTop = 0;
        int spuriousNorthWallsOnDroppedTop = 0;
        for (int i = 0; i + 1 < southStepNode.packedVoxelQuads().length; i += 2) {
            QuadData q =
                    QuadData.unpack(
                            southStepNode.packedVoxelQuads()[i],
                            southStepNode.packedVoxelQuads()[i + 1]);
            if (q.direction() == QuadDirection.NORTH && q.z() == 0 && q.y() == 15) {
                if (q.x() >= 4 && q.x() < 8) {
                    stepNorthWallsOnFullTop++;
                } else {
                    spuriousNorthWallsOnDroppedTop++;
                }
            }
        }
        assertTrue(
                stepNorthWallsOnFullTop > 0,
                "Full-height fluid cell (drop4=0, 64m) adjacent to dropped sea surface (63m) must emit -Z step wall");
        assertEquals(
                0,
                spuriousNorthWallsOnDroppedTop,
                "Matching dropped sea surface across boundary (63m<->63m) must stay occluded");

        // Deep-ocean rollup: submerged oy=0 fluid octants must NOT strip FLAG_MACRO_FLUID_INSET
        // from oy=1 surface!
        QuadData deepSurface =
                new QuadData(
                        0, 7, 0, 8, 8, QuadDirection.UP, 3, 3, 3, 3, true, 40, true, 1, false, 0);
        int waterTint = 0xFF3F76E4;
        int[] deepPal = {0xFFFFFFFF, waterTint};
        MacroCellAggregator.MacroCellGridSoa grid = new MacroCellAggregator.MacroCellGridSoa(512);
        grid.reset(1, 8, 2);
        for (int cy = 6; cy <= 7; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    int idx = grid.index(cx, cy, cz);
                    int f =
                            MacroCellAggregator.FLAG_SOLID
                                    | MacroCellAggregator.FLAG_FLUID
                                    | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                                    | (cy == 7
                                            ? (MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                                    | MacroCellAggregator.FLAG_FLUID_INSET)
                                            : 0);
                    grid.setUniformMats(idx, 40, 40, 0x3F);
                    grid.setCellMetrics(
                            idx, f, waterTint, waterTint, waterTint, 3, 0, 0, 15, 1.0f, 1.0f, 0.74f,
                            0.72f, 1f, 1f, 1f, 1f, 0f);
                }
            }
        }
        byte[] deepOceanSidecar = VolumetricSidecar.extractFromLod1Grid(grid, true, false);
        VclodV5Codec.PageNodeEntry deepOceanLod1 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 3, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 48,
                        (short) 63,
                        new int[] {deepSurface.packWord0(), deepSurface.packWord1()},
                        new int[0],
                        deepPal,
                        deepOceanSidecar);
        List<VclodV5Codec.PageNodeEntry> deepLod2 =
                VclodV5Codec.rollupLodLevel(List.of(deepOceanLod1), 2);
        VclodV5Codec.PageNodeEntry deepParent = deepLod2.getFirst();
        boolean sawInsetTop = false;
        for (int i = 0; i + 1 < deepParent.packedVoxelQuads().length; i += 2) {
            QuadData q =
                    QuadData.unpack(
                            deepParent.packedVoxelQuads()[i], deepParent.packedVoxelQuads()[i + 1]);
            if (q.direction() == QuadDirection.UP) {
                assertTrue(
                        q.centerOccluded(),
                        "LOD 2 rolled deep-ocean UP quad must preserve FLAG_MACRO_FLUID_INSET even when submerged oy=0 ties");
                sawInsetTop = true;
            }
        }
        assertTrue(sawInsetTop, "Rolled deep-ocean LOD 2 node must emit UP surface quad");
    }

    @Test
    void lod2ToLod3AndLod4RollupPreservesSolidMountainInteriorWithoutSkyHoles() {
        // Build a 16x16 chunk (256m) solid mountain dome from sy=0..3 so LOD 2 has culled interior
        // rock cells
        // (no quads in the core, only outer surface shell quads) and nodeFullOpaque8 != 0xFF on the
        // sloped top.
        List<VclodV5Codec.PageNodeEntry> lod1Nodes = new ArrayList<>();
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        for (int sy = 0; sy < 4; sy++) {
            for (int sz = 0; sz < 8; sz++) {
                for (int sx = 0; sx < 8; sx++) {
                    if (sy < 3) {
                        // Solid buried 0xFF rock stratum with 0 quads (exact production
                        // representation).
                        lod1Nodes.add(
                                new VclodV5Codec.PageNodeEntry(
                                        PackedNodeKey.fromSection(0, sx, sy, sz),
                                        (byte) 1,
                                        (byte) 0xFF,
                                        (byte) 0,
                                        (short) 0,
                                        (short) (sy << 4),
                                        (short) ((sy << 4) + 15),
                                        new int[0],
                                        new int[0],
                                        pal,
                                        new byte[0]));
                    } else {
                        // Sloped mountain top at sy=3: height varies smoothly across x,z from 1..7
                        // cells (2m..14m).
                        MacroCellAggregator.MacroCellGridSoa grid =
                                new MacroCellAggregator.MacroCellGridSoa(512);
                        grid.reset(1, 8, 2);
                        for (int cz = 0; cz < 8; cz++) {
                            for (int cx = 0; cx < 8; cx++) {
                                int wx = sx * 8 + cx;
                                int wz = sz * 8 + cz;
                                int maxCy = Math.clamp(2 + ((wx + wz) % 6), 1, 7);
                                for (int cy = 0; cy <= maxCy; cy++) {
                                    int idx = grid.index(cx, cy, cz);
                                    grid.setUniformMats(idx, 12, 12, 0);
                                    grid.setCellMetrics(
                                            idx,
                                            MacroCellAggregator.FLAG_SOLID
                                                    | MacroCellAggregator.FLAG_TERRAIN_SOLID,
                                            0xFFFFFFFF,
                                            0xFFFFFFFF,
                                            0xFFFFFFFF,
                                            3,
                                            0,
                                            0,
                                            0,
                                            1.0f,
                                            1.0f,
                                            0f,
                                            0f,
                                            1f,
                                            1f,
                                            1f,
                                            1f,
                                            0f);
                                }
                            }
                        }
                        MacroVoxelDownsampler.DownsampledSection sec =
                                MacroSectionMesher.emitMacroSectionSoa(
                                        1, grid, null, null, null, 0xFF79C05A, 0xFF59AE30, false);
                        byte[] sc =
                                VolumetricSidecar.extractFromLod1Grid(
                                        grid, sec.quadCount() > 0, false);
                        lod1Nodes.add(
                                new VclodV5Codec.PageNodeEntry(
                                        PackedNodeKey.fromSection(0, sx, sy, sz),
                                        (byte) 1,
                                        (byte) 0,
                                        (byte) 0xF0,
                                        sec.visibilityMask(),
                                        (short) (sy << 4),
                                        (short) ((sy << 4) + 15),
                                        sec.packedVoxelQuads(),
                                        new int[0],
                                        Arrays.copyOf(sec.biomePalette(), sec.biomePaletteCount()),
                                        sc));
                    }
                }
            }
        }
        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(lod1Nodes, 2);
        assertFalse(lod2.isEmpty());
        for (VclodV5Codec.PageNodeEntry n2 : lod2) {
            if (n2.packedVoxelQuads().length > 0) {
                assertTrue(
                        (n2.volumetricSidecar()[0] & VolumetricSidecar.FLAG_EXACT_GRID16) != 0,
                        "LOD 2 in-RAM sidecar must carry exact 16^3 occupancy for lossless LOD 3 rollup");
            }
        }
        List<VclodV5Codec.PageNodeEntry> lod3 = VclodV5Codec.rollupLodLevel(lod2, 3);
        assertEquals(1, lod3.size());
        VclodV5Codec.PageNodeEntry n3 = lod3.getFirst();
        // Every single (x, z) column in the 16x16 LOD 3 footprint (8x8 chunks) must have an UP top
        // quad (0 sky holes!)
        boolean[][] coveredLod3 = new boolean[16][16];
        int interiorDownFacingHoles = 0;
        for (int i = 0; i + 1 < n3.packedVoxelQuads().length; i += 2) {
            QuadData q = QuadData.unpack(n3.packedVoxelQuads()[i], n3.packedVoxelQuads()[i + 1]);
            if (q.direction() == QuadDirection.UP) {
                for (int dz = 0; dz < q.height(); dz++) {
                    for (int dx = 0; dx < q.width(); dx++) {
                        coveredLod3[q.z() + dz][q.x() + dx] = true;
                    }
                }
            } else if (q.direction() == QuadDirection.DOWN && q.y() > 0) {
                interiorDownFacingHoles++;
            }
        }
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                assertTrue(
                        coveredLod3[z][x],
                        "LOD 3 sloped mountain must have zero sky holes at (" + x + "," + z + ")");
            }
        }
        assertEquals(
                0,
                interiorDownFacingHoles,
                "Solid mountain core rolled to LOD 3 must have zero hollow underside/eggshell faces (y > 0 DOWN quads)");

        List<VclodV5Codec.PageNodeEntry> lod4 = VclodV5Codec.rollupLodLevel(lod3, 4);
        assertEquals(1, lod4.size());
        VclodV5Codec.PageNodeEntry n4 = lod4.getFirst();
        boolean[][] coveredLod4 = new boolean[8][8];
        for (int i = 0; i + 1 < n4.packedVoxelQuads().length; i += 2) {
            QuadData q = QuadData.unpack(n4.packedVoxelQuads()[i], n4.packedVoxelQuads()[i + 1]);
            if (q.direction() == QuadDirection.UP) {
                for (int dz = 0; dz < q.height(); dz++) {
                    for (int dx = 0; dx < q.width(); dx++) {
                        if (q.x() + dx < 8 && q.z() + dz < 8) {
                            coveredLod4[q.z() + dz][q.x() + dx] = true;
                        }
                    }
                }
            }
        }
        for (int z = 0; z < 8; z++) {
            for (int x = 0; x < 8; x++) {
                assertTrue(
                        coveredLod4[z][x],
                        "LOD 4 rolled mountain must have zero sky holes at (" + x + "," + z + ")");
            }
        }
    }

    @Test
    void
            lod2WaterRollupIgnoresGrassPal1AndPrefersExposedSurfaceWaterAndPreservesShorelineElevation() {
        // Case A: L2 water psoriasis regression.
        // pal[1] is bright grass green (#79C05A) while real surface water uses pal[2] (encoded deep
        // blue, seabedHue2=1).
        int grassGreen = 0xFF79C05A;
        int deepWaterArgb = 0xF43F76E4;
        int[] pal = {0xFFFFFFFF, grassGreen, deepWaterArgb};
        QuadData surfaceWater =
                new QuadData(
                        0,
                        7,
                        0,
                        8,
                        8,
                        QuadDirection.UP,
                        1,
                        1,
                        1,
                        1,
                        true,
                        40,
                        true,
                        2,
                        false,
                        QuadData.packScaledTopDrop4(1, 2)); // Y = 62.888m
        MacroCellAggregator.MacroCellGridSoa grid = new MacroCellAggregator.MacroCellGridSoa(512);
        grid.reset(1, 8, 2);
        for (int cy = 6; cy <= 7; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    int idx = grid.index(cx, cy, cz);
                    int f =
                            MacroCellAggregator.FLAG_SOLID
                                    | MacroCellAggregator.FLAG_FLUID
                                    | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                                    | (cy == 7
                                            ? (MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                                    | MacroCellAggregator.FLAG_FLUID_INSET)
                                            : 0);
                    grid.setUniformMats(idx, 40, 40, 0x3F);
                    grid.setCellMetrics(
                            idx,
                            f,
                            deepWaterArgb,
                            deepWaterArgb,
                            deepWaterArgb,
                            1,
                            0,
                            cy == 7 ? QuadData.packScaledTopDrop4(1, 2) : 0,
                            15,
                            1.0f,
                            1.0f,
                            0.74f,
                            0.72f,
                            1f,
                            1f,
                            1f,
                            1f,
                            0f);
                }
            }
        }
        byte[] sidecar = VolumetricSidecar.extractFromLod1Grid(grid, true, false);
        VclodV5Codec.PageNodeEntry lod1Ocean =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 3, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 48,
                        (short) 63,
                        new int[] {surfaceWater.packWord0(), surfaceWater.packWord1()},
                        new int[0],
                        pal,
                        sidecar);
        VclodV5Codec.PageNodeEntry lod2Ocean =
                VclodV5Codec.rollupLodLevel(List.of(lod1Ocean), 2).getFirst();
        boolean sawWaterTop = false;
        for (int i = 0; i + 1 < lod2Ocean.packedVoxelQuads().length; i += 2) {
            QuadData q =
                    QuadData.unpack(
                            lod2Ocean.packedVoxelQuads()[i], lod2Ocean.packedVoxelQuads()[i + 1]);
            if (q.direction() == QuadDirection.UP) {
                sawWaterTop = true;
                int resolvedArgb = lod2Ocean.localBiomePalette()[q.biomeColorIdx()];
                assertEquals(
                        deepWaterArgb,
                        resolvedArgb,
                        "Rolled LOD 2 water must inherit exposed surface water ARGB, never non-water pal[1] grass green");
                assertEquals(
                        1,
                        q.ao0(),
                        "Rolled LOD 2 water must preserve seabedHue2=1 instead of clobbering to 3 from sidecar");
            }
        }
        assertTrue(sawWaterTop);

        // Case B: Shoreline +1.0m water lift regression across LOD 3 -> LOD 4.
        // 3 water cells at Y=62.888 (drop4=2 at cellDim=8) + 1 shore grass bank at Y=63 (drop4=0,
        // 64.0m).
        MacroCellAggregator.MacroCellGridSoa lod3Grid =
                new MacroCellAggregator.MacroCellGridSoa(4096);
        lod3Grid.reset(3, 16, 8);
        int drop4WaterLod3 =
                QuadData.packScaledTopDrop4(
                        1, 8); // 2 -> 1.0m drop from 64m => 63.0 - 0.112 = 62.888m
        for (int oz = 0; oz < 2; oz++) {
            for (int ox = 0; ox < 2; ox++) {
                int idx = lod3Grid.index(ox, 7, oz);
                if (ox == 0 && oz == 0) {
                    lod3Grid.setUniformMats(idx, 12, 12, 0);
                    lod3Grid.setCellMetrics(
                            idx,
                            MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID,
                            grassGreen,
                            grassGreen,
                            grassGreen,
                            3,
                            0,
                            0,
                            0,
                            1.0f,
                            1.0f,
                            0f,
                            0f,
                            1f,
                            1f,
                            1f,
                            1f,
                            0f);
                } else {
                    lod3Grid.setUniformMats(idx, 40, 40, 0x3F);
                    lod3Grid.setCellMetrics(
                            idx,
                            MacroCellAggregator.FLAG_SOLID
                                    | MacroCellAggregator.FLAG_FLUID
                                    | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                                    | MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                    | MacroCellAggregator.FLAG_FLUID_INSET,
                            deepWaterArgb,
                            deepWaterArgb,
                            deepWaterArgb,
                            1,
                            0,
                            drop4WaterLod3,
                            15,
                            1.0f,
                            1.0f,
                            0.74f,
                            0.72f,
                            1f,
                            1f,
                            1f,
                            1f,
                            0f);
                }
            }
        }
        MacroCellAggregator.MacroCellGridSoa lod4Grid =
                new MacroCellAggregator.MacroCellGridSoa(4096);
        lod4Grid.reset(4, 16, 16);
        PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                lod3Grid, 4, lod4Grid, 0, 0, 0, new boolean[4096]);
        int rolledIdx = lod4Grid.index(0, 3, 0);
        assertTrue(
                lod4Grid.isFluid(rolledIdx),
                "3:1 water-majority shoreline cell must resolve as fluid");
        assertTrue(
                lod4Grid.isFluidInset(rolledIdx),
                "Exposed shoreline water must preserve FLAG_FLUID_INSET");
        double waterTopY =
                64.0 - QuadData.macroTopDropMeters(4, false, lod4Grid.topDrop4(rolledIdx), true);
        assertEquals(
                62.888,
                waterTopY,
                1e-3,
                "Rolled LOD 4 shoreline water must stay at 62.888m without borrowing +1.0m from adjacent shore bank");

        // Case C: fine1m ocean section with sidecar water at cy=7 where one 2m cell lacks a dir==2
        // quad
        // must inherit the fine1m water surface drop4 (62.888m) instead of stamping default
        // topDrop4=0 (63.888m).
        QuadData partialFineWaterTop =
                new QuadData(
                        0,
                        14,
                        0,
                        14,
                        16,
                        QuadDirection.UP,
                        1,
                        1,
                        1,
                        1,
                        true,
                        40,
                        true,
                        2,
                        false,
                        0);
        VclodV5Codec.PageNodeEntry fineOceanWithSidecar =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 3, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 48,
                        (short) 63,
                        new int[] {
                            partialFineWaterTop.packWord0(), partialFineWaterTop.packWord1()
                        },
                        new int[0],
                        pal,
                        sidecar,
                        true);
        VclodV5Codec.PageNodeEntry fineOceanLod2 =
                VclodV5Codec.rollupLodLevel(List.of(fineOceanWithSidecar), 2).getFirst();
        assertEquals(
                62.8879f,
                maxUpWorldY(fineOceanLod2, 2),
                1e-3f,
                "fine1m ocean sidecar cells without dir==2 quads must inherit fine1m water topDrop4 (62.888m), not 63.888m");
    }

    @Test
    void geometryEpoch5DeltaXzYQuantizationRoundTripsAndStripsTierBits() {
        assertEquals(
                13,
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                "Epoch-13 L2-L4 log_top cross-section normalization + ROLE_VERTICAL_LOG must bump CURRENT_GEOMETRY_EPOCH to 13");
        ByteBuffer legacyHdr =
                ByteBuffer.allocate(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(legacyHdr, 0, 12, 0x1111L, 1, 64, 0x2222);
        assertEquals(
                VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH,
                VclodV5Codec.parseAndValidateHeader(
                                legacyHdr, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0x1111L)
                        .status());

        assertEquals(0, VclodV5Codec.encodeDeltaMeters(-1.0f));
        assertEquals(0, VclodV5Codec.encodeDeltaMeters(0.0f));
        assertEquals(1, VclodV5Codec.encodeDeltaMeters(0.125f));
        assertEquals(0.125f, VclodV5Codec.decodeDeltaMeters(1), 1e-5f);
        assertEquals(255, VclodV5Codec.encodeDeltaMeters(100.0f));

        long baseKey = PackedNodeKey.fromSection(0, 2, 4, 6);
        long dirtyTierKey = PackedNodeKey.withTier(baseKey, 2);
        int[] vq = {
            QuadData.packWord0Raw(0, 0, 0, 4, 4, 2, 0xF0, true),
            QuadData.packWord1Raw(1, false, false, 0, 3, 0)
        };
        VclodV5Codec.PageNodeEntry withDelta =
                new VclodV5Codec.PageNodeEntry(
                        dirtyTierKey,
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        vq,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new byte[0],
                        false,
                        7,
                        19,
                        true);
        VclodV5Codec.PageNodeEntry withoutDelta =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 3, 4, 6), 3),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        vq,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new byte[0],
                        false);

        VclodCodec.ReusableByteBuffer out = new VclodCodec.ReusableByteBuffer(4096);
        int rawLen =
                VclodV5Codec.encodeRawPage(
                        List.of(withDelta, withoutDelta), VclodCodec.IDENTITY_KEY_LOOKUP, out);
        ByteBuffer rawDirect = ByteBuffer.allocateDirect(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        rawDirect.put(out.array(), 0, rawLen).flip();

        VclodV5Codec.DecodedPage decoded =
                VclodV5Codec.decodeRawPage(
                        rawDirect, 0, rawLen, 2, VclodCodec.IDENTITY_ID_RESOLVER);
        VclodV5Codec.PageNodeEntry d0 = decoded.nodes().get(0);
        VclodV5Codec.PageNodeEntry d1 = decoded.nodes().get(1);
        assertEquals(
                PackedNodeKey.stripTier(dirtyTierKey),
                d0.nodeKey(),
                "Encoded/decoded .vclod5 node keys must strip [56:55] tier bits");
        assertEquals(0L, d0.nodeKey() & PackedNodeKey.TIER_MASK);
        assertEquals(0L, d1.nodeKey() & PackedNodeKey.TIER_MASK);
        assertTrue(d0.hasDeltaFields());
        assertEquals(7, d0.deltaXzU8());
        assertEquals(19, d0.deltaYU8());
        assertFalse(d1.hasDeltaFields());
        assertEquals(0, d1.deltaXzU8());
        assertEquals(0, d1.deltaYU8());

        VclodV5Codec.OffHeapPageDecodeScratch scratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        VclodV5Codec.decodeRawPageIntoOffHeap(
                rawDirect,
                0,
                rawLen,
                2,
                VclodCodec.IDENTITY_ID_RESOLVER,
                (_, _) -> false,
                scratch,
                false);
        assertEquals(2, scratch.decodedEntryCount());
        assertTrue(scratch.entryHasDeltaFields(0));
        assertEquals(7, scratch.entryDeltaXzU8(0));
        assertEquals(19, scratch.entryDeltaYU8(0));
        assertFalse(scratch.entryHasDeltaFields(1));
        assertEquals(0L, scratch.entryNodeKey(0) & PackedNodeKey.TIER_MASK);
    }

    @Test
    void rollupBakesNonZeroDeltaYAndDeltaXzOnSteppedCliffVsZeroOnFlatPlane() {
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        QuadData flatUp =
                new QuadData(
                        0, 0, 0, 8, 8, QuadDirection.UP, 0, 0, 0, 0, false, 12, false, 1, false, 0);
        VclodV5Codec.PageNodeEntry flatChild =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        new int[] {flatUp.packWord0(), flatUp.packWord1()},
                        new int[0],
                        pal);
        VclodV5Codec.PageNodeEntry rolledFlat =
                VclodV5Codec.rollupLodLevel(List.of(flatChild), 2).getFirst();
        assertTrue(rolledFlat.hasDeltaFields());
        assertEquals(0, rolledFlat.deltaYU8());

        QuadData cliffLow =
                new QuadData(
                        0, 1, 0, 4, 8, QuadDirection.UP, 0, 0, 0, 0, false, 12, false, 1, false, 0);
        QuadData cliffHigh =
                new QuadData(
                        4, 5, 0, 8, 8, QuadDirection.UP, 0, 0, 0, 0, false, 12, false, 1, false, 0);
        VclodV5Codec.PageNodeEntry cliffChild =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        new int[] {
                            cliffLow.packWord0(),
                            cliffLow.packWord1(),
                            cliffHigh.packWord0(),
                            cliffHigh.packWord1()
                        },
                        new int[0],
                        pal);
        VclodV5Codec.PageNodeEntry rolledCliff =
                VclodV5Codec.rollupLodLevel(List.of(cliffChild), 2).getFirst();
        assertTrue(rolledCliff.hasDeltaFields());
        assertTrue(
                rolledCliff.deltaYU8() > 0,
                "Cliff step must bake positive quantized delta_y into header");
    }
}
