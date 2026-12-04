package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;

import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.ViewportSizing;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.testutil.SpirvTestAssertions;
import dev.voxelc.compiler.api.ShaderStage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Phase 1 of {@code cull_scatter_tile_opt_20261130}:
 * <ul>
 *   <li>{@code ViewportSizing} and {@code ViewportResources} expose {@code occludedQuads} ({@code 262,144 × 4B})</li>
 *   <li>{@code CLEAR}, {@code QUAD_SETUP}, and {@code TILE_PREFIX_SUM} declare {@code occludedQuads} bindings</li>
 *   <li>{@code quad_setup.slang} performs per-quad Hi-Z culling with {@code uOccludedQuads} and overflow fallback</li>
 *   <li>Phase 2 scatters resurrected Bin 1 translucent quads before {@code RASTER_TRANSLUCENT}</li>
 * </ul>
 */
final class PerQuadHiZCullingContractTest {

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
    void viewportSizingAndResourcesExposeOccludedQuadsBuffer() {
        ViewportSizing sizing = ViewportSizing.compute(1920, 1009, 2_097_152, 2_097_152);
        assertEquals(262_144L * 4L, sizing.occludedQuadsBytes());

        Set<String> components = Arrays.stream(ViewportResourceSet.class.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(Collectors.toUnmodifiableSet());
        assertTrue(components.contains("occludedQuads"),
                "ViewportResources must expose occludedQuads buffer");
    }

    @Test
    void clearAndQuadSetupAndPrefixSumDeclareOccludedQuadsBindings() {
        assertEquals(8, ComputePassId.CLEAR.descriptorPlan().ssboCount());
        assertEquals(13, ComputePassId.QUAD_SETUP.descriptorPlan().ssboCount());
        assertEquals(1, ComputePassId.QUAD_SETUP.descriptorPlan().samplerCount());
        assertEquals(16, ComputePassId.QUAD_SETUP_GENERAL.descriptorPlan().ssboCount());
        assertEquals(2, ComputePassId.QUAD_SETUP_GENERAL.descriptorPlan().samplerCount());
        assertEquals(11, ComputePassId.TILE_PREFIX_SUM.descriptorPlan().ssboCount());
    }

    @Test
    void shadersCompileToSpirv15WithPerQuadHiZAndPhase2Bin1Scatter() throws IOException {
        CompiledArtifact clear = compiler.compile(CompileRequest.classpath(
                "passes/clear", "clearMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(clear.bytecode());
        assertEquals(
                IntStream.rangeClosed(0, 7).mapToObj(b -> "0:" + b).collect(Collectors.toUnmodifiableSet()),
                SpirvTestAssertions.extractDescriptorBindings(clear.bytecode()));

        CompiledArtifact quadSetup = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup", "quadSetupMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(quadSetup.bytecode());
        Set<String> expectedQuadSetupBindings = IntStream.rangeClosed(0, 13)
                .mapToObj(b -> "0:" + b)
                .collect(Collectors.toUnmodifiableSet());
        assertEquals(expectedQuadSetupBindings, SpirvTestAssertions.extractDescriptorBindings(quadSetup.bytecode()));

        CompiledArtifact quadSetupGeneral = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup_general", "quadSetupGeneralMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(quadSetupGeneral.bytecode());
        Set<String> expectedQuadSetupGeneralBindings = Stream.concat(
                IntStream.rangeClosed(0, 17).mapToObj(b -> "0:" + b),
                Stream.of("1:0")
        ).collect(Collectors.toUnmodifiableSet());
        assertEquals(expectedQuadSetupGeneralBindings,
                SpirvTestAssertions.extractDescriptorBindings(quadSetupGeneral.bytecode()));

        CompiledArtifact prefixSum = compiler.compile(CompileRequest.classpath(
                "passes/tile_prefix_sum", "tilePrefixSumMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(prefixSum.bytecode());
        assertEquals(
                IntStream.rangeClosed(0, 10).mapToObj(b -> "0:" + b).collect(Collectors.toUnmodifiableSet()),
                SpirvTestAssertions.extractDescriptorBindings(prefixSum.bytecode()));

        String quadSetupSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                StandardCharsets.UTF_8);
        assertTrue(quadSetupSrc.contains("tryCullQuadByHiZ"),
                "quad_setup.slang must run per-quad Hi-Z culling via tryCullQuadByHiZ");
        assertTrue(quadSetupSrc.contains("uOccludedQuads"),
                "quad_setup.slang must append occluded quads to uOccludedQuads");

        String tileScatterSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/tile_scatter.slang"),
                StandardCharsets.UTF_8);
        assertTrue(tileScatterSrc.contains("binLayer == 0u && quadIdx < uSetupCountBuf[1]"),
                "tile_scatter.slang must only skip Phase-1 Bin 0 quads in Phase 2 so Bin 1 translucent quads scatter");
    }

    @Test
    void frameExecutorDispatchesBothBinsInPhase2PrefixSum() throws IOException {
        String executorSrc = Files.readString(
                Path.of("src/main/java/dev/voxelc/core/vulkan/runtime/VulkanFrameExecutor.java"),
                StandardCharsets.UTF_8);
        String binderSrc = Files.readString(
                Path.of("src/main/java/dev/voxelc/core/vulkan/runtime/VulkanFrameDescriptorBinder.java"),
                StandardCharsets.UTF_8);
        assertTrue(binderSrc.contains("vr.occludedQuads().buffer()"),
                "VulkanFrameDescriptorBinder must bind vr.occludedQuads().buffer()");
        assertTrue(executorSrc.contains("Phase 2b: tile_prefix_sum for Bin 0 + Bin 1"),
                "VulkanFrameExecutor Phase 2 must dispatch tile_prefix_sum for both Bin 0 and Bin 1");
        assertTrue(executorSrc.contains("indirectPhase2PrefixSumOffset("),
                "VulkanFrameExecutor Phase 2 tile_prefix_sum must use vkCmdDispatchIndirect for zero-resurrection skip");

        String prefixSumSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                StandardCharsets.UTF_8);
        assertTrue(prefixSumSrc.contains("uIndirectArgs[5u + frame.hiZParams.y]")
                        && prefixSumSrc.contains("hasPhase2Binned")
                        && prefixSumSrc.contains("uSetupCountBuf[3]"),
                "tile_prefix_sum.slang must gate Phase 2 dispatch on Phase 1 occluded counts and skip prefix scan on 0-resurrection frames");

        String quadSetupSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                StandardCharsets.UTF_8);
        assertTrue(quadSetupSrc.contains("addMicroQuadDiagWaveWithPhase2("),
                "quad_setup.slang must track Phase-2 micro-quad resurrection in uSetupCountBuf[3]");

        String quadSetupGeneralSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                StandardCharsets.UTF_8);
        assertTrue(quadSetupGeneralSrc.contains("addMicroQuadDiagWaveWithPhase2("),
                "quad_setup_general.slang must track Phase-2 micro-quad resurrection in uSetupCountBuf[3]");
    }
}
