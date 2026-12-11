package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.LodGlobalTuning;
import dev.voxelc.core.lod.LodRuleCompiler;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration test across Adapter -> Core -> Shader Compiler for Track U2b FR-2:
 * full sidecar-free compute pipeline SPIR-V compilation + Stream 1 extraction &amp; survival sorting.
 */
@Tag("integration")
final class MicroLodEndToEndIntegrationTest {

    @Test
    void shaderCompilationAndSidecarFreeStream1ExtractionProduceValidSortedBounds() {
        CompiledLodTable table = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), List.of());

        CompiledPipelineBundle bundle = ShaderPipelineManager.compileAllShaders(
                SharedTestShaderCompiler::backend,
                System::nanoTime,
                HardwareSnapshot.UNKNOWN,
                true,
                BackendProfile.BASELINE_SSBO,
                table);
        try {
            assertTrue(bundle.isCompiled());
            for (ComputePassId pass : ComputePassId.values()) {
                byte[] spirv = bundle.computeSpirv().get(pass);
                assertNotNull(spirv, "Missing SPIR-V for pass " + pass);
                assertTrue(spirv.length >= 20, "Compiled SPIR-V unexpectedly tiny for pass " + pass);
            }
        } finally {
            bundle.closeUnusedPrebuilt();
        }

        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.BlockClassification cutoutPlant =
                SubchunkExtractor.BlockClassification.staticModel(1.0f, false, false);

        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                return (y == 4 && z == 4 && (x == 1 || x == 2 || x == 3))
                        ? cutoutPlant
                        : SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, QuadDirection dir) {
                return new SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                if (y != 4 || z != 4 || x < 1 || x > 3) {
                    return List.of();
                }
                float span = x == 1 ? 1.0f : (x == 2 ? 0.5f : 0.1f);
                return List.of(
                        new SubchunkExtractor.StaticModelQuad(
                                x, y, z, x + span, y, z, x, y + span, z,
                                GeneralQuadLayout.LAYER_CUTOUT, x == 1, null, 0xFFFFFFFF, 1,
                                0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0),
                        new SubchunkExtractor.StaticModelQuad(
                                x, y, z + 0.5f, x + span, y, z + 0.5f, x, y + span, z + 0.5f,
                                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                                0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xF0F0F0F0));
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }

            @Override
            public ModelPrototype modelPrototype(int x, int y, int z) {
                return switch (x) {
                    case 2 -> ModelPrototype.CROSS;
                    case 3 -> ModelPrototype.CROP_GRID;
                    default -> ModelPrototype.UNKNOWN;
                };
            }

            @Override
            public boolean isEmissiveProtect(int x, int y, int z) {
                return x == 1;
            }
        };

        SubchunkExtractor.ExtractedSection extracted = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> stream1 = extracted.stream1Quads();
        assertEquals(6, stream1.size());
        assertTrue(GeneralQuadLayout.isEmissiveProtect(stream1.get(0).packedMeta()),
                "Emissive-protected quads must sort into bucket 0");

        SectionMetaLayout.Stream1Bounds bounds = SectionMetaLayout.computeSortedBounds(stream1);
        assertTrue(bounds.valid(), "Stream 1 bounds must validate as monotonically sorted");
        int end0 = bounds.boundsLow() & 0xFFFF;
        int end1 = (bounds.boundsLow() >>> 16) & 0xFFFF;
        int end2 = bounds.boundsHigh() & 0xFFFF;
        int end3 = (bounds.boundsHigh() >>> 16) & 0xFFFF;
        assertEquals(2, end0);
        assertTrue(end1 >= end0 && end2 >= end1 && end3 >= end2 && end3 == stream1.size());
    }
}
