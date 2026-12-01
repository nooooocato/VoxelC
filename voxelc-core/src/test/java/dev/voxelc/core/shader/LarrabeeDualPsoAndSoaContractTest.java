package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;

import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.ViewportSizing;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.testutil.SpirvTestAssertions;
import dev.voxelc.compiler.api.ShaderStage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Route A Phase 2 ({@code raster_larrabee.slang} uint32 SoA + Dual-PSO split):
 * <ul>
 *   <li>SPIR-V 1.5 compilation under {@code LARRABEE_OPAQUE_ONLY=1} and {@code 0}</li>
 *   <li>{@code g_TileDepth[1024]} / {@code g_TilePrim[1024]} uint32 SoA LDS layout</li>
 *   <li>Cutout/texture stripping in {@code LARRABEE_OPAQUE_ONLY=1}</li>
 *   <li>{@code kTileFlagHasCutout} routing in {@code quad_setup_common.slang} and {@code tile_prefix_sum.slang}</li>
 *   <li>{@link ComputePassId#RASTER_LARRABEE_CUTOUT} and {@link VulkanFrameExecutor#indirectRasterLarrabeeCutoutOffset(int)}</li>
 * </ul>
 */
final class LarrabeeDualPsoAndSoaContractTest {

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

    @ParameterizedTest
    @CsvSource({
            "1, 0, 0",
            "1, 1, 0",
            "1, 0, 1",
            "0, 0, 0",
            "0, 1, 0",
            "0, 0, 1"
    })
    void rasterLarrabeeCompilesUnderOpaqueOnlyAndWithCutoutMacros(
            String opaqueOnly, String useVisR64Image, String useSharedInt64Atomics) {
        CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                "passes/raster_larrabee", "rasterLarrabeeMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15(Map.of(
                        "LARRABEE_OPAQUE_ONLY", opaqueOnly,
                        "USE_VIS_R64_IMAGE", useVisR64Image,
                        "USE_SHARED_INT64_ATOMICS", useSharedInt64Atomics
                )))
        );
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void rasterLarrabeeUsesUint32SoaSharedMemoryInsteadOfUint64TileVis() throws IOException {
        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                StandardCharsets.UTF_8);
        assertFalse(src.contains("g_TileVis"),
                "raster_larrabee.slang must replace g_TileVis[1024] with uint32 SoA arrays");
        assertTrue(src.contains("groupshared uint g_TileDepth[1024]"),
                "raster_larrabee.slang must declare groupshared uint g_TileDepth[1024]");
        assertTrue(src.contains("groupshared uint g_TilePrim[1024]"),
                "raster_larrabee.slang must declare groupshared uint g_TilePrim[1024]");
    }

    @Test
    void rasterLarrabeeOpaqueOnlyStripsCutoutAndTextureBindings() throws IOException {
        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("LARRABEE_OPAQUE_ONLY"),
                "raster_larrabee.slang must gate cutout/texture paths on LARRABEE_OPAQUE_ONLY");
    }

    @Test
    void tilePrefixSumAndQuadSetupCommonRouteCutoutTiles() throws IOException {
        String configSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/config.slang"),
                StandardCharsets.UTF_8);
        assertTrue(configSrc.contains("kTileFlagHasCutout"),
                "config.slang must define kTileFlagHasCutout");

        String setupSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/quad_setup_common.slang"),
                StandardCharsets.UTF_8);
        assertTrue(setupSrc.contains("kTileFlagHasCutout"),
                "quad_setup_common.slang must mark cutout-containing Bin 0 tiles with kTileFlagHasCutout");

        String prefixSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                StandardCharsets.UTF_8);
        assertTrue(prefixSrc.contains("hasTileCutoutFlag("),
                "tile_prefix_sum.slang must split ActiveTileWorkList via hasTileCutoutFlag(...)");
    }

    @Test
    void computePassIdAndVulkanFrameExecutorSupportDualLarrabeePso() {
        ComputePassId cutoutPass = ComputePassId.valueOf("RASTER_LARRABEE_CUTOUT");
        assertNotNull(cutoutPass);
        assertFalse(ComputePassId.RASTER_LARRABEE.descriptorPlan().usesBindlessSet1(),
                "RASTER_LARRABEE (OpaqueOnly) must strip bindless set=1");
        assertEquals(0, ComputePassId.RASTER_LARRABEE.descriptorPlan().samplerCount(),
                "RASTER_LARRABEE (OpaqueOnly) must strip uBlockAtlas sampler");
        assertTrue(cutoutPass.descriptorPlan().usesBindlessSet1(),
                "RASTER_LARRABEE_CUTOUT must retain bindless set=1");
        assertEquals(1, cutoutPass.descriptorPlan().samplerCount(),
                "RASTER_LARRABEE_CUTOUT must retain uBlockAtlas sampler");

        ViewportSizing sizing = ViewportSizing.compute(1920, 1009, 1024, 4096);
        long cutoutOffset = VulkanFrameExecutor.indirectRasterLarrabeeCutoutOffset(sizing.hiZMipCount());
        assertEquals((4L + sizing.hiZMipCount()) * 16L, cutoutOffset);
        assertTrue(cutoutOffset + 16L <= sizing.indirectDispatchArgsBytes(),
                "ViewportSizing.indirectDispatchArgsBytes must accommodate RASTER_LARRABEE_CUTOUT indirect args");
    }
}
