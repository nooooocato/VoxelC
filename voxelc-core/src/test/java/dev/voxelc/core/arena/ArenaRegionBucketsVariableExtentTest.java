package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.schema.layout.PackedNodeKey;
import org.junit.jupiter.api.Test;

/**
 * Red-phase L0 tests for Track {@code U1d}: variable-extent {@code 16 << nodeShift} bounds in
 * {@link ArenaRegionBuckets} and {@link SectionVisibilityTraverser#foldBoxExtentIntoPlanes}.
 */
final class ArenaRegionBucketsVariableExtentTest {

    @Test
    void regionBucketsTrackExactVariableExtentFrom16mTo256m() {
        ArenaRegionBuckets buckets = new ArenaRegionBuckets(16);
        for (int shift = 0; shift <= PackedNodeKey.MAX_NODE_SHIFT; shift++) {
            long nk = PackedNodeKey.pack(shift, 10 + shift, 0, 0); // unique (nx, nz) per shift
            int sx = PackedNodeKey.originSectionX(nk);
            int sy = PackedNodeKey.originSectionY(nk);
            int sz = PackedNodeKey.originSectionZ(nk);
            int slot = shift;
            buckets.addPrimarySlot(
                    slot, ArenaResidentTracker.packPosLod(sx, sy, sz, shift), nk, sx, sy, sz);

            ArenaRegionBuckets.RegionBucket b = buckets.bucketForSlot(slot);
            int expectedExtentSections = 1 << shift;
            assertTrue(
                    b.maxEndSy >= sy + expectedExtentSections,
                    "Bucket maxEndSy must cover full 16 << " + shift + "m node extent");
            assertTrue(
                    b.maxEndSx >= sx + expectedExtentSections,
                    "Bucket maxEndSx must cover full 16 << " + shift + "m node extent");
            assertTrue(b.maxNodeShift >= shift);
            assertEquals(
                    16 << shift,
                    b.nodeExtentMeters(0),
                    "Single-entry bucket must report exact 16 << nodeShift extent in meters");
        }
    }

    @Test
    void foldBoxExtentIntoPlanesHonorsVariableNodeShiftExtentsUpTo256m() {
        // Simple camera-relative box frustum: keep x in [-50, +50], y in [-50, +50], z in [0, 500].
        // Plane equation: nx*x + ny*y + nz*z + d >= 0
        float[] planes =
                new float[] {
                    1f, 0f, 0f, 50f, // x >= -50
                    -1f, 0f, 0f, 50f, // x <= +50
                    0f, 1f, 0f, 50f, // y >= -50
                    0f, -1f, 0f, 50f, // y <= +50
                    0f, 0f, 1f, 0f, // z >= 0
                    0f, 0f, -1f, 500f // z <= 500
                };

        float[] folded16 = new float[24];
        float[] folded256 = new float[24];
        SectionVisibilityTraverser.foldBoxExtentIntoPlanes(planes, folded16, 16 << 0);
        SectionVisibilityTraverser.foldBoxExtentIntoPlanes(planes, folded256, 16 << 4);

        // Node whose min-corner is at x = -200, y = 0, z = 100:
        // - As a 16m node (x in [-200, -184]): completely outside x >= -50 -> MUST cull!
        // - As a 256m node (x in [-200, +56]): spans across [-50, +50] -> MUST be kept!
        assertFalse(
                SectionVisibilityTraverser.intersectsFoldedBox(folded16, -200.0f, 0.0f, 100.0f),
                "16m node at x=-200..-184 must cull against x >= -50 plane");
        assertTrue(
                SectionVisibilityTraverser.intersectsFoldedBox(folded256, -200.0f, 0.0f, 100.0f),
                "256m node (nodeShift=4) at x=-200..+56 overlaps frustum and must NOT be culled");

        // Truly outside 256m node at x = -320 (spans [-320, -64] < -50): MUST cull!
        assertFalse(
                SectionVisibilityTraverser.intersectsFoldedBox(folded256, -320.0f, 0.0f, 100.0f),
                "256m node at x=-320..-64 is wholly outside x >= -50 and must cull");
    }
}
