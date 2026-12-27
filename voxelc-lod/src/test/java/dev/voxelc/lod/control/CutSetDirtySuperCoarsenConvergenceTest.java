package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.harness.InMemoryHorizonArenaOracle;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Red-green TDD regression test for the {@code submergedSeafloor} teleport bug where one dirty
 * {@code DORMANT_HIDDEN} {@code L2} super-node slice ({@code sy=4..7}, {@code liveVq != cachedVq})
 * was skipped in Phase 3 while its clean sibling {@code ny} slice ({@code sy=0..3}) coarsened to
 * {@code L2} — creating a vertical mixed-LOD column ({@code mixedLodColumnCount=1}) and stranding
 * the {@code L1} child forever after Phase 4's COW refresh failed to re-trigger {@code
 * shouldRunFullCoarsenSweep} at a stationary camera.
 */
final class CutSetDirtySuperCoarsenConvergenceTest {

    @Test
    void dirtySuperSliceBlocksVerticalMixedLodAndResumesCoarsenAfterPhase4Refresh() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                2_000_000L, 200_000L, 16_384, 8_192, 16_384),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        DirtySliceDataSource ds = new DirtySliceDataSource();
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        // 1. Converge at origin (0.5, 118, 0.5) at RD=8, horizon=64c with 2 vertical L2 slices
        //    (sy=0..3 and sy=4..7) so column (sx=0..3, sz=24..27) refines to L1 children under
        //    both DORMANT_HIDDEN L2 parents.
        LodDesiredField.CameraFieldInput originCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 118.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 8, 64, false, 1.0f,
                        12.0f, 4, 0, 7, false);
        long frame = 1L;
        for (int i = 0; i < 80; i++, frame++) {
            controller.stepFrame(frame, originCam, l0Mask, ds);
        }

        long l2Bottom =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l2Top =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 4, 12), ResidencyTier.SUPER);
        PyramidResidencyCache cache = controller.cache();
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                cache.entry(l2Bottom).state,
                "Bottom L2 slice must start DORMANT_HIDDEN with refined L1 children");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                cache.entry(l2Top).state,
                "Top L2 slice must start DORMANT_HIDDEN with refined L1 children");

        // 2. Mark ONLY the top L2 slice (sy=4..7) dirty with an un-rolled fallback child while
        //    teleporting away to z=-180 so (0, *, 12) sits strictly in the L2 ring (between r1 and
        //    r2, so L3 stays DORMANT_HIDDEN and L2 is the coarsening parent).
        ds.dirtyKey = PackedNodeKey.fromSection(2, 0, 4, 12);
        ds.unrolledChild = true;
        ds.revision++;

        LodDesiredField.CameraFieldInput seafloorCam =
                new LodDesiredField.CameraFieldInput(
                        -95.0, 54.0, -180.0, -0.57, -0.57, -0.57, 70.0f, 70.0f, 720, 1.5f, 8, 64,
                        false, 1.0f, 12.0f, 4, 0, 7, false);

        // Step past the 32-frame sprintFlightHoldFrames window while l2Top is still un-rolled:
        // clean l2Bottom must NEVER coarsen ahead of blocked sibling l2Top (no mixed-LOD column).
        for (int i = 0; i < 40; i++, frame++) {
            controller.stepFrame(frame, seafloorCam, l0Mask, ds);
        }
        PyramidResidencyCache.NodeResidencyState bState = cache.entry(l2Bottom).state;
        PyramidResidencyCache.NodeResidencyState tState = cache.entry(l2Top).state;
        assertFalse(
                bState == PyramidResidencyCache.NodeResidencyState.ACTIVE
                        && tState == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                "Clean bottom L2 slice must never coarsen ahead of dirty sibling top L2 slice (vertical mixed-LOD column split)");

        // 3. Background rollup finishes at EXACT SAME stationary camera
        // (sprintFlightHoldFrames==0):
        //    coarsen sweep must wake up on dataRevision/super-refresh and coarsen BOTH slices!
        ds.unrolledChild = false;
        ds.overrideVoxelQuads.put(ds.dirtyKey, 96);
        ds.revision++;
        for (int i = 0; i < 10; i++, frame++) {
            controller.stepFrame(frame, seafloorCam, l0Mask, ds);
        }
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                cache.entry(l2Bottom).state,
                "Bottom L2 slice must converge to ACTIVE L2 after stationary refresh");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                cache.entry(l2Top).state,
                "Top L2 slice must wake coarsen and converge to ACTIVE L2 after Phase 4 refresh");
        long l1Child =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 4, 13), ResidencyTier.L1_2M);
        assertTrue(
                cache.entry(l1Child) == null
                        || cache.entry(l1Child).state
                                == PyramidResidencyCache.NodeResidencyState.RETIRING_QUARANTINE,
                "Stranded L1 child (0,4,13) past r1 must be retired once L2 top coarsens");
    }

    private static final class DirtySliceDataSource implements PyramidDataSource {
        long revision = 1L;
        long dirtyKey = Long.MIN_VALUE;
        boolean unrolledChild;
        final Map<Long, Integer> overrideVoxelQuads = new HashMap<>();

        @Override
        public boolean superNodeCoversFallbackColumn(
                long canonicalSuperKey, long canonicalCellKey) {
            return !(unrolledChild && canonicalSuperKey == dirtyKey);
        }

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            return hasNonEmptyTerrainInBounds(canonicalNodeKey);
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
            int ext = PackedNodeKey.extentSections(canonicalNodeKey);
            return sy + ext > 0 && sy <= 7;
        }

        @Override
        public boolean isSuperNodePageDirty(long canonicalNodeKey) {
            return canonicalNodeKey == dirtyKey;
        }

        @Override
        public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
            return overrideVoxelQuads.getOrDefault(canonicalNodeKey, 64);
        }

        @Override
        public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 0;
        }

        @Override
        public long dataRevision() {
            return revision;
        }

        @Override
        public int deltaXzU8(long canonicalNodeKey) {
            return 0;
        }

        @Override
        public int deltaYU8(long canonicalNodeKey) {
            return 0;
        }

        @Override
        public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
            return null;
        }

        @Override
        public long readableDataVersion() {
            return revision;
        }
    }
}
