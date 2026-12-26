package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import dev.voxelc.core.vulkan.runtime.EngineGlobalDescriptorSet;
import dev.voxelc.core.vulkan.runtime.Set2Binding;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Automated full 3-Set SPIR-V reflection parity gate verifying every {@link ComputePassId}'s
 * compiled {@code .slang} shader against:
 *
 * <ul>
 *   <li>{@code set=0}: {@link EngineGraphResource#bySet0Binding(int)} (bindings {@code 0..17},
 *       exact type &amp; {@code OpName})
 *   <li>{@code set=1}: {@link ComputePassId#descriptorPlan()} transient push bindings (exact index,
 *       type &amp; {@code OpName})
 *   <li>{@code set=2}: {@link DescriptorPlan#usesBindless()} selective bindless ({@code
 *       g_Textures} @ 0, {@code g_ColorArrays} @ 1)
 *   <li>{@code set>=3}: strictly rejected (reserved for Shader Packs)
 * </ul>
 */
@Tag("contract")
final class ShaderDescriptorBindingParityTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void everyComputePassSpirvDescriptorsMatchThreeSetDescriptorContract() {
        for (ComputePassId passId : ComputePassId.values()) {
            String modulePath =
                    passId.shaderPath().endsWith(".slang")
                            ? passId.shaderPath()
                                    .substring(0, passId.shaderPath().length() - ".slang".length())
                            : passId.shaderPath();
            CompiledArtifact compiled =
                    compiler.compile(
                            CompileRequest.classpath(
                                    modulePath,
                                    passId.entryPoint(),
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15(Map.of())));
            byte[] spirv = compiled.bytecode();
            SpirvTestAssertions.assertValidSpirv(spirv);

            DescriptorPlan plan = passId.descriptorPlan();
            Map<String, SpirvTestAssertions.SpirvDescriptorKind> reflected =
                    SpirvTestAssertions.extractDescriptorBindingKinds(spirv);
            ShaderReflection reflection = SpirvInspector.inspect(spirv);
            Map<String, String> opNamesBySetBinding = new HashMap<>();
            for (ShaderReflection.DescriptorBinding b : reflection.bindings()) {
                opNamesBySetBinding.put(b.set() + ":" + b.binding(), b.name());
            }

            boolean spirvUsesSet2 = false;
            int reflectedSet1Count = 0;
            for (Map.Entry<String, SpirvTestAssertions.SpirvDescriptorKind> entry :
                    reflected.entrySet()) {
                String[] parts = entry.getKey().split(":");
                int set = Integer.parseInt(parts[0]);
                int binding = Integer.parseInt(parts[1]);
                String opName = opNamesBySetBinding.getOrDefault(entry.getKey(), "");
                assertFalse(
                        opName.isBlank(),
                        passId + " set=" + set + " binding=" + binding + " missing SPIR-V OpName");

                switch (set) {
                    case 0 -> {
                        assertTrue(
                                binding >= 0 && binding < EngineGraphResource.SET0_BINDING_COUNT,
                                passId + " emitted set=0 binding " + binding + " outside [0, 17]");
                        EngineGraphResource globalRes = EngineGraphResource.bySet0Binding(binding);
                        SpirvTestAssertions.SpirvDescriptorKind expectedKind =
                                switch (globalRes.set0VkDescriptorType()) {
                                    case VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER ->
                                            SpirvTestAssertions.SpirvDescriptorKind.UNIFORM_BUFFER;
                                    case VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER ->
                                            SpirvTestAssertions.SpirvDescriptorKind.STORAGE_BUFFER;
                                    default ->
                                            SpirvTestAssertions.SpirvDescriptorKind
                                                    .COMBINED_IMAGE_SAMPLER;
                                };
                        assertEquals(
                                expectedKind,
                                entry.getValue(),
                                passId
                                        + " set=0 binding "
                                        + binding
                                        + " ("
                                        + globalRes.slangName()
                                        + ") type mismatch: catalog="
                                        + expectedKind
                                        + ", spirv="
                                        + entry.getValue());
                        assertEquals(
                                globalRes.slangName(),
                                opName,
                                passId + " set=0 binding " + binding + " exact OpName mismatch");
                    }
                    case 1 -> {
                        reflectedSet1Count++;
                        assertTrue(
                                binding >= 0 && binding < plan.totalBindings(),
                                passId
                                        + " emitted set=1 binding "
                                        + binding
                                        + " outside Set 1 DescriptorPlan totalBindings="
                                        + plan.totalBindings());
                        DescriptorPlan.DescriptorBinding declared = plan.bindings().get(binding);
                        assertFalse(
                                declared.resource().isSet0Global(),
                                passId
                                        + " set=1 binding "
                                        + binding
                                        + " must not reference Set 0 resource");
                        assertEquals(
                                declared.type().name(),
                                entry.getValue().name(),
                                passId
                                        + " set=1 binding "
                                        + binding
                                        + " ("
                                        + declared.name()
                                        + ") type mismatch: plan="
                                        + declared.type()
                                        + ", spirv="
                                        + entry.getValue());
                        assertEquals(
                                declared.name(),
                                opName,
                                passId
                                        + " set=1 binding "
                                        + binding
                                        + " exact OpName mismatch: plan="
                                        + declared.name()
                                        + ", spirv="
                                        + opName);
                    }
                    case 2 -> {
                        spirvUsesSet2 = true;
                        assertTrue(
                                plan.usesBindless(),
                                passId
                                        + " emits set=2 binding "
                                        + binding
                                        + " but DescriptorPlan.usesBindless=false");
                        assertEquals(
                                SpirvTestAssertions.SpirvDescriptorKind.COMBINED_IMAGE_SAMPLER,
                                entry.getValue(),
                                passId
                                        + " set=2 binding "
                                        + binding
                                        + " must be COMBINED_IMAGE_SAMPLER");
                        Set2Binding set2 = Set2Binding.byBinding(binding);
                        assertEquals(
                                set2.slangName(),
                                opName,
                                passId + " set=2 binding " + binding + " exact OpName mismatch");
                    }
                    default ->
                            throw new AssertionError(
                                    passId
                                            + " emitted forbidden descriptor set="
                                            + set
                                            + " (set>=3 reserved for Shader Packs)");
                }
            }
            assertEquals(
                    plan.usesBindless(),
                    spirvUsesSet2,
                    passId
                            + " DescriptorPlan.usesBindless="
                            + plan.usesBindless()
                            + " disagrees with reflected SPIR-V set=2 presence="
                            + spirvUsesSet2);
            assertTrue(
                    reflectedSet1Count > 0 && reflectedSet1Count <= plan.totalBindings(),
                    passId
                            + " unexpected reflected set=1 count="
                            + reflectedSet1Count
                            + " for totalBindings="
                            + plan.totalBindings());
        }
    }

    @Test
    void slangHeadersMatchEngineGraphResourceSet0AndSet2BindingVerbatim() throws IOException {
        Pattern bindingDecl =
                Pattern.compile(
                        "\\[\\[vk::binding\\((\\d+),\\s*(\\d+)\\)\\]\\]\\s+public\\s+([A-Za-z0-9_]+)<[^>]+>\\s+([A-Za-z0-9_]+)");

        String frameBindingsSrc =
                readShaderResource("assets/voxelc/shaders/common/frame_bindings.slang");
        Map<Integer, String[]> set0Decls = new HashMap<>();
        Matcher m0 = bindingDecl.matcher(frameBindingsSrc);
        while (m0.find()) {
            int binding = Integer.parseInt(m0.group(1));
            int set = Integer.parseInt(m0.group(2));
            assertEquals(0, set, "frame_bindings.slang must only declare set=0 bindings");
            assertTrue(
                    set0Decls.put(binding, new String[] {m0.group(3), m0.group(4)}) == null,
                    "Duplicate set=0 binding in frame_bindings.slang: " + binding);
        }
        assertEquals(
                EngineGraphResource.SET0_BINDING_COUNT,
                set0Decls.size(),
                "frame_bindings.slang binding count must match all 20 Set 0 slots including SECTION_VISIBLE_BITS");
        for (int b = 0; b < EngineGraphResource.SET0_BINDING_COUNT; b++) {
            EngineGraphResource res = EngineGraphResource.bySet0Binding(b);
            String[] decl = set0Decls.get(b);
            assertNotNull(
                    decl,
                    "frame_bindings.slang missing binding " + b + " (" + res.slangName() + ")");
            String expectedType =
                    switch (res.set0VkDescriptorType()) {
                        case VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER -> "ConstantBuffer";
                        case VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER ->
                                res == EngineGraphResource.SECTION_VISIBLE_BITS
                                        ? "RWStructuredBuffer"
                                        : "StructuredBuffer";
                        default ->
                                (res == EngineGraphResource.CLIPMAP_VOLUME_3D
                                                || res == EngineGraphResource.CLIPMAP_VOLUME_3D_MAX)
                                        ? "Sampler3D"
                                        : "Sampler2D";
                    };
            assertEquals(
                    expectedType,
                    decl[0],
                    "frame_bindings.slang type mismatch at set=0 binding=" + b);
            assertEquals(
                    res.slangName(),
                    decl[1],
                    "frame_bindings.slang name mismatch at set=0 binding=" + b);
        }

        String bindlessSrc =
                readShaderResource("assets/voxelc/shaders/common/bindless_bindings.slang");
        Map<Integer, String> set2Decls = new HashMap<>();
        Matcher m2 = bindingDecl.matcher(bindlessSrc);
        while (m2.find()) {
            int binding = Integer.parseInt(m2.group(1));
            int set = Integer.parseInt(m2.group(2));
            assertEquals(2, set, "bindless_bindings.slang must only declare set=2 bindings");
            assertTrue(
                    set2Decls.put(binding, m2.group(4)) == null,
                    "Duplicate set=2 binding in bindless_bindings.slang: " + binding);
        }
        assertEquals(
                Set2Binding.COUNT,
                set2Decls.size(),
                "bindless_bindings.slang binding count must match Set2Binding.COUNT");
        for (Set2Binding b : Set2Binding.values()) {
            assertEquals(
                    b.slangName(),
                    set2Decls.get(b.binding()),
                    "bindless_bindings.slang name mismatch at set=2 binding=" + b.binding());
        }
    }

    private static String readShaderResource(String path) throws IOException {
        try (InputStream is =
                ShaderDescriptorBindingParityTest.class
                        .getClassLoader()
                        .getResourceAsStream(path)) {
            assertNotNull(is, "Missing shader resource: " + path);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void engineGlobalDescriptorSetMatches20BindingCatalog() {
        List<EngineGlobalDescriptorSet.BindingSpec> specs =
                EngineGlobalDescriptorSet.describeBindings();
        assertEquals(20, specs.size());
        for (int i = 0; i < 20; i++) {
            EngineGlobalDescriptorSet.BindingSpec spec = specs.get(i);
            assertEquals(i, spec.binding());
            assertEquals(EngineGraphResource.bySet0Binding(i), spec.resource());
            assertEquals(
                    EngineGraphResource.bySet0Binding(i).set0VkDescriptorType(),
                    spec.descriptorType());
        }
    }

    @Test
    void everyArenaPoolIdRoundTripsViaCanonicalShaderBindingName() {
        for (ArenaPoolId pool : ArenaPoolId.values()) {
            String name = pool.shaderBindingName();
            assertNotNull(name, pool + " must declare a canonical shader binding name");
            assertFalse(name.isBlank(), pool + " shader binding name must not be blank");
            assertSame(
                    pool,
                    ArenaPoolId.fromShaderBindingName(name),
                    "ArenaPoolId.fromShaderBindingName must round-trip " + pool);
        }
    }

    @Test
    void weightedVariantInputFactoriesProduceValidatedDualTierHandles() {
        MaterialTable.WeightedVariantInput atlas =
                MaterialTable.WeightedVariantInput.blockAtlas(0f, 0f, 1f, 1f, 0, 1);
        assertEquals(PackedTextureHandle.blockAtlas(), atlas.colorTexHandle());
        assertTrue(atlas.colorTexHandle().isTierB());
        assertEquals(0, atlas.colorTexHandle().tierBBindlessSlot());

        MaterialTable.WeightedVariantInput tierB =
                MaterialTable.WeightedVariantInput.tierB(0f, 0f, 1f, 1f, 0, 17, 2);
        assertTrue(tierB.colorTexHandle().isTierB());
        assertEquals(17, tierB.colorTexHandle().tierBBindlessSlot());

        MaterialTable.WeightedVariantInput tierA =
                MaterialTable.WeightedVariantInput.tierA(0f, 0f, 1f, 1f, 0, 3, 42, 4);
        assertFalse(tierA.colorTexHandle().isTierB());
        assertEquals(3, tierA.colorTexHandle().tierAPoolId());
        assertEquals(42, tierA.colorTexHandle().tierABaseLayer());
    }

    @Test
    void pascalReadOnlyCachingDecorationsMatchLdgCiAndTldLzContracts() {
        ShaderCompileOptions opts =
                ShaderCompileOptions.spirv15(
                        Map.of(),
                        BackendConfigGenerator.generateOverlay(BackendProfile.IMR_SSBO_MINMAX));

        byte[] prefixSpirv =
                compiler.compile(
                                CompileRequest.classpath(
                                        "passes/tile_prefix_sum",
                                        "tilePrefixSumMain",
                                        ShaderStage.COMPUTE,
                                        opts))
                        .bytecode();
        Set<String> prefixNonWritable = SpirvTestAssertions.extractNonWritableBindings(prefixSpirv);
        assertTrue(
                prefixNonWritable.contains("1:6"),
                "tile_prefix_sum uSetupCountBuf (1:6) must carry SPIR-V NonWritable (LDG.E.CI), got "
                        + prefixNonWritable);
        assertTrue(
                prefixNonWritable.contains("1:7"),
                "tile_prefix_sum uOccludedList (1:7) must carry SPIR-V NonWritable (LDG.E.CI), got "
                        + prefixNonWritable);
        assertTrue(
                prefixNonWritable.contains("1:9"),
                "tile_prefix_sum uOccludedQuads (1:9) must carry SPIR-V NonWritable (LDG.E.CI), got "
                        + prefixNonWritable);

        byte[] skySpirv =
                compiler.compile(
                                CompileRequest.classpath(
                                        "passes/sky_and_clouds",
                                        "skyAndCloudsMain",
                                        ShaderStage.COMPUTE,
                                        opts))
                        .bytecode();
        Map<String, SpirvTestAssertions.SpirvDescriptorKind> skyKinds =
                SpirvTestAssertions.extractDescriptorBindingKinds(skySpirv);
        assertEquals(
                SpirvTestAssertions.SpirvDescriptorKind.COMBINED_IMAGE_SAMPLER,
                skyKinds.get("1:1"),
                "sky_and_clouds uOutDepth (1:1) must be COMBINED_IMAGE_SAMPLER (Sampler2D.Load -> TLD.LZ)");

        byte[] transSpirv =
                compiler.compile(
                                CompileRequest.classpath(
                                        "passes/raster_translucent",
                                        "rasterTranslucentMain",
                                        ShaderStage.COMPUTE,
                                        opts))
                        .bytecode();
        Map<String, SpirvTestAssertions.SpirvDescriptorKind> transKinds =
                SpirvTestAssertions.extractDescriptorBindingKinds(transSpirv);
        assertEquals(
                SpirvTestAssertions.SpirvDescriptorKind.COMBINED_IMAGE_SAMPLER,
                transKinds.get("1:6"),
                "raster_translucent uCloudLayer (1:6) must be COMBINED_IMAGE_SAMPLER (Sampler2D.Load -> TLD.LZ)");
    }
}
