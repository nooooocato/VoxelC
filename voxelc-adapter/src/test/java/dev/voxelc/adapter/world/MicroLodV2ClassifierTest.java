package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.MicroLodConfig;
import dev.voxelc.core.lod.MicroLodConfigParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for Phase 7 V2 pure physical classifiers:
 * {@code #} crop grid detection, clear/stained glass shells, X/Y/Z 1D chain run detector
 * (with automatic break on normal/UV/color mismatch), and {@link MicroLodConfig} blacklists.
 */
final class MicroLodV2ClassifierTest {

    @Test
    void detectsCropHashGridPhysicallyFromFourInteriorVerticalPlanes() {
        List<SubchunkExtractor.StaticModelQuad> cropQuads = List.of(
                // 2 X-normal vertical planes at x = 4.25 and x = 4.75
                verticalPlaneX(4.25f, 5f, 6f),
                verticalPlaneX(4.75f, 5f, 6f),
                // 2 Z-normal vertical planes at z = 6.25 and z = 6.75
                verticalPlaneZ(4f, 5f, 6.25f),
                verticalPlaneZ(4f, 5f, 6.75f)
        );
        assertTrue(PhysicalCutoutLodClassifier.isCropGridCell(cropQuads, 4, 5, 6),
                "4 interior vertical X+Z planes must be detected as a # crop grid");

        // Diagonal cross plant must NOT be classified as a # crop grid
        List<SubchunkExtractor.StaticModelQuad> crossQuads = List.of(
                new SubchunkExtractor.StaticModelQuad(
                        4.15f, 5f, 6.15f, 4.85f, 5f, 6.85f, 4.15f, 6f, 6.15f,
                        GeneralQuadLayout.LAYER_CUTOUT, false, null,
                        0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0)
        );
        assertEquals(false, PhysicalCutoutLodClassifier.isCropGridCell(crossQuads, 4, 5, 6));
    }

    @Test
    void detectsHorizontalXAndZ1dChainsAndBreaksAutomaticallyOnColorOrUvMismatch() {
        // 4 straight flat rails/redstone along +X (x = 2..5, y = 4.0625, z = 7),
        // with x=2,3,4 having power color 0xFF0000FF and x=5 having a different power color 0xFF000080.
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>();
        quads.add(horizontalTrackQuad(2f, 4.0625f, 7f, 0xFF0000FF, 0.0f));
        quads.add(horizontalTrackQuad(3f, 4.0625f, 7f, 0xFF0000FF, 0.0f));
        quads.add(horizontalTrackQuad(4f, 4.0625f, 7f, 0xFF0000FF, 0.0f));
        quads.add(horizontalTrackQuad(5f, 4.0625f, 7f, 0xFF000080, 0.0f)); // color break!

        // 3 straight flat rails along +Z (x = 10, y = 4.0625, z = 1..3), with z=3 having different UV (curve!)
        quads.add(horizontalTrackQuad(10f, 4.0625f, 1f, 0xFFFFFFFF, 0.25f));
        quads.add(horizontalTrackQuad(10f, 4.0625f, 2f, 0xFFFFFFFF, 0.25f));
        quads.add(horizontalTrackQuad(10f, 4.0625f, 3f, 0xFFFFFFFF, 0.50f)); // UV break!

        Chain1dRunDetector.detectAndTagHorizontalChains(quads);

        // X run: indices 0,1,2 form a length-3 X-chain; index 3 stays single/untagged (OVERLAY)
        for (int i = 0; i < 3; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            assertEquals(GeneralQuadLayout.CUTOUT_LOD_VINE, GeneralQuadLayout.lodProfileId(q.packedMeta()));
            assertEquals(GeneralQuadLayout.CHAIN_AXIS_X, GeneralQuadLayout.chain1dAxis(q.packedLight()));
            assertEquals(i, GeneralQuadLayout.chain1dRank(q.packedLight()));
            assertEquals(2 - i, GeneralQuadLayout.chain1dRemaining(q.packedLight()));
        }
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_OVERLAY,
                GeneralQuadLayout.lodProfileId(quads.get(3).packedMeta()),
                "Redstone quad with different power color must break the 1D chain");

        // Z run: indices 4,5 form a length-2 Z-chain; index 6 (different UV curve) breaks the chain
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_VINE, GeneralQuadLayout.lodProfileId(quads.get(4).packedMeta()));
        assertEquals(GeneralQuadLayout.CHAIN_AXIS_Z, GeneralQuadLayout.chain1dAxis(quads.get(4).packedLight()));
        assertEquals(0, GeneralQuadLayout.chain1dRank(quads.get(4).packedLight()));
        assertEquals(1, GeneralQuadLayout.chain1dRemaining(quads.get(4).packedLight()));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_OVERLAY,
                GeneralQuadLayout.lodProfileId(quads.get(6).packedMeta()),
                "Curved rail with different UV must break the 1D chain");
    }

    @Test
    void classifiesGlassShellsAndRespectsMicroLodConfigBlacklists() {
        MicroLodConfig config = MicroLodConfig.defaults().merge(MicroLodConfigParser.parseOverlay("""
                {
                  "disabledBlocks": ["minecraft:tinted_glass"],
                  "profiles": {
                    "stained_glass_outer": {
                      "excludeBlocks": ["minecraft:black_stained_glass"]
                    }
                  }
                }
                """));

        assertEquals(GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER,
                config.resolveProfileId("minecraft:red_stained_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                config.resolveProfileId("minecraft:tinted_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                config.resolveProfileId("minecraft:black_stained_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
    }

    private static SubchunkExtractor.StaticModelQuad verticalPlaneX(float x, float y, float z) {
        return new SubchunkExtractor.StaticModelQuad(
                x, y, z, x, y + 1f, z, x, y, z + 1f,
                GeneralQuadLayout.LAYER_CUTOUT, false, null,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0);
    }

    private static SubchunkExtractor.StaticModelQuad verticalPlaneZ(float x, float y, float z) {
        return new SubchunkExtractor.StaticModelQuad(
                x, y, z, x + 1f, y, z, x, y + 1f, z,
                GeneralQuadLayout.LAYER_CUTOUT, false, null,
                0xFFFFFFFF, 1, 0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0);
    }

    private static GeneralQuadLayout.GeneralQuad horizontalTrackQuad(
            float x, float y, float z, int packedColor, float uvU0) {
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.UP.dir(), false,
                GeneralQuadLayout.CUTOUT_LOD_OVERLAY, 0);
        return new GeneralQuadLayout.GeneralQuad(
                x, y, z, meta,
                1f, 0f, 0f, packedColor,
                0f, 0f, 1f, GeneralQuadLayout.packCutoutMaskAndOct16(5, 128, 128),
                uvU0, 0f, 0.0625f, 0f, 0f, 0.0625f,
                0xFFFFFFFF, 0xF0F0F0F0);
    }
}
