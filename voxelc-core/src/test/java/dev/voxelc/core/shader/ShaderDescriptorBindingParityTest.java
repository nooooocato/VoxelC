package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Automated SPIR-V reflection parity gate verifying that every {@link ComputePassId}'s compiled
 * {@code .slang} shader matches its declarative {@link DescriptorPlan} in binding index, descriptor
 * type, and Set 1 bindless usage, alongside single-source {@link ArenaPoolId} binding lookup and
 * type-safe {@link MaterialTable.WeightedVariantInput} handle factories.
 */
final class ShaderDescriptorBindingParityTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = new RefuxSlangBackend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void everyComputePassSpirvDescriptorsMatchComputePassIdDescriptorPlan() {
        for (ComputePassId passId : ComputePassId.values()) {
            String modulePath = passId.shaderPath().endsWith(".slang")
                    ? passId.shaderPath().substring(0, passId.shaderPath().length() - ".slang".length())
                    : passId.shaderPath();
            CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                    modulePath,
                    passId.entryPoint(),
                    ShaderStage.COMPUTE,
                    ShaderCompileOptions.spirv15(Map.of())));
            byte[] spirv = compiled.bytecode();
            SpirvTestAssertions.assertValidSpirv(spirv);

            DescriptorPlan plan = passId.descriptorPlan();
            Map<String, SpirvTestAssertions.SpirvDescriptorKind> reflected =
                    SpirvTestAssertions.extractDescriptorBindingKinds(spirv);

            boolean spirvUsesSet1 = false;
            for (Map.Entry<String, SpirvTestAssertions.SpirvDescriptorKind> entry : reflected.entrySet()) {
                String[] parts = entry.getKey().split(":");
                int set = Integer.parseInt(parts[0]);
                int binding = Integer.parseInt(parts[1]);
                if (set == 1) {
                    spirvUsesSet1 = true;
                    assertTrue(plan.usesBindlessSet1(),
                            passId + " emits set=1 binding " + binding + " but DescriptorPlan.usesBindlessSet1=false");
                    assertEquals(SpirvTestAssertions.SpirvDescriptorKind.COMBINED_IMAGE_SAMPLER, entry.getValue(),
                            passId + " set=1 binding " + binding + " must be COMBINED_IMAGE_SAMPLER");
                    continue;
                }
                assertEquals(0, set, passId + " emitted unexpected descriptor set " + set);
                assertTrue(binding >= 0 && binding < plan.totalBindings(),
                        passId + " emitted set=0 binding " + binding
                                + " outside DescriptorPlan totalBindings=" + plan.totalBindings());
                DescriptorPlan.DescriptorBinding declared = plan.bindings().get(binding);
                assertEquals(declared.type().name(), entry.getValue().name(),
                        passId + " set=0 binding " + binding + " (" + declared.name()
                                + ") type mismatch: plan=" + declared.type() + ", spirv=" + entry.getValue());
            }
            assertEquals(plan.usesBindlessSet1(), spirvUsesSet1,
                    passId + " DescriptorPlan.usesBindlessSet1=" + plan.usesBindlessSet1()
                            + " disagrees with reflected SPIR-V set=1 presence=" + spirvUsesSet1);
        }
    }

    @Test
    void everyArenaPoolIdRoundTripsViaCanonicalShaderBindingName() {
        for (ArenaPoolId pool : ArenaPoolId.values()) {
            String name = pool.shaderBindingName();
            assertNotNull(name, pool + " must declare a canonical shader binding name");
            assertFalse(name.isBlank(), pool + " shader binding name must not be blank");
            assertSame(pool, ArenaPoolId.fromShaderBindingName(name),
                    "ArenaPoolId.fromShaderBindingName must round-trip " + pool);
        }
    }

    @Test
    void weightedVariantInputFactoriesProduceValidatedDualTierHandles() {
        MaterialTable.WeightedVariantInput atlas =
                MaterialTable.WeightedVariantInput.blockAtlas(0f, 0f, 1f, 1f, 0, 1);
        assertEquals(MaterialEntryLayout.TIER_B_BLOCK_ATLAS_HANDLE, atlas.colorTexHandle());
        assertTrue(MaterialEntryLayout.isTierBHandle(atlas.colorTexHandle()));
        assertEquals(0, MaterialEntryLayout.tierBBindlessSlot(atlas.colorTexHandle()));

        MaterialTable.WeightedVariantInput tierB =
                MaterialTable.WeightedVariantInput.tierB(0f, 0f, 1f, 1f, 0, 17, 2);
        assertTrue(MaterialEntryLayout.isTierBHandle(tierB.colorTexHandle()));
        assertEquals(17, MaterialEntryLayout.tierBBindlessSlot(tierB.colorTexHandle()));

        MaterialTable.WeightedVariantInput tierA =
                MaterialTable.WeightedVariantInput.tierA(0f, 0f, 1f, 1f, 0, 3, 42, 4);
        assertFalse(MaterialEntryLayout.isTierBHandle(tierA.colorTexHandle()));
        assertEquals(3, MaterialEntryLayout.tierAPoolId(tierA.colorTexHandle()));
        assertEquals(42, MaterialEntryLayout.tierABaseLayer(tierA.colorTexHandle()));
    }
}
