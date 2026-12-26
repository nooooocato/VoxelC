package dev.voxelc.core.visibility;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link RenderDebugFilter} orthogonal 5-bit LOD mask, {@code LOD 1 fine1m / 2m}
 * sub-filtering, Stream 0/1 pass flags, {@code diffCompare} mapping, and {@link
 * SectionVisibilityTraverser} traversal enforcement.
 */
class RenderDebugFilterTest {

    private static float[] allPassFrustumPlanes() {
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 3] = 1_000_000.0f;
        }
        return planes;
    }

    private static int uploadSection(
            VmaRegionArena arena,
            int sx,
            int sy,
            int sz,
            int lodLevel,
            int nodeShift,
            boolean fine1m) {
        return arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new SectionKey(sx, sy, sz), 1L, _ -> true, _ -> 0)
                                .voxelQuads(ByteBuffer.allocate(0), 0)
                                .generalQuads(ByteBuffer.allocate(0), 0)
                                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                .lodLevel(lodLevel)
                                .nodeShift(nodeShift)
                                .fine1mCells(fine1m)
                                .build())
                .sectionSlot();
    }

    private static int indexOf(int[] arr, int count, int target) {
        for (int i = 0; i < count; i++) {
            if (arr[i] == target) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void filterValuePredicatesAndDiffCompareMapping() {
        assertTrue(RenderDebugFilter.ALL.isAll());
        assertEquals(0x1F, RenderDebugFilter.ALL.lodMask5());
        assertTrue(RenderDebugFilter.ALL.allowLod1Fine1m());
        assertTrue(RenderDebugFilter.ALL.allowLod1Coarse2m());
        assertTrue(RenderDebugFilter.ALL.allowStream0Voxel());
        assertTrue(RenderDebugFilter.ALL.allowStream1General());

        assertEquals(RenderDebugFilter.ONLY_LOD0, RenderDebugFilter.forDiffCompare(true));
        assertEquals(RenderDebugFilter.ALL, RenderDebugFilter.forDiffCompare(false));
        assertEquals(0x01, RenderDebugFilter.ONLY_LOD0.lodMask5());
        assertFalse(RenderDebugFilter.ONLY_LOD0.isAll());

        RenderDebugFilter pair01 = RenderDebugFilter.pairwiseLod(0, 1);
        assertEquals(0b00011, pair01.lodMask5());
        assertTrue(pair01.allowsSection(0, false));
        assertTrue(pair01.allowsSection(1, true));
        assertTrue(pair01.allowsSection(1, false));
        assertFalse(pair01.allowsSection(2, false));

        RenderDebugFilter fineOnly = RenderDebugFilter.onlyLod(1).withLod1SubFilters(true, false);
        assertTrue(fineOnly.allowsSection(1, true));
        assertFalse(fineOnly.allowsSection(1, false));
        assertFalse(fineOnly.allowsSection(0, false));

        RenderDebugFilter coarseOnly = RenderDebugFilter.onlyLod(1).withLod1SubFilters(false, true);
        assertFalse(coarseOnly.allowsSection(1, true));
        assertTrue(coarseOnly.allowsSection(1, false));
    }

    @Test
    void traverserFiltersSinglePairwiseAndLod1SubModesAcrossAllCascades() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 128)) {
            int s0 = uploadSection(arena, 0, 0, -2, 0, 0, false);
            int s1Fine = uploadSection(arena, 0, 0, -20, 1, 0, true);
            int s1Coarse = uploadSection(arena, 2, 0, -20, 1, 0, false);
            int s2 = uploadSection(arena, 0, 0, -32, 2, 1, false);
            int s3 = uploadSection(arena, 0, 0, -48, 3, 2, false);
            int s4 = uploadSection(arena, 0, 0, -64, 4, 4, false);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[128];
            float[] planes = allPassFrustumPlanes();

            // 1. ALL emits every LOD 0..4
            int allCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0,
                                    8.0,
                                    8.0,
                                    planes,
                                    12,
                                    128,
                                    false,
                                    RenderDebugFilter.ALL,
                                    0.0f),
                            out);
            assertTrue(indexOf(out, allCount, s0) >= 0);
            assertTrue(indexOf(out, allCount, s1Fine) >= 0);
            assertTrue(indexOf(out, allCount, s1Coarse) >= 0);
            assertTrue(indexOf(out, allCount, s2) >= 0);
            assertTrue(indexOf(out, allCount, s3) >= 0);
            assertTrue(indexOf(out, allCount, s4) >= 0);

            // 2. Pairwise L1 | L2 emits only L1 (both fine1m and 2m) and L2
            int pair12Count =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0,
                                    8.0,
                                    8.0,
                                    planes,
                                    12,
                                    128,
                                    false,
                                    RenderDebugFilter.pairwiseLod(1, 2),
                                    0.0f),
                            out);
            assertEquals(-1, indexOf(out, pair12Count, s0));
            assertTrue(indexOf(out, pair12Count, s1Fine) >= 0);
            assertTrue(indexOf(out, pair12Count, s1Coarse) >= 0);
            assertTrue(indexOf(out, pair12Count, s2) >= 0);
            assertEquals(-1, indexOf(out, pair12Count, s3));
            assertEquals(-1, indexOf(out, pair12Count, s4));

            // 3. L1-fine1m only (excludes L1-2m)
            RenderDebugFilter fineOnly =
                    RenderDebugFilter.onlyLod(1).withLod1SubFilters(true, false);
            int fineCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, planes, 12, 128, false, fineOnly, 0.0f),
                            out);
            assertEquals(1, fineCount);
            assertEquals(s1Fine, out[0]);

            // 4. L1-2m only (excludes L1-fine1m)
            RenderDebugFilter coarseOnly =
                    RenderDebugFilter.onlyLod(1).withLod1SubFilters(false, true);
            int coarseCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, planes, 12, 128, false, coarseOnly, 0.0f),
                            out);
            assertEquals(1, coarseCount);
            assertEquals(s1Coarse, out[0]);

            // 5. Pairwise L0 | L4
            int pair04Count =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0,
                                    8.0,
                                    8.0,
                                    planes,
                                    12,
                                    128,
                                    false,
                                    RenderDebugFilter.pairwiseLod(0, 4),
                                    0.0f),
                            out);
            assertEquals(2, pair04Count);
            assertTrue(indexOf(out, pair04Count, s0) >= 0);
            assertTrue(indexOf(out, pair04Count, s4) >= 0);
        }
    }
}
