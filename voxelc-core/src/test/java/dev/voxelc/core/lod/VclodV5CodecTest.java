package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 tests for Track {@code U3} {@code FR-4} {@link VclodV5Codec}:
 * verifies 28 B header splitting ({@code geometryEpoch} hard-drop vs {@code opticalPolicyHash} soft-serve
 * {@code STALE}), shared page {@code MaterialKey} + quantized {@code BiomePalette}, per-node {@code 1 B}
 * {@code nodeFullOpaque8}, {@code 2 m <= 256c} / {@code 4..16 m <= 512c} disk budget, CRC32 validation,
 * and zero-Java-heap off-heap {@code 16 B MacroCard16 -> 80 B GeneralQuad} decode.
 */
final class VclodV5CodecTest {

    @Test
    void headerHardDropsOnGeometryEpochMismatchAndSoftServesStaleOnOpticalPolicyHashMismatch() {
        ByteBuffer hdr = ByteBuffer.allocateDirect(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(hdr, 0, 2, 0xCAFE_BABEL, 4, 512, 0x12345678);

        VclodV5Codec.PageHeader valid = VclodV5Codec.parseAndValidateHeader(hdr, 0, 2, 0xCAFE_BABEL);
        assertEquals(VclodV5Codec.HeaderStatus.VALID, valid.status());
        assertTrue(valid.isUsable());
        assertFalse(valid.isStale());

        VclodV5Codec.PageHeader stale = VclodV5Codec.parseAndValidateHeader(hdr, 0, 2, 0xDEAD_BEEFL);
        assertEquals(VclodV5Codec.HeaderStatus.STALE_OPTICAL_POLICY, stale.status());
        assertTrue(stale.isUsable(), "Optical policy hash mismatch must soft-serve STALE while rebaking");
        assertTrue(stale.isStale());

        VclodV5Codec.PageHeader dropped = VclodV5Codec.parseAndValidateHeader(hdr, 0, 3, 0xCAFE_BABEL);
        assertEquals(VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH, dropped.status());
        assertFalse(dropped.isUsable(), "Geometry epoch mismatch must hard-drop");

        // Enforce disk budget: LOD 1 (2 m) <= 256c, LOD 2..4 (4..16 m) <= 512c.
        assertTrue(VclodV5Codec.isLodAllowedAtRadiusChunks(1, 256));
        assertFalse(VclodV5Codec.isLodAllowedAtRadiusChunks(1, 257), "2 m LOD 1 must reject beyond 256c");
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
        int cardW3 = MacroCard16.packW3(15, 4, 0, 0, 0, MacroCard16.PRIO_P1_FENCE_GRATE,
                1, false, false, GeneralQuadLayout.ALPHA_CUTOFF_0_5);
        int[] cards0 = {cardW0, cardW1, cardW2, cardW3};

        int[] localBiome0 = {0xFFFFFFFF, 0xFF79C05A};
        int[] localBiome1 = {0xFFFFFFFF, 0xFF79C15B}; // near-identical -> shares quantized page palette slot!

        VclodV5Codec.PageNodeEntry e0 = new VclodV5Codec.PageNodeEntry(
                nk0, (byte) 1, (byte) 0xA5, (byte) 0xF0, SectionVisibilityBuilder.ALL_VISIBLE,
                (short) 64, (short) 96, voxelQuads0, cards0, localBiome0);
        VclodV5Codec.PageNodeEntry e1 = new VclodV5Codec.PageNodeEntry(
                nk1, (byte) 1, (byte) 0xFF, (byte) 0xE2, SectionVisibilityBuilder.ALL_VISIBLE,
                (short) 64, (short) 80, new int[]{vq0W0, vq0W1}, new int[0], localBiome1);

        VclodCodec.ReusableByteBuffer out = new VclodCodec.ReusableByteBuffer(4096);
        int rawLen = VclodV5Codec.encodeRawPage(List.of(e0, e1), VclodCodec.IDENTITY_KEY_LOOKUP, out);
        ByteBuffer rawDirect = ByteBuffer.allocateDirect(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        rawDirect.put(out.array(), 0, rawLen);
        rawDirect.flip();

        int crc = VclodV5Codec.computeCrc32(rawDirect, 0, rawLen);
        assertEquals(crc, VclodV5Codec.computeCrc32(rawDirect, 0, rawLen));

        // 1. Heap round-trip verifies lossless MacroCard16, nodeFullOpaque8, and shared BiomePalette deduplication.
        VclodV5Codec.DecodedPage decoded = VclodV5Codec.decodeRawPage(
                rawDirect, 0, rawLen, 2, VclodCodec.IDENTITY_ID_RESOLVER);
        assertEquals(2, decoded.sharedBiomePaletteCount(),
                "Near-identical biome colors across 2 nodes must deduplicate into shared page BiomePalette");
        assertEquals(2, decoded.nodes().size());
        assertEquals((byte) 0xA5, decoded.nodes().get(0).nodeFullOpaque8());
        assertEquals((byte) 0xFF, decoded.nodes().get(1).nodeFullOpaque8());
        assertArrayEquals(cards0, decoded.nodes().get(0).macroCards16());
        assertEquals(64, decoded.nodes().get(0).minWorldY());
        assertEquals(96, decoded.nodes().get(0).maxWorldY());

        // 2. Off-heap decode directly expands 16 B MacroCard16 -> 80 B GeneralQuad into direct ByteBuffer.
        VclodV5Codec.OffHeapPageDecodeScratch scratch = new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        int count = VclodV5Codec.decodeRawPageIntoOffHeap(
                rawDirect, 0, rawLen, 2, VclodCodec.IDENTITY_ID_RESOLVER, null, scratch);
        assertEquals(2, count);
        assertEquals(1, scratch.entryVoxelQuadCount(0));
        assertEquals(1, scratch.entryGeneralQuadCount(0));
        assertEquals(GeneralQuadLayout.BYTE_SIZE, scratch.generalQuadBuffer().remaining());
        GeneralQuadLayout.GeneralQuad expanded = MacroCard16.readGeneralQuad(scratch.generalQuadBuffer(), 0);
        assertEquals(22, GeneralQuadLayout.materialId(expanded.packedMeta()));
        assertEquals(1, (expanded.auxFlags() >>> 24) & 0xF);

        // 3. Steady-state zero-Java-heap off-heap decode verification via ThreadMXBean.
        com.sun.management.ThreadMXBean tmx =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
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
            assertEquals(0L, after - before,
                    "Steady-state off-heap .vclod v5 decode + CRC32 must allocate strictly 0 B on Java heap");
        }
    }

    @Test
    void rollupStream0Quads2x2x2FoldsAllEightChildOctantsNotJustRepresentative() {
        VclodV5Codec.PageNodeEntry[] kids = new VclodV5Codec.PageNodeEntry[8];
        // Place distinct solid top quads in octant 0 (ox=0,oy=0,oz=0) and octant 7 (ox=1,oy=1,oz=1).
        QuadData q0 = new QuadData(2, 2, 2, 2, 2, QuadDirection.UP, 3, 3, 3, 3, false, 11, false, 0, false, 0);
        QuadData q7 = new QuadData(4, 4, 4, 2, 2, QuadDirection.UP, 3, 3, 3, 3, false, 22, false, 0, false, 0);
        kids[0] = new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.fromSection(1, 0, 0, 0), (byte) 1, (byte) 0, (byte) 0xF0,
                SectionVisibilityBuilder.ALL_VISIBLE, (short) 0, (short) 31,
                new int[]{q0.packWord0(), q0.packWord1()}, new int[0], new int[]{0xFFFFFFFF});
        kids[7] = new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.fromSection(1, 2, 2, 2), (byte) 1, (byte) 0, (byte) 0xF0,
                SectionVisibilityBuilder.ALL_VISIBLE, (short) 32, (short) 63,
                new int[]{q7.packWord0(), q7.packWord1()}, new int[0], new int[]{0xFFFFFFFF});

        VclodV5Codec.RolledUpStream0 rolled = VclodV5Codec.rollupStream0Quads2x2x2(kids, 2);
        int[] vq = rolled.packedVoxelQuads();
        boolean sawMat11 = false;
        boolean sawMat22 = false;
        for (int i = 0; i + 1 < vq.length; i += 2) {
            int mat = vq[i + 1] & 0xFFFF;
            if (mat == 11) sawMat11 = true;
            if (mat == 22) sawMat22 = true;
        }
        assertTrue(sawMat11 && sawMat22,
                "2x2x2 Stream-0 rollup must preserve geometry from all occupied child octants (saw 11="
                        + sawMat11 + ", 22=" + sawMat22 + ")");
    }

    @Test
    void multiChunkLod1Shift0RollupPreservesAllEightOctantsThroughLod4() {
        // Build a 4x4 chunk (64 m) grid of 16 distinct LOD 1 nodeShift=0 (16 m) sections at sy=4..5
        // so every 32 m octant inside the 64 m LOD 2 parent has distinct geometry and MacroCard16 proxies.
        java.util.List<VclodV5Codec.PageNodeEntry> lod1Shift0 = new java.util.ArrayList<>();
        java.util.Set<Integer> expectedMaterials = new java.util.HashSet<>();
        int nextMat = 101;
        for (int sy = 4; sy <= 5; sy++) {
            for (int sz = 0; sz < 4; sz++) {
                for (int sx = 0; sx < 4; sx++) {
                    int mat = nextMat++;
                    expectedMaterials.add(mat);
                    // Cover the full 8x8 horizontal slab (0..7) at y=0..3 inside this 16m LOD 1 section.
                    QuadData topQ = new QuadData(0, 3, 0, 8, 8, QuadDirection.UP, 3, 3, 3, 3, false, mat, false, 0, false, 0);
                    int cardW0 = MacroCard16.packW0(8, 12, 8, 4, MacroCard16.BIAS_NONE);
                    int cardW1 = MacroCard16.packW1(8, 8, mat, GeneralQuadLayout.LAYER_CUTOUT, true, false);
                    int cardW2 = MacroCard16.packW2(0xFFFFFF, MacroCard16.encodeSurvivalDistMeters(380.0f));
                    int cardW3 = MacroCard16.packW3(15, 0, 0, 0, 0, MacroCard16.PRIO_P1_FENCE_GRATE,
                            1, false, false, GeneralQuadLayout.ALPHA_CUTOFF_0_5);
                    lod1Shift0.add(new VclodV5Codec.PageNodeEntry(
                            PackedNodeKey.fromSection(0, sx, sy, sz), (byte) 1, (byte) 0, (byte) 0xF0,
                            SectionVisibilityBuilder.ALL_VISIBLE, (short) (sy << 4), (short) ((sy << 4) + 15),
                            new int[]{topQ.packWord0(), topQ.packWord1()},
                            new int[]{cardW0, cardW1, cardW2, cardW3},
                            new int[]{0xFFFFFFFF}));
                }
            }
        }

        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(lod1Shift0, 2);
        assertEquals(1, lod2.size(), "4x2x4 shift-0 sections must fold into 1 LOD 2 (64 m) super-node");
        VclodV5Codec.PageNodeEntry node2 = lod2.get(0);
        assertEquals(2, PackedNodeKey.nodeShift(node2.nodeKey()));
        java.util.Set<Integer> seenMaterials = new java.util.HashSet<>();
        int[] vq2 = node2.packedVoxelQuads();
        for (int i = 0; i + 1 < vq2.length; i += 2) {
            seenMaterials.add(vq2[i + 1] & 0xFFFF);
        }
        // Every single one of the 32 distinct shift-0 sections (16 chunks x 2 Y levels, 8 octants per 32 m) must survive!
        assertEquals(expectedMaterials.size(), seenMaterials.size(),
                "LOD 1 (shift 0) -> LOD 2 (shift 2) rollup lost octants: expected "
                        + expectedMaterials.size() + " distinct materials, got " + seenMaterials.size());
        // Verify MacroCard16 cards from multiple 16m octants survived with non-overlapping shifted origins > 128 Q (32 m).
        int[] cards2 = node2.macroCards16();
        assertTrue(cards2.length >= 16 * MacroCard16.INT_STRIDE,
                "Expected cards from across the 4x4 chunk footprint, got " + (cards2.length / 4));
        boolean sawFarHalfX = false;
        boolean sawFarHalfZ = false;
        for (int i = 0; i + 3 < cards2.length; i += 4) {
            if (MacroCard16.unpackOxQ(cards2[i]) >= 128) sawFarHalfX = true;
            if (MacroCard16.unpackOzQ(cards2[i]) >= 128) sawFarHalfZ = true;
        }
        assertTrue(sawFarHalfX && sawFarHalfZ,
                "LOD 2 MacroCard16 origins must span full 64 m extent (>= 128 Q on X and Z)");

        // Continue rolling up to LOD 3 and LOD 4 cleanly.
        List<VclodV5Codec.PageNodeEntry> lod3 = VclodV5Codec.rollupLodLevel(lod2, 3);
        assertEquals(1, lod3.size());
        assertEquals(3, PackedNodeKey.nodeShift(lod3.get(0).nodeKey()));
        assertTrue(lod3.get(0).packedVoxelQuads().length >= 2, "LOD 3 must preserve Stream-0 geometry");
        assertEquals(0, lod3.get(0).macroCards16().length, "LOD 3 stays 100% Stream 0");

        List<VclodV5Codec.PageNodeEntry> lod4 = VclodV5Codec.rollupLodLevel(lod3, 4);
        assertEquals(1, lod4.size());
        assertEquals(4, PackedNodeKey.nodeShift(lod4.get(0).nodeKey()));
        assertTrue(lod4.get(0).packedVoxelQuads().length >= 2, "LOD 4 must preserve Stream-0 geometry");
    }
}
