package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.ir.SectionVisualIR;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link CanonicalColumnSectionCarrier}: verifies real {@code
 * octantFullOpaque8}, bottom-up {@code 24 m} {@link
 * CanonicalColumnSectionCarrier.ColumnOpticalState}, mandatory air {@code TOMBSTONE} emission, and
 * unified {@link SectionVisualIR} ingestion.
 */
final class CanonicalColumnSectionCarrierTest {

    private static final int AIR = 0;
    private static final int STONE = 1;
    private static final int SAND = 2;
    private static final int WATER = 3;
    private static final int KELP = 4;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(6);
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
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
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
                SAND,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                12,
                12,
                0,
                0xFFE3D295,
                1.0f,
                0.0f);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                20,
                20,
                0,
                0xBC3F76E4,
                1.0f,
                0.0f);
        b.set(
                KELP,
                BlockStateFlagBit.SUBMERGED_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.40f,
                25,
                25,
                0,
                0xFF2E8B47,
                0.8f,
                0.2f);
        return b.build();
    }

    private static VoxelSectionSnapshot singleOctantStoneSnapshot(int cx, int sy, int cz) {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        // Fill ONLY octant 0 (ox=0, oy=0, oz=0 -> [0..7]^3) and octant 7 (ox=1, oy=1, oz=1 ->
        // [8..15]^3).
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                    states[VoxelSectionSnapshot.index(x + 8, y + 8, z + 8)] = STONE;
                }
            }
        }
        return new VoxelSectionSnapshot(
                cx, sy, cz, 1L, 1L, false, 0x3F, true, states, light, biomes);
    }

    private static VoxelSectionSnapshot allOpaqueBuriedSnapshot(int cx, int sy, int cz) {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(states, STONE);
        return new VoxelSectionSnapshot(
                cx, sy, cz, 1L, 1L, false, 0x3F, true, states, light, biomes);
    }

    private static VoxelSectionSnapshot sectionSnapshotFromCoreStates(
            int cx, int sy, int cz, int[] core4096) {
        int[] halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    halo[VoxelSectionSnapshot.index(x, y, z)] = core4096[(y << 8) | (z << 4) | x];
                }
            }
        }
        return new VoxelSectionSnapshot(cx, sy, cz, 1L, 1L, false, 0x3F, true, halo, light, biomes);
    }

    @Test
    void extractsRealOctantFullOpaque8ViaUnifiedSectionVisualIr() {
        BlockStateDescriptorTable desc = descriptors();
        VoxelSectionSnapshot octantSnap = singleOctantStoneSnapshot(2, 3, 4);
        long key = PackedNodeKey.packLod0(2, 3, 4);
        SectionVisualIR ir = new SectionVisualIR();
        ir.copyFromVoxelSectionView(key, octantSnap, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4);

        CanonicalColumnSectionCarrier.ExtractedSection out =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        ir,
                        desc,
                        new CanonicalColumnSectionCarrier.ColumnOpticalState(),
                        false,
                        false);
        assertNotNull(out);
        assertFalse(out.tombstone());
        byte expectedMask = (byte) ((1 << 0) | (1 << 7));
        assertEquals(expectedMask, out.regionEntry().octantFullOpaque8());
        assertEquals(expectedMask, out.pageNodeEntry().nodeFullOpaque8());

        // Exposed 16x16x16 all-opaque stone cube (air neighbor at +Y so quadCount > 0) preserves
        // octantFullOpaque8 == 0xFF,
        // whereas 100%-buried 0-quad interiors skip spurious disk writes on read-only flight
        // (emitTombstoneIfEmpty = false).
        VoxelSectionSnapshot exposedAllOpaque =
                sectionSnapshotFromCoreStates(2, 1, 4, allStoneCore());
        CanonicalColumnSectionCarrier.ExtractedSection exposedOpaqueOut =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        PackedNodeKey.packLod0(2, 1, 4),
                        1,
                        exposedAllOpaque,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        0xFF3F76E4,
                        null,
                        0xFF,
                        null,
                        false);
        assertNotNull(exposedOpaqueOut);
        assertEquals((byte) 0xFF, exposedOpaqueOut.regionEntry().octantFullOpaque8());
        assertEquals((byte) 0xFF, exposedOpaqueOut.pageNodeEntry().nodeFullOpaque8());
        assertFalse(
                exposedOpaqueOut.regionEntry().isTombstone(),
                "Exposed 0xFF node must NEVER masquerade as tombstone");

        // 100%-buried 0-quad interiors preserve a lean 24 B octantFullOpaque8 == 0xFF certificate
        // (0 quads, 0 B sidecar, 0 B GPU VRAM, !isTombstone) so LOD 1 -> LOD 2 rollup never turns
        // solid
        // underground strata into 16m³ air cavities or breaks SuperNodeCollapse.
        VoxelSectionSnapshot buried = allOpaqueBuriedSnapshot(2, 0, 4);
        CanonicalColumnSectionCarrier.ExtractedSection buriedOut =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        PackedNodeKey.packLod0(2, 0, 4),
                        0,
                        buried,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        0xFF3F76E4,
                        null,
                        0xFF,
                        null,
                        false);
        assertNotNull(
                buriedOut,
                "Buried 0xFF solid section must emit lean 0-quad opaque stub for LOD 2 rollup");
        assertEquals((byte) 0xFF, buriedOut.regionEntry().octantFullOpaque8());
        assertEquals((byte) 0xFF, buriedOut.pageNodeEntry().nodeFullOpaque8());
        assertEquals(0, buriedOut.regionEntry().packedVoxelQuads().length);
        assertEquals(0, buriedOut.regionEntry().volumetricSidecar().length);
        assertFalse(
                buriedOut.regionEntry().isTombstone(),
                "Buried 0xFF stub must NEVER masquerade as tombstone");
    }

    private static int[] allStoneCore() {
        int[] core = new int[4096];
        Arrays.fill(core, STONE);
        return core;
    }

    @Test
    void carriesBottomUp24mColumnOpticalStateAndResetsAcrossAirGaps() {
        BlockStateDescriptorTable desc = descriptors();

        // sy = 2: sand seabed at y=0..1 + submerged kelp stalk up to y=15, filled with water above
        // seabed.
        int[] sy2Core = new int[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = (y << 8) | (z << 4) | x;
                    if (y <= 1) {
                        sy2Core[idx] = SAND;
                    } else if (x == 4 && z == 4 && y <= 14) {
                        sy2Core[idx] = KELP;
                    } else {
                        sy2Core[idx] = WATER;
                    }
                }
            }
        }
        // sy = 3: water column above, surface at y=10 (so water surface Y = 58, kelp top Y = 46 ->
        // 12 m depth <= 24 m).
        int[] sy3Core = new int[4096];
        for (int y = 0; y <= 10; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sy3Core[(y << 8) | (z << 4) | x] = WATER;
                }
            }
        }

        VoxelSectionSnapshot snap2 = sectionSnapshotFromCoreStates(0, 2, 0, sy2Core);
        VoxelSectionSnapshot snap3 = sectionSnapshotFromCoreStates(0, 3, 0, sy3Core);
        long key3 = PackedNodeKey.packLod0(0, 3, 0);

        CanonicalColumnSectionCarrier.ColumnOpticalState liveCarry =
                new CanonicalColumnSectionCarrier.ColumnOpticalState();
        CanonicalColumnSectionCarrier.extractLod1Section(
                PackedNodeKey.packLod0(0, 2, 0),
                2,
                snap2,
                desc,
                0xFF79C05A,
                0xFF59AE30,
                0xFF3F76E4,
                liveCarry,
                -1,
                sy2Core,
                false);
        CanonicalColumnSectionCarrier.ExtractedSection withCarry =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        key3,
                        3,
                        snap3,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        0xFF3F76E4,
                        liveCarry.copy(),
                        -1,
                        sy3Core,
                        false);

        CanonicalColumnSectionCarrier.ExtractedSection withoutCarry =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        key3,
                        3,
                        snap3,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        0xFF3F76E4,
                        new CanonicalColumnSectionCarrier.ColumnOpticalState(),
                        -1,
                        sy3Core,
                        false);

        assertNotNull(withCarry);
        assertNotNull(withoutCarry);
        assertFalse(
                Arrays.equals(
                        withCarry.regionEntry().packedVoxelQuads(),
                        withoutCarry.regionEntry().packedVoxelQuads()),
                "24 m bottom-up kelp/sand optical carry must alter water quads vs uncarried surface section");

        // An intervening air gap must reset ColumnOpticalState cleanly (matching
        // McaPureJdkDecoder).
        CanonicalColumnSectionCarrier.ColumnOpticalState gappedCarry =
                new CanonicalColumnSectionCarrier.ColumnOpticalState();
        CanonicalColumnSectionCarrier.extractLod1Section(
                PackedNodeKey.packLod0(0, 0, 0),
                0,
                snap2,
                desc,
                0xFF79C05A,
                0xFF59AE30,
                0xFF3F76E4,
                gappedCarry,
                -1,
                sy2Core,
                false);
        CanonicalColumnSectionCarrier.ExtractedSection afterGap =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        key3,
                        3,
                        snap3,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        0xFF3F76E4,
                        gappedCarry,
                        -1,
                        sy3Core,
                        false);
        assertArrayEquals(
                withoutCarry.regionEntry().packedVoxelQuads(),
                afterGap.regionEntry().packedVoxelQuads(),
                "Skipped air sections must reset ColumnOpticalState instead of leaking deep floor across caverns");
    }

    @Test
    void emitsMandatoryTombstoneOnAirEditWhenRequested() {
        BlockStateDescriptorTable desc = descriptors();
        long key = PackedNodeKey.packLod0(5, 4, -2);

        CanonicalColumnSectionCarrier.ExtractedSection suppressed =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        key, 4, null, desc, 0, 0, 0, null, -1, null, false);
        assertNull(suppressed);

        CanonicalColumnSectionCarrier.ExtractedSection tombstone =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        key, 4, null, desc, 0, 0, 0, null, -1, null, true);
        assertNotNull(tombstone);
        assertTrue(tombstone.tombstone());
        assertTrue(tombstone.regionEntry().isTombstone());
        assertTrue(CanonicalColumnSectionCarrier.isTombstone(tombstone.regionEntry()));
        assertTrue(CanonicalColumnSectionCarrier.isTombstone(tombstone.pageNodeEntry()));
        assertEquals(0, tombstone.regionEntry().packedVoxelQuads().length);
        assertEquals(0, tombstone.regionEntry().macroCards16().length);
    }
}
