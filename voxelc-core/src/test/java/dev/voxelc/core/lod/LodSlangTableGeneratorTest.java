package dev.voxelc.core.lod;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.compiler.cache.ShaderCacheKey;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link LodSlangTableGenerator}: verifies deterministic generation of
 * {@code common/lod_profile_table.slang}, {@link VirtualShaderOverlay} injection into
 * SPIR-V 1.5 compilation, and {@link ShaderCacheKey#overlayDigest()} invalidation.
 */
@Tag("contract")
final class LodSlangTableGeneratorTest {

    @Test
    void generatesGlobalTuningAndLodProfilesTableAndChangesOverlayDigestOnConfigEdit() {
        List<LodRuleSpec> baseRules = List.of(
                new LodRuleSpec(
                        "crop_grid", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CROP_GRID)),
                        LodProfileLayout.ACTION_PLANE_COLLAPSE | LodProfileLayout.ACTION_FAR_CULL,
                        28, 52, 0, 88, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_CROP_GRID, false, Set.of())
        );
        CompiledLodTable baseTable = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), baseRules);
        VirtualShaderOverlay overlayA = LodSlangTableGenerator.generateOverlay(baseTable);
        VirtualShaderOverlay overlayB = LodSlangTableGenerator.generateOverlay(baseTable);

        assertEquals(overlayA.contentDigest(), overlayB.contentDigest());
        String sourceA = overlayA.files().get(LodSlangTableGenerator.LOD_PROFILE_TABLE_PATH);
        assertTrue(sourceA.contains("module lod_profile_table;"));
        assertTrue(sourceA.contains("kLodGlobalTuning"));
        assertTrue(sourceA.contains("kLodBucketHardMaxDistSq"));
        assertTrue(sourceA.contains("kLodProfiles[16]"));
        assertTrue(sourceA.contains("0.9"));

        CompiledLodTable tunedTable = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS.applyPatch(
                        new LodGlobalTuning.Patch(0.85f, null, null, null, null, null, null, null, null)),
                Set.of(), Map.of(), baseRules);
        VirtualShaderOverlay overlayC = LodSlangTableGenerator.generateOverlay(tunedTable);
        assertNotEquals(overlayA.contentDigest(), overlayC.contentDigest());

        ShaderCacheKey keyA = ShaderCacheKey.forArtifact(
                "test-tag", "SPIRV", "spirv_1_5", List.of(), Map.of(),
                "0".repeat(64), overlayA.contentDigest(), "test-gpu", "passes/quad_setup", "quadSetupMain");
        ShaderCacheKey keyC = ShaderCacheKey.forArtifact(
                "test-tag", "SPIRV", "spirv_1_5", List.of(), Map.of(),
                "0".repeat(64), overlayC.contentDigest(), "test-gpu", "passes/quad_setup", "quadSetupMain");
        assertNotEquals(keyA.artifactId(), keyC.artifactId());
    }

    @Test
    void injectedLodProfileTableCompilesWithRefuxSlangBackendToValidSpirv15() {
        List<LodRuleSpec> rules = List.of(
                new LodRuleSpec(
                        "leaves_shell_0", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CUBE_VOLUMETRIC)),
                        LodProfileLayout.ACTION_SOLIDIFY_OPAQUE | LodProfileLayout.ACTION_HOLE_RGB_FALLBACK,
                        0, 0, 0, 0, 120, 16, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, true, Set.of())
        );
        CompiledLodTable compiled = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), rules);
        VirtualShaderOverlay overlay = LodSlangTableGenerator.generateOverlay(compiled)
                .withFile("tests/lod_table_probe.slang", """
                        module lod_table_probe;
                        import common.v2_types;
                        import common.lod_profile_table;

                        [[vk::binding(0, 0)]]
                        RWStructuredBuffer<uint> uOut;

                        [shader("compute")]
                        [numthreads(1, 1, 1)]
                        void probeMain()
                        {
                            let p = kLodProfiles[1u];
                            let v = asuint(kLodGlobalTuning.elevGainMin + kLodBucketHardMaxDistSq[0]);
                            uOut[0] = p.actionAndDist.x ^ v;
                        }
                        """);

        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            ShaderCompileOptions options = ShaderCompileOptions.spirv15(Map.of(), overlay);
            CompiledArtifact artifact = backend.compile(
                    CompileRequest.classpath("tests/lod_table_probe", "probeMain", options));
            SpirvTestAssertions.assertValidSpirv(artifact.bytecode());
        }
    }
}
