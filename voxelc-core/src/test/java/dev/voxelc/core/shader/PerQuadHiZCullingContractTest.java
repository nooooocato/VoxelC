package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Contract tests for Phase 1 of {@code cull_scatter_tile_opt_20261130}:
 *
 * <ul>
 *   <li>{@code ViewportSizing} and {@code ViewportResources} expose {@code occludedQuads} ({@code
 *       262,144 × 4B})
 *   <li>{@code CLEAR}, {@code QUAD_SETUP}, and {@code TILE_PREFIX_SUM} declare {@code
 *       occludedQuads} bindings
 *   <li>{@code quad_setup.slang} performs per-quad Hi-Z culling with {@code uOccludedQuads} and
 *       overflow fallback
 *   <li>Phase 2 scatters resurrected Bin 1 translucent quads before {@code RASTER_TRANSLUCENT}
 * </ul>
 */
@Tag("contract")
final class PerQuadHiZCullingContractTest {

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
    void viewportSizingAndResourcesExposeOccludedQuadsBuffer() {
        ViewportSizing sizing = ViewportSizing.compute(1920, 1009, 2_097_152, 2_097_152);
        assertEquals(262_144L * 8L, sizing.occludedQuadsBytes());
        assertEquals(262_144L * 8L, EngineGraphResource.OCCLUDED_QUADS.computeByteSize(sizing));
        assertEquals(
                EngineGraphResource.StorageClass.VIEWPORT_BUFFER,
                EngineGraphResource.OCCLUDED_QUADS.storageClass());
        assertTrue(
                Arrays.stream(ViewportResourceSet.class.getMethods())
                        .anyMatch(m -> "buffer".equals(m.getName()) && m.getParameterCount() == 1),
                "ViewportResourceSet must expose generic buffer(EngineGraphResource) lookup for OCCLUDED_QUADS");
    }

    @Test
    void clearAndQuadSetupAndPrefixSumDeclareOccludedQuadsBindings() {
        assertEquals(7, ComputePassId.CLEAR.descriptorPlan().ssboCount());
        assertEquals(9, ComputePassId.QUAD_SETUP.descriptorPlan().ssboCount());
        assertEquals(1, ComputePassId.QUAD_SETUP.descriptorPlan().samplerCount());
        assertEquals(9, ComputePassId.QUAD_SETUP_GENERAL.descriptorPlan().ssboCount());
        assertEquals(1, ComputePassId.QUAD_SETUP_GENERAL.descriptorPlan().samplerCount());
        assertEquals(10, ComputePassId.TILE_PREFIX_SUM.descriptorPlan().ssboCount());
    }

    @Test
    void shadersCompileToSpirv15WithPerQuadHiZAndPhase2Bin1Scatter() throws IOException {
        CompiledArtifact clear =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/clear",
                                "clearMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(clear.bytecode());
        Set<String> expectedClear =
                Stream.concat(Stream.of("0:0"), IntStream.rangeClosed(0, 6).mapToObj(b -> "1:" + b))
                        .collect(Collectors.toUnmodifiableSet());
        assertEquals(
                expectedClear, SpirvTestAssertions.extractDescriptorBindings(clear.bytecode()));

        CompiledArtifact quadSetup =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(quadSetup.bytecode());
        Set<String> expectedQuadSetupBindings =
                Stream.concat(
                                Stream.of("0:0", "0:3", "0:5", "0:7", "0:8"),
                                IntStream.rangeClosed(0, 9).mapToObj(b -> "1:" + b))
                        .collect(Collectors.toUnmodifiableSet());
        assertEquals(
                expectedQuadSetupBindings,
                SpirvTestAssertions.extractDescriptorBindings(quadSetup.bytecode()));

        CompiledArtifact quadSetupGeneral =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup_general",
                                "quadSetupGeneralMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(quadSetupGeneral.bytecode());
        Set<String> expectedQuadSetupGeneralBindings =
                Stream.of(
                                Stream.of("0:0", "0:3", "0:6", "0:7", "0:8"),
                                IntStream.rangeClosed(0, 9).mapToObj(b -> "1:" + b))
                        .flatMap(s -> s)
                        .collect(Collectors.toUnmodifiableSet());
        assertEquals(
                expectedQuadSetupGeneralBindings,
                SpirvTestAssertions.extractDescriptorBindings(quadSetupGeneral.bytecode()));

        CompiledArtifact prefixSum =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/tile_prefix_sum",
                                "tilePrefixSumMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(prefixSum.bytecode());
        Set<String> expectedPrefixSum =
                Stream.concat(Stream.of("0:0"), IntStream.rangeClosed(0, 9).mapToObj(b -> "1:" + b))
                        .collect(Collectors.toUnmodifiableSet());
        assertEquals(
                expectedPrefixSum,
                SpirvTestAssertions.extractDescriptorBindings(prefixSum.bytecode()));

        String quadSetupSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadSetupSrc.contains("tryCullQuadByHiZ"),
                "quad_setup.slang must run per-quad Hi-Z culling via tryCullQuadByHiZ");
        assertTrue(
                quadSetupSrc.contains("uOccludedQuads"),
                "quad_setup.slang must append occluded quads to uOccludedQuads");

        String tileScatterSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_scatter.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                tileScatterSrc.contains("binLayer == 0u && quadIdx < uSetupCountBuf[1]"),
                "tile_scatter.slang must only skip Phase-1 Bin 0 quads in Phase 2 so Bin 1 translucent quads scatter");
    }

    @Test
    void frameExecutorDispatchesBothBinsInPhase2PrefixSum() throws IOException {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        VulkanFrameExecutor.executeWorldWithSink(
                executor,
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 0, true, false, false),
                        false,
                        target),
                sink);

        assertTrue(
                sink.executedPasses().contains("phase2_tile_prefix_sum"),
                "RenderGraphExecutor Phase 2 must execute phase2_tile_prefix_sum for Bin 0 + Bin 1");
        long expectedOffset =
                VulkanFrameExecutor.indirectPhase2PrefixSumOffset(
                        ViewportSizing.compute(1920, 1080, 4096, 4096).hiZMipCount());
        boolean hasIndirectPhase2PrefixSum =
                sink.commands().stream()
                        .anyMatch(c ->
                                "DISPATCH_INDIRECT".equals(c.type())
                                        && "phase2_tile_prefix_sum".equals(c.passId())
                                        && c.arg1() == expectedOffset);
        assertTrue(
                hasIndirectPhase2PrefixSum,
                "Phase 2 tile_prefix_sum must use vkCmdDispatchIndirect at indirectPhase2PrefixSumOffset(hiZMipCount)");

        String binderSrc =
                Files.readString(
                        Path.of(
                                "src/main/java/dev/voxelc/core/vulkan/runtime/VulkanFrameDescriptorBinder.java"),
                        StandardCharsets.UTF_8);
        assertTrue(
                binderSrc.contains("table.bufferHandle(ord)"),
                "VulkanFrameDescriptorBinder must resolve STORAGE_BUFFER bindings generically via FrameResourceTable");
        String fillerSrc =
                Files.readString(
                        Path.of(
                                "src/main/java/dev/voxelc/core/vulkan/runtime/FrameResourceTableFiller.java"),
                        StandardCharsets.UTF_8);
        assertTrue(
                fillerSrc.contains("case OCCLUDED_QUADS -> bindViewportBuffer(table, vr, res);"),
                "FrameResourceTableFiller must populate OCCLUDED_QUADS via generic bindViewportBuffer");

        String prefixSumSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                prefixSumSrc.contains("uIndirectArgs[5u + frame.hiZParams.y]")
                        && prefixSumSrc.contains("hasPhase2Binned")
                        && prefixSumSrc.contains("uSetupCountBuf[3]"),
                "tile_prefix_sum.slang must gate Phase 2 dispatch on Phase 1 occluded counts and skip prefix scan on 0-resurrection frames");

        String quadSetupSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadSetupSrc.contains("addMicroQuadDiagWaveWithPhase2("),
                "quad_setup.slang must track Phase-2 micro-quad resurrection in uSetupCountBuf[3]");

        String quadSetupGeneralSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadSetupGeneralSrc.contains("addMicroQuadDiagWaveWithPhase2("),
                "quad_setup_general.slang must track Phase-2 micro-quad resurrection in uSetupCountBuf[3]");
    }
}
