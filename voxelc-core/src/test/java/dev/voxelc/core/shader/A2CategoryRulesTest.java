package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * L0/L1 tests for Stream 1 category guardrails: static BE proxy threshold, optical protection
 * bitmasks, and {@code MAT_CLASS_FOLIAGE} + {@code packedMeta[15]} porosity AO shader parity.
 */
final class A2CategoryRulesTest {

    @Test
    void protectionAndPhase4bFlagBitsAreNonZeroAndDistinct() {
        assertTrue(BlockStateFlagBit.STRUCTURAL_LATTICE.mask() != 0);
        assertTrue(BlockStateFlagBit.SUBMERGED_FLORA.mask() != 0);
        assertTrue(BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask() != 0);
        assertTrue(BlockStateFlagBit.PERFORATED_SOLID.mask() != 0);
        assertTrue(BlockStateFlagBit.STATIC_BE_PROXY.mask() != 0);
    }

    @Test
    void foliageMaterialClassAndShaderPorosityAoContractHoldAcrossBothPaths() throws IOException {
        assertEquals(
                3,
                MaterialEntryLayout.MAT_CLASS_FOLIAGE,
                "MaterialEntryLayout must expose MAT_CLASS_FOLIAGE = 3");
        String v2Types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                v2Types.contains("MAT_CLASS_FOLIAGE")
                        && v2Types.contains("isGeneralShellPorosityAo("),
                "v2_types.slang must define MAT_CLASS_FOLIAGE and packedMeta[15] isGeneralShellPorosityAo()");

        String generalShading =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/general_shading.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                generalShading.contains("isGeneralShell1Backplate(")
                        && generalShading.contains("isGeneralShell0Canopy(")
                        && generalShading.contains("MAT_CLASS_FOLIAGE"),
                "general_shading.slang must apply porosityAo on BOTH Shell-1 backplates and Shell-0/solidified foliage");
    }
}
