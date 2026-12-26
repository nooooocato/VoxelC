package dev.voxelc.core.visibility;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * L0 tests for Track {@code L-1b} Phase 1 FR-2: under-roof cave-BFS {@code L1} suppression inside
 * {@link SectionVisibilityTraverser}.
 */
final class UnderRoofL1SuppressionTest {

    private static float[] allPassFrustumPlanes() {
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 3] = 1_000_000.0f;
        }
        return planes;
    }

    private static int upload(
            VmaRegionArena arena,
            int sx,
            int sy,
            int sz,
            int nodeShift,
            int lodLevel,
            ResidencyTier tier,
            short visMask) {
        return arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new SectionKey(sx, sy, sz), 1L, _ -> true, _ -> 0)
                                .voxelQuads(ByteBuffer.allocate(0), 0)
                                .generalQuads(ByteBuffer.allocate(0), 0)
                                .nodeShift(nodeShift)
                                .lodLevel(lodLevel)
                                .fine1mCells(tier == ResidencyTier.L1_1M)
                                .residencyTier(tier)
                                .visibilityMask(visMask)
                                .build())
                .sectionSlot();
    }

    @Test
    void underRoofCameraSuppressesUnhiddenL1IntersectingBfsRadiusWhileKeepingFarL1Visible() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 128)) {
            // Solid rock roof at sy = 1 above camera at (0, 0, 0), triggering cameraUnderSolidRoof
            // == true.
            int roofL0 =
                    upload(
                            arena,
                            0,
                            1,
                            0,
                            0,
                            0,
                            ResidencyTier.L0_LIVE,
                            SectionVisibilityBuilder.NONE_VISIBLE);
            int camL0 =
                    upload(
                            arena,
                            0,
                            0,
                            0,
                            0,
                            0,
                            ResidencyTier.L0_LIVE,
                            SectionVisibilityBuilder.ALL_VISIBLE);
            int tunnelL0 =
                    upload(
                            arena,
                            0,
                            0,
                            -1,
                            0,
                            0,
                            ResidencyTier.L0_LIVE,
                            SectionVisibilityBuilder.ALL_VISIBLE);

            // Unhidden L1 slots whose horizontal bounds intersect bfsRadius = 5:
            int innerL1m =
                    upload(
                            arena,
                            0,
                            2,
                            -2,
                            0,
                            1,
                            ResidencyTier.L1_1M,
                            SectionVisibilityBuilder.ALL_VISIBLE);
            int boundaryL2m =
                    upload(
                            arena,
                            5,
                            2,
                            0,
                            0,
                            1,
                            ResidencyTier.L1_2M,
                            SectionVisibilityBuilder.ALL_VISIBLE);
            // Straddling nodeShift=1 (2x2 chunks) at aligned origin (-6, 2, 0) -> spans X in [-6 ..
            // -5]:
            // origin (-6) is outside bfsRadius=5, yet its far edge (-5) intersects bfsRadius=5 ->
            // MUST suppress!
            int straddlingL1 =
                    upload(
                            arena,
                            -6,
                            2,
                            0,
                            1,
                            1,
                            ResidencyTier.L1_2M,
                            SectionVisibilityBuilder.ALL_VISIBLE);

            // Unhidden L1 slots strictly outside bfsRadius = 5 (chebXz >= 6): MUST remain visible!
            int outerL2m =
                    upload(
                            arena,
                            6,
                            2,
                            0,
                            0,
                            1,
                            ResidencyTier.L1_2M,
                            SectionVisibilityBuilder.ALL_VISIBLE);
            // nodeShift=1 at aligned origin (-8, 2, 0) -> spans X in [-8 .. -7], nearest cheb = 7 >
            // 5!
            int outerStraddleL1 =
                    upload(
                            arena,
                            -8,
                            2,
                            0,
                            1,
                            1,
                            ResidencyTier.L1_2M,
                            SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[128];
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 5, 24),
                            out);

            assertTrue(indexOf(out, count, camL0) >= 0);
            assertTrue(indexOf(out, count, roofL0) >= 0);
            assertTrue(indexOf(out, count, tunnelL0) >= 0);

            assertEquals(
                    -1,
                    indexOf(out, count, innerL1m),
                    "Unhidden L1_1M inside under-roof bfsRadius must be suppressed");
            assertEquals(
                    -1,
                    indexOf(out, count, boundaryL2m),
                    "Unhidden L1_2M at cheb == bfsRadius must be suppressed under solid roof");
            assertEquals(
                    -1,
                    indexOf(out, count, straddlingL1),
                    "Unhidden L1 node whose horizontal bounds intersect bfsRadius must be suppressed under solid roof");

            assertTrue(
                    indexOf(out, count, outerL2m) >= 0,
                    "Unhidden L1 strictly beyond bfsRadius must remain visible");
            assertTrue(
                    indexOf(out, count, outerStraddleL1) >= 0,
                    "Unhidden nodeShift=1 L1 strictly beyond bfsRadius must remain visible");

            // Remove solid roof -> open sky: previously suppressed inner L1 slots MUST now emit!
            assertTrue(arena.evictSection(new SectionKey(0, 1, 0)));
            int openSkyCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 5, 24),
                            out);
            assertTrue(indexOf(out, openSkyCount, innerL1m) >= 0, "Open sky must emit L1_1M");
            assertTrue(indexOf(out, openSkyCount, boundaryL2m) >= 0, "Open sky must emit L1_2M");
            assertTrue(
                    indexOf(out, openSkyCount, straddlingL1) >= 0,
                    "Open sky must emit straddling L1");
        }
    }

    @Test
    void underRoofBfsRadiusIsClampedToMaxUnderRoofBfsRadiusForL1Suppression() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 128)) {
            upload(
                    arena,
                    0,
                    1,
                    0,
                    0,
                    0,
                    ResidencyTier.L0_LIVE,
                    SectionVisibilityBuilder.NONE_VISIBLE);
            upload(
                    arena,
                    0,
                    0,
                    0,
                    0,
                    0,
                    ResidencyTier.L0_LIVE,
                    SectionVisibilityBuilder.ALL_VISIBLE);

            // Request bfsMaxDistance=16 (> MAX_UNDER_ROOF_BFS_RADIUS=8): effective under-roof
            // bfsRadius is 8.
            int atRadius8 =
                    upload(
                            arena,
                            8,
                            2,
                            0,
                            0,
                            1,
                            ResidencyTier.L1_2M,
                            SectionVisibilityBuilder.ALL_VISIBLE);
            int atRadius9 =
                    upload(
                            arena,
                            9,
                            2,
                            0,
                            0,
                            1,
                            ResidencyTier.L1_2M,
                            SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[128];
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 16, 24),
                            out);

            assertEquals(
                    -1,
                    indexOf(out, count, atRadius8),
                    "L1 at cheb == MAX_UNDER_ROOF_BFS_RADIUS (8) must be suppressed under solid roof");
            assertTrue(
                    indexOf(out, count, atRadius9) >= 0,
                    "L1 at cheb == 9 (> MAX_UNDER_ROOF_BFS_RADIUS) must remain visible");
        }
    }

    private static int indexOf(int[] arr, int count, int target) {
        for (int i = 0; i < count; i++) {
            if (arr[i] == target) {
                return i;
            }
        }
        return -1;
    }
}
