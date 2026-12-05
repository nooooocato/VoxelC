package dev.voxelc.adapter.world;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.lod.Stream1QuadList;
import dev.voxelc.core.meshing.SectionSnapshot;
import java.util.List;
import java.util.Set;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red/Green TDD verification for Phase 3 Task 2 (FR-C4):
 * {@link SkyAndCloudExtractor} 4 fixes, {@link VanillaFluidQuadBridge} emissive detection fix,
 * {@link dev.voxelc.core.layout.Oct16NormalCodec} deduplication, and {@link Stream1QuadList}
 * lockstep unification across extraction, fluid extraction, merging, and packing.
 */
final class SkyFluidAndStream1UnificationTest {

    @Test
    void skyAndCloudExtractorUsesRealCloudAlphaNamedConstantPerStageLogsAndCache() {
        assertEquals(400L, SkyAndCloudExtractor.CLOUD_WRAP_TICKS);

        float customAlpha = 179.0f / 255.0f;
        SkyAndCloudExtractor.CapturedSkyCloudState state =
                new SkyAndCloudExtractor.CapturedSkyCloudState(
                        SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD, false,
                        0.0f, 0.0f, 0.0f, 0, "full_moon", 0.0f, 0.0f,
                        0.5f, 0.7f, 1.0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
                        2, 192.0f, 128.0f, 1.0f, 1.0f, 1.0f, customAlpha, 120L, 0.5f);
        RenderpearlCameraExtractor.CapturedCameraFrame cam = new RenderpearlCameraExtractor.CapturedCameraFrame(
                new Matrix4f().identity(), 0.0, 80.0, 0.0, 1280, 720,
                0.5f, 0.7f, 1.0f, 1.0f, 0f, 100f, 0f, 100f, 100f, 200f, 256f);

        SkyAndCloudUniformsLayout.SkyAndCloudUniforms uniforms =
                SkyAndCloudExtractor.buildUniforms(cam, state, SkyAndCloudExtractor.SkyTextureBindings.UNBOUND);
        assertEquals(customAlpha, uniforms.clouds().a(), 1e-6f,
                "cloudAlpha must come from cloudAlphaByte / 255f rather than hardcoded 0.8f");

        SkyAndCloudExtractor extractor = new SkyAndCloudExtractor();
        // Per-stage failure flags must trigger independently and reset on invalidateTextureSlots()
        assertTrue(extractor.markStageFailureLoggedForTest("celestials"));
        assertFalse(extractor.markStageFailureLoggedForTest("celestials"));
        assertTrue(extractor.markStageFailureLoggedForTest("end_sky"),
                "Logging failure in celestials must NOT suppress distinct end_sky stage log");
        assertTrue(extractor.markStageFailureLoggedForTest("clouds"));

        extractor.invalidateTextureSlots();
        assertTrue(extractor.markStageFailureLoggedForTest("celestials"),
                "Resource reload invalidateTextureSlots() must reset per-stage failure log flags");

        // Cross-frame cache invalidation contract
        assertNull(extractor.cachedTextureBindings());
    }

    @Test
    void waterAdjacentToTorchIsNotMisclassifiedAsEmissiveAndUsesStream1QuadList() {
        // Non-emissive fluid (water next to torch -> mcLightCoords has blockLight = 15, lightEmission = 0)
        int fullTorchLightCoords = (15 << 4) | (15 << 20);
        assertFalse(VanillaFluidQuadBridge.isFluidBlockEmissive(0),
                "Water next to torch (lightEmission=0) must NOT be treated as emissive");
        assertTrue(VanillaFluidQuadBridge.isFluidBlockEmissive(15),
                "Lava (lightEmission=15) MUST remain emissive");

        Stream1QuadList.Builder builder = Stream1QuadList.builder();
        FluidQuadExtractor.FluidFieldSource singleWaterCell = (fx, fy, fz) ->
                (fx == 0 && fy == 0 && fz == 0)
                        ? new FluidQuadExtractor.FluidCell(
                                FluidQuadExtractor.FluidKind.WATER, 1.0f, false, 0xCC3F76E4, 0f, 0f)
                        : FluidQuadExtractor.FluidCell.EMPTY;
        FluidQuadExtractor.extractCell(
                singleWaterCell, (fx, fy, fz, dir) -> dir == dev.voxelc.core.layout.QuadDirection.UP,
                0, 0, 0,
                0f, 0f, 1f, 1f,
                0f, 0f, 1f, 1f,
                MicroLodGsonLoader.shared().activeTable(),
                "minecraft:water", Set.of("#minecraft:water"),
                builder, 64);

        Stream1QuadList built = builder.build();
        assertEquals(1, built.size());
        assertEquals(built.quads().size(), built.sidecars().size());

        // Real VanillaFluidQuadBridge test: water (lightEmission=0) adjacent to a torch (blockLight=15)
        // must route to smooth LightGrid (NOT emissive) so FluidQuadGreedyMerger collapses adjacent faces.
        VanillaFluidQuadBridge bridge = new VanillaFluidQuadBridge();
        Stream1QuadList.Builder twoQuads = Stream1QuadList.builder();
        bridge.beginTestCapture(twoQuads, 64, 0);
        bridge.getBuilder(net.minecraft.client.renderer.chunk.ChunkSectionLayer.TRANSLUCENT);
        for (int x = 0; x < 2; x++) {
            bridge.addVertex(x, 0.875f, 0f, 0xCC3F76E4, 0f, 0f, 0, fullTorchLightCoords, 0f, 1f, 0f);
            bridge.addVertex(x, 0.875f, 1f, 0xCC3F76E4, 0f, 1f, 0, fullTorchLightCoords, 0f, 1f, 0f);
            bridge.addVertex(x + 1f, 0.875f, 1f, 0xCC3F76E4, 1f, 1f, 0, fullTorchLightCoords, 0f, 1f, 0f);
            bridge.addVertex(x + 1f, 0.875f, 0f, 0xCC3F76E4, 1f, 0f, 0, fullTorchLightCoords, 0f, 1f, 0f);
        }
        Stream1QuadList bridgeList = twoQuads.build();
        assertEquals(2, bridgeList.size());
        assertTrue(GeneralQuadLayout.useSmoothLightGrid(bridgeList.quad(0).packedMeta()),
                "Water next to torch (lightEmission=0) must keep smooth LightGrid enabled");
        assertEquals(0, bridgeList.quad(0).auxFlags());
        assertEquals(0, bridgeList.quad(0).bakedShadeOrAux());

        Stream1QuadList merged = FluidQuadGreedyMerger.merge(bridgeList);
        assertEquals(1, merged.size(),
                "Lockstep Stream1QuadList greedy merger must merge adjacent water quads even next to torch");
        assertEquals(1, merged.sidecars().size());
    }

    @Test
    void subchunkExtractorExposesImmutableLockstepStream1QuadList() {
        SubchunkExtractor.BlockClassification solid = new SubchunkExtractor.BlockClassification(
                true, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, false, false, 0xFFFFFFFF);
        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                return (x == 1 && y == 1 && z == 1) ? solid : SubchunkExtractor.BlockClassification.AIR;
            }
            @Override public int samplePackedLight(int x, int y, int z) { return 0xF0; }
            @Override public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                    int x, int y, int z, dev.voxelc.core.layout.QuadDirection dir) {
                return new SectionSnapshot.FaceMaterial(1, 0, false);
            }
            @Override public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                return List.of();
            }
            @Override public boolean shouldRenderFluidFace(int x, int y, int z, dev.voxelc.core.layout.QuadDirection dir) {
                return false;
            }
        };
        int[] palette = new int[256];
        java.util.Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.ExtractedSection ext = SubchunkExtractor.extract(source, palette);
        Stream1QuadList stream1 = ext.stream1();
        assertSame(Stream1QuadList.EMPTY, stream1);
        assertEquals(stream1.quads(), ext.stream1Quads());
        assertEquals(stream1.sidecars(), ext.stream1LodSidecars());
    }
}
