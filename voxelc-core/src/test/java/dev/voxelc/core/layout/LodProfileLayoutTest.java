package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for 4-bit {@code lodProfileId} packing in {@link GeneralQuadLayout},
 * 3-axis 1D chain metadata packing, and 32-byte {@link LodProfileLayout} GPU table serialization.
 */
final class LodProfileLayoutTest {

    @Test
    void generalQuadPackedMetaRoundTrips4BitLodProfileIdWithoutDisturbingNeighbors() {
        for (int profileId = 0; profileId <= GeneralQuadLayout.LOD_PROFILE_MAX; profileId++) {
            for (int dirHint = 0; dirHint <= GeneralQuadLayout.NORMAL_DIR_HINT_OCT16; dirHint++) {
                int meta = GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        true,
                        false,
                        true,
                        true,
                        dirHint,
                        true,
                        profileId,
                        0xBEEF
                );
                assertEquals(profileId, GeneralQuadLayout.lodProfileId(meta));
                assertEquals(profileId, GeneralQuadLayout.cutoutLodTag(meta));
                assertEquals(dirHint, GeneralQuadLayout.normalDirHint(meta));
                assertTrue(GeneralQuadLayout.isTriangle(meta));
                assertEquals(0xBEEF, GeneralQuadLayout.textureSlot(meta));
            }
        }
        assertEquals(8, GeneralQuadLayout.LOD_PROFILE_CROP_GRID);
        assertEquals(9, GeneralQuadLayout.LOD_PROFILE_CLEAR_GLASS_INNER);
        assertEquals(10, GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER);
        assertEquals(11, GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_INNER);
        assertThrows(IllegalArgumentException.class, () -> GeneralQuadLayout.packMeta(
                0, 0, false, false, false, false, 0, false, 16, 0));
    }

    @Test
    void packChain1dLightEncodesAxisRankRemainingAndStrandHash() {
        int packed = GeneralQuadLayout.packChain1dLight(
                0x1234, 7, 11, GeneralQuadLayout.CHAIN_AXIS_Z, 45);
        assertEquals(0x1234, packed & 0xFFFF);
        assertEquals(7, GeneralQuadLayout.chain1dRank(packed));
        assertEquals(11, GeneralQuadLayout.chain1dRemaining(packed));
        assertEquals(GeneralQuadLayout.CHAIN_AXIS_Z, GeneralQuadLayout.chain1dAxis(packed));
        assertEquals(45, GeneralQuadLayout.chain1dStrandHash(packed));

        // Legacy vine helper maps to CHAIN_AXIS_Y (0) with 6-bit strand hash compatibility.
        int vinePacked = GeneralQuadLayout.packVineChainLight(9, 2, 5, 19);
        assertEquals(GeneralQuadLayout.CHAIN_AXIS_Y, GeneralQuadLayout.chain1dAxis(vinePacked));
        assertEquals(2, GeneralQuadLayout.chain1dRank(vinePacked));
        assertEquals(5, GeneralQuadLayout.chain1dRemaining(vinePacked));
    }

    @Test
    void lodProfileLayoutRoundTrips32ByteStructAndDefault16ProfileTable() {
        assertEquals(32, LodProfileLayout.BYTE_SIZE);
        assertEquals(16, LodProfileLayout.MAX_PROFILES);
        assertEquals(512, LodProfileLayout.TABLE_BYTE_SIZE);

        LodProfileLayout.LodProfileGpu custom = new LodProfileLayout.LodProfileGpu(
                LodProfileLayout.ACTION_ENABLED
                        | LodProfileLayout.ACTION_PLANE_COLLAPSE
                        | LodProfileLayout.ACTION_FAR_CULL,
                LodProfileLayout.packUint8x4(28, 52, 0, 76),
                LodProfileLayout.packUint8x4(0, 1, 4, LodProfileLayout.packVerticalGain(0.90f, 1.30f)),
                LodProfileLayout.packUint8x4(0, 0, 0, 0),
                LodProfileLayout.PLANE_COLLAPSE_CROP_GRID,
                0,
                0,
                0
        );

        ByteBuffer buf = ByteBuffer.allocate(LodProfileLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        LodProfileLayout.writeTo(custom, buf, 0);
        assertEquals(custom, LodProfileLayout.readFrom(buf, 0));

        LodProfileLayout.LodProfileGpu[] defaults = LodProfileLayout.defaultTable();
        assertEquals(LodProfileLayout.MAX_PROFILES, defaults.length);
        assertEquals(0, defaults[GeneralQuadLayout.CUTOUT_LOD_PROTECTED].actionFlags());
        assertTrue((defaults[GeneralQuadLayout.CUTOUT_LOD_SHELL_0].actionFlags()
                & LodProfileLayout.ACTION_SOLIDIFY_OPAQUE) != 0);
        assertTrue((defaults[GeneralQuadLayout.LOD_PROFILE_CROP_GRID].actionFlags()
                & LodProfileLayout.ACTION_PLANE_COLLAPSE) != 0);
        assertEquals(LodProfileLayout.PLANE_COLLAPSE_CROP_GRID,
                defaults[GeneralQuadLayout.LOD_PROFILE_CROP_GRID].planeCollapseMode());
        assertTrue((defaults[GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER].actionFlags()
                & LodProfileLayout.ACTION_TRANSLUCENT_TO_OPAQUE) != 0);

        ByteBuffer tableBuf = ByteBuffer.allocate(LodProfileLayout.TABLE_BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        LodProfileLayout.writeTable(defaults, tableBuf, 0);
        for (int i = 0; i < LodProfileLayout.MAX_PROFILES; i++) {
            assertEquals(defaults[i], LodProfileLayout.readFrom(tableBuf, i * LodProfileLayout.BYTE_SIZE));
        }
    }
}
