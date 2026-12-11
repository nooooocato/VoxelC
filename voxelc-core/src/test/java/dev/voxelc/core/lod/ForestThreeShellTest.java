package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 tests for Track U2b FR-2 Forest 3-Shell SWAR Early-Z:
 * {@code Shell >= 3} culled at build time, {@code Shell 0} sharp Tier-A cutout,
 * {@code Shell 1} {@code GeneralQuad.packedMeta[15]} porosity AO + {@code RENDER_LAYER_OPAQUE}
 * Early-Z promotion, and {@code #voxelc:disable_volumetric_cutout} exemption.
 */
final class ForestThreeShellTest {

    @Test
    void swarThreeShellErosionCullsDepthThreePlusPromotesShellOneAndHonorsDisableTag() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();

        // Build a 7x7x7 volumetric canopy cube at [2..8]^3 (with Shell 0 on outer faces, Shell 1 at [3..7],
        // Shell 2 at [4..6], and center (5,5,5) at depth 3 == Shell >= 3).
        for (int y = 2; y <= 8; y++) {
            for (int z = 2; z <= 8; z++) {
                for (int x = 2; x <= 8; x++) {
                    scratch.setVolumetricCanopy(x, y, z, false);
                }
            }
        }
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);
        TopologicalQuadClassifier.erodeForestThreeShells(scratch);

        assertEquals(0, TopologicalQuadClassifier.canopyShellDepth(scratch, 2, 5, 5), "Outer skin must be Shell 0");
        assertEquals(1, TopologicalQuadClassifier.canopyShellDepth(scratch, 3, 5, 5), "1m deep must be Shell 1");
        assertEquals(2, TopologicalQuadClassifier.canopyShellDepth(scratch, 4, 5, 5), "2m deep must be Shell 2");
        assertTrue(TopologicalQuadClassifier.canopyShellDepth(scratch, 5, 5, 5) >= 3,
                "Center of 7x7x7 canopy must be Shell >= 3 for static build-time cull");

        // Emit Shell 0, Shell 1, Shell 3 quads plus an exempt #voxelc:disable_volumetric_cutout quad at depth 3.
        Stream1SectionScratch.MutableQuadSoa quads = new Stream1SectionScratch.MutableQuadSoa(16);
        int baseCutoutMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, QuadDirection.UP.dir(), false, false, false, 7);

        // Shell 0 quad (remains CUTOUT, zero porosity bit)
        quads.add(2f, 5f, 5f, baseCutoutMeta, 1f, 0f, 0f, 0xFFFFFFFF, 0f, 0f, 1f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0, 0, false, (byte) Stream1SectionScratch.CLASS_CANOPY);
        // Shell 1 quad (flipped to OPAQUE for Early-Z Subpass 0 + packedMeta[15] porosity AO)
        quads.add(3f, 5f, 5f, baseCutoutMeta, 1f, 0f, 0f, 0xFFFFFFFF, 0f, 0f, 1f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0, 0, false, (byte) Stream1SectionScratch.CLASS_CANOPY);
        // Shell 3 quad (culled at build time)
        quads.add(5f, 5f, 5f, baseCutoutMeta, 1f, 0f, 0f, 0xFFFFFFFF, 0f, 0f, 1f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0, 0, false, (byte) Stream1SectionScratch.CLASS_CANOPY);
        // Exempt (#voxelc:disable_volumetric_cutout) quad at (5,5,5) — never culled or promoted
        quads.add(5f, 5f, 5f, baseCutoutMeta, 1f, 0f, 0f, 0xFFFFFFFF, 0f, 0f, 1f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0, 0, true, (byte) Stream1SectionScratch.CLASS_CANOPY);

        TopologicalQuadClassifier.classifyAndBucketQuads(scratch, quads);

        // Shell 3 quad must be culled, leaving 3 quads (Shell 0, Shell 1 promoted, Exempt).
        assertEquals(3, quads.size(), "Non-exempt Shell >= 3 foliage quad must be statically culled");

        boolean foundShell0Cutout = false;
        boolean foundShell1OpaquePorosity = false;
        boolean foundExemptCutout = false;
        for (int i = 0; i < quads.size(); i++) {
            int meta = quads.packedMeta(i);
            float ox = quads.originX(i);
            int layer = GeneralQuadLayout.renderLayer(meta);
            boolean porosity = GeneralQuadLayout.hasShellPorosityAo(meta);
            if (ox == 2f) {
                assertEquals(GeneralQuadLayout.LAYER_CUTOUT, layer, "Shell 0 must remain sharp CUTOUT");
                assertFalse(porosity, "Shell 0 must not carry Shell-1 porosity AO flag");
                foundShell0Cutout = true;
            } else if (ox == 3f) {
                assertEquals(GeneralQuadLayout.LAYER_OPAQUE, layer,
                        "Shell 1 must promote to RENDER_LAYER_OPAQUE for Early-Z Subpass 0");
                assertTrue(porosity, "Shell 1 must set GeneralQuad.packedMeta[15] porosity AO");
                foundShell1OpaquePorosity = true;
            } else if (ox == 5f) {
                assertEquals(GeneralQuadLayout.LAYER_CUTOUT, layer,
                        "#voxelc:disable_volumetric_cutout must keep CUTOUT");
                assertFalse(porosity);
                foundExemptCutout = true;
            }
        }
        assertTrue(foundShell0Cutout && foundShell1OpaquePorosity && foundExemptCutout);
    }
}
