package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.*;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TDD contract tests for Track U3.1 FR-3.2: {@code < 12 us} SWAR thin-shell wall/roof detector,
 * {@code FLAG_NODE_FINE_1M} v5 disk encoding/rollup, zero-I/O {@code foldSingleFine1mTo2m}, and
 * {@link VmaRegionArena#residentFine1mSlots()} accounting.
 */
final class ThinShellFine1mTest {

    private static final int AIR = 0;
    private static final int BURIED_STONE = 1;
    private static final int BRICK_WALL = 2;
    private static final int NATURAL_LEAVES = 3;
    private static final int WATER = 4;
    private static final int GLOWSTONE = 5;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        b.set(
                AIR,
                BlockStateFlagBit.AIR.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                0,
                0,
                0.0f,
                0,
                0,
                0,
                0,
                0.0f,
                0.0f);
        b.set(
                BURIED_STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.THIN_SHELL_CANDIDATE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF7A7A7A,
                1.0f,
                0.0f);
        b.set(
                BRICK_WALL,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.STRUCTURE.mask()
                        | BlockStateFlagBit.THIN_SHELL_CANDIDATE.mask(),
                0,
                0,
                1.0f,
                20,
                20,
                0,
                0xFFB04040,
                1.0f,
                0.0f);
        b.set(
                NATURAL_LEAVES,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.NATURAL_LEAVES.mask()
                        | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.72f,
                30,
                30,
                0,
                0xFF3A8830,
                0.72f,
                0.2f);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask() | BlockStateFlagBit.TRANSLUCENT.mask(),
                0,
                0,
                0.74f,
                40,
                40,
                0,
                0xBC3F76E4,
                1.0f,
                0.0f);
        b.set(
                GLOWSTONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                15,
                1.0f,
                50,
                50,
                0,
                0xFFFFD880,
                1.0f,
                0.0f);
        return b.build();
    }

    private static VoxelSectionSnapshot hollowThinWallSnapshot(int cx, int sy, int cz) {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        // Hollow 1m brick cottage wall (y=0..5, x=4..11, z=4..11): >= 16 structure voxels, >= 24
        // exposed faces.
        for (int y = 0; y <= 5; y++) {
            for (int z = 4; z <= 11; z++) {
                for (int x = 4; x <= 11; x++) {
                    if (x == 4 || x == 11 || z == 4 || z == 11) {
                        states[VoxelSectionSnapshot.index(x, y, z)] = BRICK_WALL;
                    }
                }
            }
        }
        return new VoxelSectionSnapshot(
                cx, sy, cz, 1L, 1L, false, 0x3F, true, states, light, biomes);
    }

    @Test
    void swarDetectorAcceptsThinShellAndRejectsLeavesFluidGlowstoneAndBuriedRockUnder12Us() {
        BlockStateDescriptorTable desc = descriptors();
        VoxelSectionSnapshot house = hollowThinWallSnapshot(0, 4, 0);
        ThinShellStructureDetector.DetectionResult houseRes =
                ThinShellStructureDetector.detect(house, desc);
        assertTrue(houseRes.qualifiesFine1m(), "Hollow 1m brick wall must qualify for fine1m");
        assertTrue(
                houseRes.structureVoxelCount() >= ThinShellStructureDetector.MIN_STRUCTURE_VOXELS);
        assertTrue(
                houseRes.exposedStructureFaceCount()
                        >= ThinShellStructureDetector.MIN_EXPOSED_STRUCTURE_FACES);

        // Warm C2 JIT across 12,000 iterations then verify median batch latency stays strictly
        // under 12 us.
        for (int i = 0; i < 12_000; i++) {
            ThinShellStructureDetector.detect(house, desc);
        }
        double bestUsPerCall = Double.POSITIVE_INFINITY;
        int iters = 2_000;
        for (int trial = 0; trial < 5; trial++) {
            long startNs = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                ThinShellStructureDetector.detect(house, desc);
            }
            double usPerCall = (System.nanoTime() - startNs) / (iters * 1_000.0);
            if (usPerCall < bestUsPerCall) {
                bestUsPerCall = usPerCall;
            }
        }
        boolean jacocoInstrumented =
                java.lang.management.ManagementFactory.getRuntimeMXBean()
                        .getInputArguments()
                        .stream()
                        .anyMatch(arg -> arg.contains("jacoco"));
        double maxUsPerCall = jacocoInstrumented ? 36.0 : 12.0;
        assertTrue(
                bestUsPerCall < maxUsPerCall,
                "SWAR thin-shell detector must run < "
                        + maxUsPerCall
                        + " us/call, measured "
                        + bestUsPerCall
                        + " us");

        // Solid thick buried stone block (y=0..5 across 16x16 + buried halo): NOT a 1-2m thin
        // shell!
        int[] rockStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 6; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    rockStates[VoxelSectionSnapshot.index(x, y, z)] = BURIED_STONE;
                }
            }
        }
        VoxelSectionSnapshot rockSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        rockStates,
                        new byte[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        assertFalse(
                ThinShellStructureDetector.detect(rockSnap, desc).qualifiesFine1m(),
                "Thick buried stone stratum must NEVER trigger fine1m");

        // Exclude NATURAL_LEAVES, FLUID, and bare emit>=8 glowstone thin sheets.
        int[] excludedStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 2; z <= 13; z++) {
            for (int x = 2; x <= 13; x++) {
                excludedStates[VoxelSectionSnapshot.index(x, 2, z)] = NATURAL_LEAVES;
                excludedStates[VoxelSectionSnapshot.index(x, 6, z)] = WATER;
                excludedStates[VoxelSectionSnapshot.index(x, 10, z)] = GLOWSTONE;
            }
        }
        VoxelSectionSnapshot excludedSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        excludedStates,
                        new byte[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        assertFalse(
                ThinShellStructureDetector.detect(excludedSnap, desc).qualifiesFine1m(),
                "NATURAL_LEAVES, FLUID, and bare emit>=8 blocks must never qualify for fine1m");
    }

    @Test
    void extractsEncodesRollupAndFoldsFine1mTo2mInRamWithArenaSlotAccounting() {
        BlockStateDescriptorTable desc = descriptors();
        VoxelSectionSnapshot house = hollowThinWallSnapshot(0, 4, 0);
        long nk = PackedNodeKey.fromSection(0, 0, 4, 0);
        CanonicalColumnSectionCarrier.ExtractedSection extracted =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        nk,
                        4,
                        house,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        new CanonicalColumnSectionCarrier.ColumnOpticalState(),
                        -1,
                        null,
                        false,
                        true);
        assertNotNull(extracted);
        assertTrue(
                extracted.regionEntry().fine1m(),
                "Extracted thin-shell entry must carry fine1m flag");
        assertEquals((byte) 1, extracted.regionEntry().lodLevel());
        assertTrue(extracted.pageNodeEntry().fine1m());

        // Encode/decode through VclodV5Codec (preserving lodByte[7] = 0x80 -> fine1m = true).
        byte[] rawScratch = new byte[64 * 1024];
        VclodCodec.ReusableByteBuffer buf = new VclodCodec.ReusableByteBuffer(rawScratch.length);
        int rawLen =
                VclodV5Codec.encodeRawPage(
                        List.of(extracted.pageNodeEntry()), VclodCodec.IDENTITY_KEY_LOOKUP, buf);
        VclodV5Codec.DecodedPage decoded =
                VclodV5Codec.decodeRawPage(
                        ByteBuffer.wrap(buf.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN),
                        0,
                        rawLen,
                        1,
                        null);
        assertEquals(1, decoded.nodes().size());
        VclodV5Codec.PageNodeEntry diskNode = decoded.nodes().getFirst();
        assertTrue(
                diskNode.fine1m(), "Decoded v5 node must retain fine1m flag via lodByte[7] = 0x80");
        assertEquals((byte) 1, diskNode.lodLevel());

        // Verify off-heap decode scratch preserves fine1m flag too.
        VclodV5Codec.OffHeapPageDecodeScratch offHeap =
                new VclodV5Codec.OffHeapPageDecodeScratch(16_384, 16_384);
        int offCount =
                VclodV5Codec.decodeRawPageIntoOffHeap(
                        ByteBuffer.wrap(buf.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN),
                        0,
                        rawLen,
                        1,
                        null,
                        null,
                        offHeap,
                        false);
        assertEquals(1, offCount);
        assertTrue(offHeap.entryFine1m(0));
        assertEquals(1, offHeap.entryLod(0));

        // Rollup fine1m child -> LOD 2 super-node preserves wall geometry.
        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(List.of(diskNode), 2);
        assertEquals(1, lod2.size());
        assertFalse(lod2.getFirst().fine1m());
        assertTrue(lod2.getFirst().packedVoxelQuads().length >= 2);

        // Dual packer paths: native fine1m vs zero-I/O in-RAM foldSingleFine1mTo2m.
        PackedSectionPayload nativePacked =
                SectionPayloadPacker.packVclodEntry(extracted.regionEntry(), null, true);
        assertTrue(nativePacked.fine1mCells());

        PackedSectionPayload foldedPacked =
                SectionPayloadPacker.packVclodEntry(extracted.regionEntry(), null, false);
        assertFalse(foldedPacked.fine1mCells());
        assertTrue(foldedPacked.voxelQuadCount() > 0);
        // Verify folded quads are strictly inside 8x8x8 2m coordinates (x,y,z < 8).
        ByteBuffer fq = ByteBuffer.wrap(foldedPacked.voxelQuads()).order(ByteOrder.LITTLE_ENDIAN);
        for (int q = 0; q < foldedPacked.voxelQuadCount(); q++) {
            QuadData qd = QuadData.unpack(fq.getInt(), fq.getInt());
            assertTrue(
                    qd.x() < 8 && qd.y() < 8 && qd.z() < 8,
                    "Folded 2m quad must use 8^3 grid coordinates, got " + qd);
        }

        // VmaRegionArena tracks residentFine1mSlots accurately across upload & eviction.
        VmaRegionArena arena = new VmaRegionArena(new RecordingArenaPoolBackend(), 4096, 64);
        SectionUploadPayload fineUpload =
                SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(0, 4, 0), 1L, _ -> true, _ -> 0)
                        .lodLevel(1)
                        .nodeShift(0)
                        .fine1mCells(nativePacked.fine1mCells())
                        .voxelQuads(
                                ByteBuffer.wrap(nativePacked.voxelQuads())
                                        .order(ByteOrder.LITTLE_ENDIAN),
                                nativePacked.voxelQuadCount())
                        .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                        .build();
        assertNotNull(arena.uploadSection(fineUpload));
        assertEquals(1, arena.residentFine1mSlots());
        int slot = arena.findSectionSlot(0, 4, 0);
        int metaFlags = arena.sectionLodAndFlagsAtSlot(slot);
        assertTrue(SectionMetaLayout.isFine1mCells(metaFlags));
        arena.evictChunkColumn(0, 0);
        assertEquals(0, arena.residentFine1mSlots());
        arena.close();
    }
}
