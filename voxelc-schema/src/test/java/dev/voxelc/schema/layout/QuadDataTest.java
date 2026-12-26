package dev.voxelc.schema.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link QuadData} bitfield packing, including {@code FR-5} zero-ABI macro
 * per-face lighting ({@code word0[30:23] = (sky4 << 4) | blk4}) and canopy porosity AO ({@code
 * word1[23:22] = porosityAo2}) without shifting any existing bitfields.
 */
final class QuadDataTest {

    @Test
    void exhaustive4096MacroLightPorosityAndTopDropCombinationsPackAndUnpackLosslessly() {
        assertEquals(
                8, QuadData.BYTE_SIZE, "QuadData binary footprint must remain strictly 8 bytes");
        final int x = 13;
        final int y = 7;
        final int z = 9;
        final int w = 12;
        final int h = 5;
        final int dir = QuadDirection.NORTH.dir();
        final boolean biomeTint = true;
        final int matId = 0xBEEF;
        final boolean centerOcc = true;
        final boolean floraSplat = true;
        final int biomeIdx = 0xA7;

        for (int sky4 = 0; sky4 < 16; sky4++) {
            for (int blk4 = 0; blk4 < 16; blk4++) {
                int packedLight = QuadData.packMacroFaceLight(sky4, blk4);
                int w0 = QuadData.packWord0Raw(x, y, z, w, h, dir, packedLight, biomeTint);

                assertEquals(sky4, QuadData.unpackMacroSky4(w0), "sky4 mismatch");
                assertEquals(blk4, QuadData.unpackMacroBlk4(w0), "blk4 mismatch");

                QuadData q0 = QuadData.unpack(w0, 0);
                assertEquals(x, q0.x());
                assertEquals(y, q0.y());
                assertEquals(z, q0.z());
                assertEquals(w, q0.width());
                assertEquals(h, q0.height());
                assertEquals(dir, q0.direction().dir());
                assertEquals(biomeTint, q0.biomeTint());

                for (int porosityAo2 = 0; porosityAo2 < 4; porosityAo2++) {
                    for (int topDrop4 = 0; topDrop4 < 16; topDrop4++) {
                        int w1 =
                                QuadData.packWord1Raw(
                                        matId,
                                        centerOcc,
                                        floraSplat,
                                        topDrop4,
                                        porosityAo2,
                                        biomeIdx);
                        assertEquals(
                                porosityAo2,
                                QuadData.unpackMacroPorosityAo2(w1),
                                "porosityAo2 mismatch");

                        QuadData q1 = QuadData.unpack(w0, w1);
                        assertEquals(matId, q1.materialId());
                        assertEquals(centerOcc, q1.centerOccluded());
                        assertEquals(floraSplat, q1.floraSplat());
                        assertEquals(topDrop4, q1.topDrop4());
                        assertEquals(
                                porosityAo2,
                                q1.porosityAo2(),
                                "QuadData.unpack must preserve word1[23:22] porosityAo2");
                        assertEquals(biomeIdx, q1.biomeColorIdx());
                        QuadData repacked = QuadData.unpack(q1.packWord0(), q1.packWord1());
                        assertEquals(
                                porosityAo2,
                                repacked.porosityAo2(),
                                "QuadData.packWord1/unpack round-trip must preserve porosityAo2");
                    }
                }
            }
        }
    }
}
