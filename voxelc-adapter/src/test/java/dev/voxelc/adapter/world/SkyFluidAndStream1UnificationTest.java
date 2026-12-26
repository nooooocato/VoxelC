package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionSnapshot;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

/**
 * Red/Green TDD verification for Phase 3 Task 2 (FR-C4): {@link SkyAndCloudExtractor} 4 fixes,
 * {@link VanillaFluidQuadBridge} emissive detection fix, {@link
 * dev.voxelc.schema.layout.Oct16NormalCodec} deduplication, and {@link Stream1QuadList} lockstep
 * unification across extraction, fluid extraction, merging, and packing.
 */
final class SkyFluidAndStream1UnificationTest {

    @Test
    void skyAndCloudExtractorUsesRealCloudAlphaNamedConstantPerStageLogsAndCache() {
        assertEquals(400L, SkyAndCloudExtractor.CLOUD_WRAP_TICKS);

        float customAlpha = 179.0f / 255.0f;
        SkyAndCloudExtractor.CapturedSkyCloudState state =
                new SkyAndCloudExtractor.CapturedSkyCloudState(
                        SkyAndCloudUniformsLayout.SKY_MODE_OVERWORLD,
                        false,
                        0.0f,
                        0.0f,
                        0.0f,
                        0,
                        "full_moon",
                        0.0f,
                        0.0f,
                        0.5f,
                        0.7f,
                        1.0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        0f,
                        2,
                        192.0f,
                        128.0f,
                        1.0f,
                        1.0f,
                        1.0f,
                        customAlpha,
                        120L,
                        0.5f);
        RenderpearlCameraExtractor.CapturedCameraFrame cam =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        new Matrix4f().identity(),
                        0.0,
                        80.0,
                        0.0,
                        1280,
                        720,
                        0.5f,
                        0.7f,
                        1.0f,
                        1.0f,
                        0f,
                        100f,
                        0f,
                        100f,
                        100f,
                        200f,
                        256f);

        SkyAndCloudUniformsLayout.SkyAndCloudUniforms uniforms =
                SkyAndCloudExtractor.buildUniforms(
                        cam, state, SkyAndCloudExtractor.SkyTextureBindings.UNBOUND);
        assertEquals(
                customAlpha,
                uniforms.clouds().a(),
                1e-6f,
                "cloudAlpha must come from cloudAlphaByte / 255f rather than hardcoded 0.8f");

        SkyAndCloudExtractor extractor = new SkyAndCloudExtractor();
        // Per-stage failure flags must trigger independently and reset on invalidateTextureSlots()
        assertTrue(extractor.markStageFailureLoggedForTest("celestials"));
        assertFalse(extractor.markStageFailureLoggedForTest("celestials"));
        assertTrue(
                extractor.markStageFailureLoggedForTest("end_sky"),
                "Logging failure in celestials must NOT suppress distinct end_sky stage log");
        assertTrue(extractor.markStageFailureLoggedForTest("clouds"));

        extractor.invalidateTextureSlots();
        assertTrue(
                extractor.markStageFailureLoggedForTest("celestials"),
                "Resource reload invalidateTextureSlots() must reset per-stage failure log flags");

        // Cross-frame cache invalidation contract
        assertNull(extractor.cachedTextureBindings());
    }

    @Test
    void waterAdjacentToTorchIsNotMisclassifiedAsEmissiveAndUsesStream1QuadList() {
        // Non-emissive fluid (water next to torch -> mcLightCoords has blockLight = 15,
        // lightEmission = 0)
        int fullTorchLightCoords = (15 << 4) | (15 << 20);
        assertFalse(
                VanillaFluidQuadBridge.isFluidBlockEmissive(0),
                "Water next to torch (lightEmission=0) must NOT be treated as emissive");
        assertTrue(
                VanillaFluidQuadBridge.isFluidBlockEmissive(15),
                "Lava (lightEmission=15) MUST remain emissive");

        Stream1QuadList.Builder builder = Stream1QuadList.builder();
        FluidQuadExtractor.FluidFieldSource singleWaterCell =
                (fx, fy, fz) ->
                        (fx == 0 && fy == 0 && fz == 0)
                                ? new FluidQuadExtractor.FluidCell(
                                        FluidQuadExtractor.FluidKind.WATER,
                                        1.0f,
                                        false,
                                        0xCC3F76E4,
                                        0f,
                                        0f)
                                : FluidQuadExtractor.FluidCell.EMPTY;
        FluidQuadExtractor.extractCell(
                singleWaterCell,
                (fx, fy, fz, dir) -> dir == QuadDirection.UP,
                0,
                0,
                0,
                0f,
                0f,
                1f,
                1f,
                0f,
                0f,
                1f,
                1f,
                Stream1LodConfig.DEFAULTS,
                "minecraft:water",
                Set.of("#minecraft:water"),
                builder,
                64);

        Stream1QuadList built = builder.build();
        assertEquals(1, built.size());

        // Real VanillaFluidQuadBridge test: water (lightEmission=0) adjacent to a torch
        // (blockLight=15)
        // must route to smooth LightGrid (NOT emissive) so FluidQuadGreedyMerger collapses adjacent
        // faces.
        VanillaFluidQuadBridge bridge = new VanillaFluidQuadBridge();
        Stream1QuadList.Builder twoQuads = Stream1QuadList.builder();
        bridge.beginTestCapture(twoQuads, 64, 0);
        bridge.getBuilder(ChunkSectionLayer.TRANSLUCENT);
        for (int x = 0; x < 2; x++) {
            bridge.addVertex(
                    x, 0.875f, 0f, 0xCC3F76E4, 0f, 0f, 0, fullTorchLightCoords, 0f, 1f, 0f);
            bridge.addVertex(
                    x, 0.875f, 1f, 0xCC3F76E4, 0f, 1f, 0, fullTorchLightCoords, 0f, 1f, 0f);
            bridge.addVertex(
                    x + 1f, 0.875f, 1f, 0xCC3F76E4, 1f, 1f, 0, fullTorchLightCoords, 0f, 1f, 0f);
            bridge.addVertex(
                    x + 1f, 0.875f, 0f, 0xCC3F76E4, 1f, 0f, 0, fullTorchLightCoords, 0f, 1f, 0f);
        }
        bridge.finishTestCapture();
        Stream1QuadList bridgeList = twoQuads.build();
        assertEquals(2, bridgeList.size());
        assertTrue(
                GeneralQuadLayout.useSmoothLightGrid(bridgeList.quad(0).packedMeta()),
                "Water next to torch (lightEmission=0) must keep smooth LightGrid enabled");
        assertEquals(0, bridgeList.quad(0).auxFlags());
        assertEquals(0, bridgeList.quad(0).bakedShadeOrAux());

        Stream1QuadList merged = FluidQuadGreedyMerger.merge(bridgeList);
        assertEquals(
                1,
                merged.size(),
                "Stream1QuadList greedy merger must merge adjacent water quads even next to torch");
    }

    @Test
    void subchunkExtractorExposesImmutableLockstepStream1QuadList() {
        SubchunkExtractor.BlockClassification solid = SubchunkExtractor.BlockClassification.SOLID;
        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        return (x == 1 && y == 1 && z == 1)
                                ? solid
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
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }
                };
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.ExtractedSection ext = SubchunkExtractor.extract(source, palette);
        Stream1QuadList stream1 = ext.stream1();
        assertSame(Stream1QuadList.EMPTY, stream1);
        assertEquals(stream1.quads(), ext.stream1Quads());
    }

    @Test
    void cloudEarlyOutComputesFrustumDisjointAndConservativeRevZBounds() {
        Matrix4f proj =
                RenderpearlCameraExtractor.ensureReversedZProjection(
                        new Matrix4f()
                                .perspective(
                                        (float) Math.toRadians(70.0),
                                        16.0f / 9.0f,
                                        0.05f,
                                        1000.0f));

        // 1. Below clouds (y=64, cloud=192) looking down (+80 deg pitch) -> frustum disjoint
        // (-1.0f)
        Matrix4f viewDown = new Matrix4f().rotateX((float) Math.toRadians(80.0));
        Matrix4f vpDown = new Matrix4f(proj).mul(viewDown);
        int bitsDown =
                SkyAndCloudExtractor.computeCloudEarlyOutRevZBits(
                        vpDown, new Matrix4f(vpDown).invert(), true, true, 192.0f, 64.0f, 4.0f);
        assertEquals(Float.floatToRawIntBits(-1.0f), bitsDown);

        // 2. Below clouds looking horizontally (pitch=0) -> 0 < bound, closer block > bound > far
        // mountain
        Matrix4f vpHoriz = new Matrix4f(proj);
        int bitsHoriz =
                SkyAndCloudExtractor.computeCloudEarlyOutRevZBits(
                        vpHoriz, new Matrix4f(vpHoriz).invert(), true, true, 192.0f, 64.0f, 4.0f);
        float boundHoriz = Float.intBitsToFloat(bitsHoriz);
        assertTrue(boundHoriz > 0.0f && boundHoriz < 1.0f);
        float nearBlockRevZ = projRevZ(vpHoriz, 0.0f, 0.0f, -5.0f);
        float farMountainRevZ = projRevZ(vpHoriz, 0.0f, 0.0f, -300.0f);
        assertTrue(
                nearBlockRevZ > boundHoriz,
                "5-block near surface must early-out against clouds at y+128");
        assertTrue(
                boundHoriz > farMountainRevZ,
                "300-block mountain behind cloud layer must NOT early-out");

        // 3. Above clouds (y=260, cloud=192, thick=4) looking up (-80 deg pitch) -> frustum
        // disjoint (-1.0f)
        Matrix4f viewUp = new Matrix4f().rotateX((float) Math.toRadians(-80.0));
        Matrix4f vpUp = new Matrix4f(proj).mul(viewUp);
        int bitsUp =
                SkyAndCloudExtractor.computeCloudEarlyOutRevZBits(
                        vpUp, new Matrix4f(vpUp).invert(), true, true, 192.0f, 260.0f, 4.0f);
        assertEquals(Float.floatToRawIntBits(-1.0f), bitsUp);

        // 4. Above clouds looking down -> 0 < bound, close block > bound > distant ground
        int bitsAboveDown =
                SkyAndCloudExtractor.computeCloudEarlyOutRevZBits(
                        vpDown, new Matrix4f(vpDown).invert(), true, true, 192.0f, 260.0f, 4.0f);
        float boundAboveDown = Float.intBitsToFloat(bitsAboveDown);
        assertTrue(boundAboveDown > 0.0f && boundAboveDown < 1.0f);
        Vector4f nearPt = new Vector4f(0.0f, -10.0f, 0.0f, 1.0f).mul(vpDown);
        Vector4f farPt = new Vector4f(0.0f, -150.0f, 0.0f, 1.0f).mul(vpDown);
        assertTrue((nearPt.z / nearPt.w) > boundAboveDown);
        assertTrue(boundAboveDown > (farPt.z / farPt.w));

        // 5. Camera inside cloud slab (y=193 in [192, 196]) -> 0 (indeterminate / march normally)
        int bitsInside =
                SkyAndCloudExtractor.computeCloudEarlyOutRevZBits(
                        vpHoriz, new Matrix4f(vpHoriz).invert(), true, true, 192.0f, 193.0f, 4.0f);
        assertEquals(0, bitsInside);

        // 6. Identity / non-Reversed-Z matrix -> 0
        assertEquals(
                0,
                SkyAndCloudExtractor.computeCloudEarlyOutRevZBits(
                        new Matrix4f().identity(),
                        new Matrix4f().identity(),
                        true,
                        true,
                        192.0f,
                        64.0f,
                        4.0f));
    }

    private static float projRevZ(Matrix4f vp, float x, float y, float z) {
        Vector4f p = new Vector4f(x, y, z, 1.0f).mul(vp);
        return p.z / p.w;
    }
}
