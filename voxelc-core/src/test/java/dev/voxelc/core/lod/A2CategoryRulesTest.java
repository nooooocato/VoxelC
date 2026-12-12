package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.world.BlockStateFlagBit;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0/L1 tests for Track U2b FR-2 A2 category rules and K3a shader parity:
 * {@code CUBE_GLASS} M1 inner cull, {@code FLUID_TRANSLUCENT}, {@code lightEmission >= 4}
 * never-culled min {@code 1.0 px} energy-conserving boost, {@code < 0.35 px} thin filament cull
 * with {@code STRUCTURAL_LATTICE} exemption, {@code > 64 m} static BE proxies, and
 * {@code MAT_CLASS_FOLIAGE} + {@code packedMeta[15]} porosity AO shader wiring.
 */
final class A2CategoryRulesTest {

    @Test
    void thinNonEmissiveFilamentsCullWhileStructuralLatticeAndEmissiveSourcesSurvive() {
        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);

        // Micro-filament (0.04m x 0.20m) at distance where projected size < 0.35 px:
        assertTrue(TopologicalQuadClassifier.shouldCullThinFilament(0.008f, 1, 0, false),
                "Thin non-emissive filament (< 0.35 px, lightEmission < 4, non-lattice) must cull cleanly");

        // STRUCTURAL_LATTICE (iron bars / glass panes / chains / grates) is exempt:
        assertTrue(!TopologicalQuadClassifier.shouldCullThinFilament(
                        0.008f, 1, 0, BlockStateFlagBit.STRUCTURAL_LATTICE.mask() != 0),
                "STRUCTURAL_LATTICE must be exempt from < 0.35 px thin-filament culling");

        // lightEmission >= 4 (torches, lanterns, fire) is NEVER culled and clamps >= 1.0 px with energy conservation:
        assertTrue(!TopologicalQuadClassifier.shouldCullThinFilament(0.008f, 4, 14, false),
                "lightEmission >= 4 fire/torches/lanterns must NEVER be culled");
        float scale = TopologicalQuadClassifier.emissiveEnergyConservationScale(0.25f);
        assertEquals(0.25f, scale, 1e-4f,
                "Emissive clamping from 0.25 px -> 1.0 px must scale intensity by area ratio (0.25x)");
        assertEquals(1.0f, TopologicalQuadClassifier.emissiveEnergyConservationScale(2.0f), 1e-4f,
                "Quads already >= 1.0 px must retain 1.0x intensity");
    }

    @Test
    void cubeGlassInnerFacesCullAndStaticBlockEntitiesUseProxyAbove64m() {
        assertTrue(TopologicalQuadClassifier.shouldCullGlassInnerFace(ModelPrototype.CUBE_GLASS, 1),
                "CUBE_GLASS inner faces (depth >= 1) must cull at M1");
        assertTrue(!TopologicalQuadClassifier.shouldCullGlassInnerFace(ModelPrototype.CUBE_GLASS, 0),
                "CUBE_GLASS outer specular shell (depth == 0) must be retained");
        assertTrue(TopologicalQuadClassifier.shouldUseStaticBlockEntityProxy(true, 64.5f),
                "Static BlockEntities beyond 64 m must switch to proxy box representation");
        assertTrue(!TopologicalQuadClassifier.shouldUseStaticBlockEntityProxy(true, 63.0f),
                "Static BlockEntities within 64 m retain detailed model geometry");

        Stream1SectionScratch scratch = new Stream1SectionScratch();
        scratch.clear();
        TopologicalQuadClassifier.floodFillExteriorAir(scratch);
        Stream1SectionScratch.MutableQuadSoa quads = new Stream1SectionScratch.MutableQuadSoa(4);
        int translucentMeta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_TRANSLUCENT, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                true, false, false, false, QuadDirection.UP.dir(), false, false, 2);
        // Inner CUBE_GLASS quad vs FLUID_TRANSLUCENT water quad:
        quads.add(4f, 4f, 4f, translucentMeta, 1f, 0f, 0f, 0x80FFFFFF, 0f, 0f, 1f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0, 0, false, (byte) Stream1SectionScratch.CLASS_GLASS_INNER);
        quads.add(5f, 4f, 5f, translucentMeta, 1f, 0f, 0f, 0xC0FFFFFF, 0f, 0f, 1f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0, 0, false, (byte) Stream1SectionScratch.CLASS_FLUID_TRANSLUCENT);
        TopologicalQuadClassifier.classifyAndBucketQuads(scratch, quads);
        assertEquals(1, quads.size(), "Inner CUBE_GLASS quad must be culled while FLUID_TRANSLUCENT survives");
    }

    @Test
    void foliageMaterialClassAndShaderPorosityAoContractHoldAcrossBothPaths() throws IOException {
        assertEquals(3, MaterialEntryLayout.MAT_CLASS_FOLIAGE,
                "MaterialEntryLayout must expose MAT_CLASS_FOLIAGE = 3");
        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("MAT_CLASS_FOLIAGE") && v2Types.contains("isGeneralShellPorosityAo("),
                "v2_types.slang must define MAT_CLASS_FOLIAGE and packedMeta[15] isGeneralShellPorosityAo()");

        String generalShading = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/general_shading.slang"),
                StandardCharsets.UTF_8);
        assertTrue(generalShading.contains("isGeneralShell1Backplate(")
                        && generalShading.contains("isGeneralShell0Canopy(")
                        && generalShading.contains("MAT_CLASS_FOLIAGE"),
                "general_shading.slang must apply porosityAo on BOTH Shell-1 backplates and Shell-0/solidified foliage");
    }
}
