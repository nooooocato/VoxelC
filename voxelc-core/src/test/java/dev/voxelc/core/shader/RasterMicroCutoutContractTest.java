package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.rendergraph.DispatchRule;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.ProductionRenderGraphBuilder;
import dev.voxelc.core.rendergraph.RenderGraph;
import dev.voxelc.core.rendergraph.RenderPassSpec;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L1 contract tests for Track U2b FR-1: {@code RASTER_MICRO_CUTOUT} indirect split out of {@code
 * QUAD_SETUP_GENERAL}, zero Set-0 binding shifts, and RenderGraph Phase-1/2 wiring.
 */
@Tag("contract")
final class RasterMicroCutoutContractTest {

    @Test
    void rasterMicroCutoutPassExistsWithZeroSet0ShiftsAndCleanBindlessSplit() {
        ComputePassId microCutout = ComputePassId.valueOf("RASTER_MICRO_CUTOUT");
        assertEquals("passes/quad_setup_general.slang", microCutout.shaderPath());
        assertEquals("rasterMicroCutoutMain", microCutout.entryPoint());
        assertTrue(
                microCutout.descriptorPlan().usesBindless(),
                "RASTER_MICRO_CUTOUT must bind Set 2 bindless textures/arrays");
        assertFalse(
                ComputePassId.QUAD_SETUP_GENERAL.descriptorPlan().usesBindless(),
                "QUAD_SETUP_GENERAL must drop Set 2 bindless once cutout scatter moves to RASTER_MICRO_CUTOUT");

        // Zero Set-0 binding shifts: verify Set 0 catalog remains untouched [0..19].
        assertEquals(20, EngineGraphResource.SET0_BINDING_COUNT);
        assertEquals(EngineGraphResource.U_FRAME, EngineGraphResource.bySet0Binding(0));
        assertEquals(
                EngineGraphResource.CLIPMAP_VOLUME_3D_MAX, EngineGraphResource.bySet0Binding(19));

        // Verify ViewportSizing reserves setupCountBuf[0..5] (24B) & indirectArgs[0..8+mips].
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 4096, 4096);
        assertEquals(24L, sizing.setupCountBufBytes());
        assertEquals((9L + sizing.hiZMipCount()) * 16L, sizing.indirectDispatchArgsBytes());
    }

    @Test
    void productionRenderGraphSchedulesPhase1AndPhase2RasterMicroCutoutIndirect() {
        ComputePassId microCutout = ComputePassId.valueOf("RASTER_MICRO_CUTOUT");
        RenderGraph world = ProductionRenderGraphBuilder.buildWorldGraph(1920, 1080, false);
        RenderGraph.CompiledRenderGraph compiled = world.compile(1920, 1080);
        List<String> ids = compiled.livePasses().stream().map(RenderPassSpec::id).toList();

        int p1Prefix = ids.indexOf("phase1_tile_prefix_sum");
        int p1Micro = ids.indexOf("phase1_raster_micro_cutout");
        int p1Larrabee = ids.indexOf("phase1_raster_larrabee");
        assertTrue(
                p1Prefix >= 0 && p1Micro > p1Prefix && p1Micro < p1Larrabee,
                "phase1_raster_micro_cutout must execute after phase1_tile_prefix_sum and before Larrabee");

        int p2Prefix = ids.indexOf("phase2_tile_prefix_sum");
        int p2Micro = ids.indexOf("phase2_raster_micro_cutout");
        int p2Larrabee = ids.indexOf("phase2_raster_larrabee");
        assertTrue(
                p2Prefix >= 0 && p2Micro > p2Prefix && p2Micro < p2Larrabee,
                "phase2_raster_micro_cutout must execute after phase2_tile_prefix_sum and before Larrabee");

        RenderPassSpec p1Spec = compiled.livePasses().get(p1Micro);
        assertEquals(microCutout, p1Spec.computePassId());
        assertTrue(
                p1Spec.dispatchRule() instanceof DispatchRule.ViewportIndirect,
                "RASTER_MICRO_CUTOUT must use indirect ViewportIndirect dispatch");

        long mask = FramePassActivation.worldMask(DebugViewMode.SHADED, true, 0, true, true, false);
        assertTrue(FramePassActivation.isActive(mask, microCutout));
        long noGeneralMask =
                FramePassActivation.worldMask(DebugViewMode.SHADED, false, 0, true, true, false);
        assertFalse(FramePassActivation.isActive(noGeneralMask, microCutout));
    }

    @Test
    void quadSetupGeneralStripsCutoutScatterAndDelegatesToIndirectQueue() throws IOException {
        String slang =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        int setupEnd = slang.indexOf("void rasterMicroCutoutMain");
        assertTrue(setupEnd > 0, "quad_setup_general.slang must define rasterMicroCutoutMain");
        String setupSection = slang.substring(0, setupEnd);
        assertFalse(
                setupSection.contains("rasterizeMicroQuadCutoutHomography"),
                "QUAD_SETUP_GENERAL setup path must not inline rasterizeMicroQuadCutoutHomography");
        assertFalse(
                setupSection.contains("BindlessAlbedoSampler"),
                "QUAD_SETUP_GENERAL setup path must not reference BindlessAlbedoSampler");

        String setupCommon =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/quad_setup_common.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                setupCommon.contains("min(setupCountBuf[4], maxSetupQuads)")
                        && setupCommon.contains("setupIdx < (maxSetupQuads - microReserved)"),
                "quad_setup_common.slang must subtract setupCountBuf[4] so binned quads cannot clobber micro-cutout slots");
    }
}
