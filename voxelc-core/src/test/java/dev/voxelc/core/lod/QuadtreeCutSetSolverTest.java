package dev.voxelc.core.lod;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 unit tests for pure-Java {@link PyramidPageRecord}, {@link QuadtreeTileNode}, and
 * {@link QuadtreeCutSetSolver} extracted from {@code RadialHorizonQuadtreeStreamer}.
 */
final class QuadtreeCutSetSolverTest {

    @Test
    void pyramidPageRecordTracksSequenceFencedDirtyQuadrantsAndEvictsCleanRamOnly() {
        PyramidPageRecord page = new PyramidPageRecord(1, -2, PyramidPageRecord.packRegionKey(1, -2));
        long sk = PackedNodeKey.packLod0(16, 4, -32);
        long ck = PackedNodeKey.columnKey(0, 16, -32);
        VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                sk, (byte) 1, (short) 0x7FFF, (byte) 0xF0, new int[]{1, 2}, new int[]{0xFFFFFFFF});

        int dirtyCount = page.putEntry(0, ck, new PyramidPageRecord.SectionLodKey(sk, (byte) 1), entry, 100L);
        assertEquals(1, dirtyCount);
        assertTrue(page.isAnyDirty());
        assertFalse(page.tryEvictCleanRam(), "Dirty page must never evict RAM entries");

        PyramidPageRecord.FlushSnapshot snap = page.captureDirtyFlushSnapshot(
                Comparator.comparingLong(VclodCodec.RegionEntry::sectionKey));
        assertEquals(1, snap.entries().size());
        assertEquals(0, page.commitFlush(snap, 1 << 1, 1L, 128L, true));
        assertFalse(page.isAnyDirty());
        assertTrue(page.hasPersistedLod(1));
        assertTrue(page.tryEvictCleanRam(), "Clean page must evict RAM while preserving persisted masks");
        assertTrue(page.hasPersistedLod(1));
    }

    @Test
    void cutSetSolverCollectsRefineCoarsenAndUrgentLod0OverlapCandidatesDeterministically() {
        QuadtreeTileNode root = new QuadtreeTileNode(1, 0, 4, 1, 0); // x=[256..512], z=[0..256]
        root.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;
        root.residentNodeKeys = new long[]{PackedNodeKey.pack(4, 1, 0, 0)};

        QuadtreeCutSetSolver.HorizonDiskState allPresent = new QuadtreeCutSetSolver.HorizonDiskState() {
            @Override public boolean hasPyramidPage(int lod, int px, int pz) { return true; }
            @Override public boolean hasLod1RegionData(int rx, int rz) { return true; }
            @Override public boolean hasDirtyRegionInPage(int px, int pz) { return false; }
            @Override public boolean isPageRollupPending(int px, int pz) { return false; }
            @Override public boolean isQuadrantRolledUpOnDisk(int tx8, int tz8) { return true; }
            @Override public boolean isRegionDirty(int rx, int rz) { return false; }
        };

        List<QuadtreeTileNode.TileCandidate> refineOut = new ArrayList<>();
        QuadtreeCutSetSolver.collectRefineCandidates(
                root, 32.0, 0.0, 128.0, 200.0, 240.0, 4,
                allPresent, false, null, (lvl, tx, tz) -> false, refineOut);
        assertEquals(1, refineOut.size(), "Root at dist=224m inside r3=240m must schedule refinement from LOD 4 -> 3");

        // Verify coarsen at level 3 (x=[256..384], z=[0..128]) with four LOD 2 RESIDENT_SUPER children outside R2=100m
        QuadtreeTileNode tile3 = new QuadtreeTileNode(1, 0, 3, 2, 0);
        tile3.subdivide(false);
        for (QuadtreeTileNode c : tile3.children) {
            c.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;
            c.residentNodeKeys = new long[]{PackedNodeKey.pack(2, c.tx, c.tz, 0)};
        }
        List<QuadtreeTileNode.TileCandidate> coarsenOut = new ArrayList<>();
        QuadtreeCutSetSolver.collectCoarsenCandidates(
                tile3, 0.0, 0.0, 64.0, 100.0, 200.0, 4,
                false, (_, _) -> false, allPresent, null, (lvl, tx, tz) -> false, coarsenOut);
        assertEquals(1, coarsenOut.size(), "Split tile outside R2+hyst must schedule coarsen");

        // Urgent LOD0 overlap collection
        List<QuadtreeTileNode.TileCandidate> urgentOut = new ArrayList<>();
        QuadtreeCutSetSolver.collectUrgentLod0OverlapCandidates(
                tile3, 0.0, 0.0, (lvl, tx, tz) -> tx == tile3.children[0].tx && tz == tile3.children[0].tz, urgentOut);
        assertEquals(1, urgentOut.size());
        assertTrue(urgentOut.getFirst().urgentLod0Overlap());
    }

    @Test
    void restricted2To1BalancePreventsDeltaLodGreaterThanOneAcrossRefineAndCoarsen() {
        // West page (0,0) refined along its east border down to RESIDENT_LOD1 (effective LOD 1 = 2m).
        QuadtreeTileNode west = new QuadtreeTileNode(0, 0, 4, 0, 0);
        west.subdivide(false);
        for (QuadtreeTileNode c : west.children) {
            c.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;
        }
        // Make east-half level-3 child (tx=1, tz=0) split into level-2 RESIDENT_LOD1 leaves
        west.children[1].subdivide(false);
        for (QuadtreeTileNode c2 : west.children[1].children) {
            c2.state = QuadtreeTileNode.TileState.RESIDENT_LOD1;
        }
        // East page (1,0) starts unsplit at level=4 (16m) -> 4 - 1 = 3 > 1!
        QuadtreeTileNode east = new QuadtreeTileNode(1, 0, 4, 1, 0);
        east.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;

        Map<Long, QuadtreeTileNode> roots = Map.of(
                PyramidPageRecord.packRegionKey(0, 0), west,
                PyramidPageRecord.packRegionKey(1, 0), east);
        QuadtreeCutSetSolver.RootTileLookup lookup =
                (px, pz) -> roots.get(PyramidPageRecord.packRegionKey(px, pz));
        QuadtreeCutSetSolver.HorizonDiskState allPresent = new QuadtreeCutSetSolver.HorizonDiskState() {
            @Override public boolean hasPyramidPage(int lod, int px, int pz) { return true; }
            @Override public boolean hasLod1RegionData(int rx, int rz) { return true; }
            @Override public boolean hasDirtyRegionInPage(int px, int pz) { return false; }
            @Override public boolean isPageRollupPending(int px, int pz) { return false; }
            @Override public boolean isQuadrantRolledUpOnDisk(int tx8, int tz8) { return true; }
            @Override public boolean isRegionDirty(int rx, int rz) { return false; }
        };

        assertFalse(QuadtreeCutSetSolver.isRestricted2To1Balanced(lookup, roots.values()),
                "LOD 1 next to unsplit LOD 4 neighbor violates 2:1 balance (delta=3)");

        // Distant ring radii would leave east at LOD 4, yet 2:1 balance must force east (4->3) to split!
        List<QuadtreeTileNode.TileCandidate> refine1 = new ArrayList<>();
        QuadtreeCutSetSolver.collectRefineCandidates(
                east, 0.0, 0.0, 32.0, 64.0, 128.0, 4,
                allPresent, false, null, (l, x, z) -> false, lookup, refine1);
        assertEquals(1, refine1.size(), "2:1 balance must pull down LOD 4 neighbor touching LOD 1");
        east.subdivide(false);
        for (QuadtreeTileNode c : east.children) {
            c.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;
        }
        assertFalse(QuadtreeCutSetSolver.isRestricted2To1Balanced(lookup, roots.values()),
                "West-border level=3 child (tx=2,tz=0) touching LOD 1 still violates 2:1 (3 - 1 = 2)");

        List<QuadtreeTileNode.TileCandidate> refine2 = new ArrayList<>();
        for (QuadtreeTileNode r : roots.values()) {
            QuadtreeCutSetSolver.collectRefineCandidates(
                    r, 0.0, 0.0, 32.0, 64.0, 128.0, 4,
                    allPresent, false, null, (l, x, z) -> false, lookup, refine2);
        }
        QuadtreeTileNode eastBorderNode = east.children[0];
        assertTrue(refine2.stream().anyMatch(c -> c.tile() == eastBorderNode),
                "West-border level=3 child touching LOD 1 must schedule 3->2 split");
        for (QuadtreeTileNode.TileCandidate cand : refine2) {
            cand.tile().subdivide(false);
            for (QuadtreeTileNode c2 : cand.tile().children) {
                c2.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;
            }
        }
        assertTrue(QuadtreeCutSetSolver.isRestricted2To1Balanced(lookup, roots.values()),
                "After cascading 4->3->2 along border, tree must satisfy strict 2:1 balance");

        // Coarsen must refuse to merge that level-3 node back to LOD 3 while west border remains LOD 1.
        List<QuadtreeTileNode.TileCandidate> coarsenBlocked = new ArrayList<>();
        QuadtreeCutSetSolver.collectCoarsenCandidates(
                eastBorderNode, 0.0, 0.0, 32.0, 64.0, 128.0, 4,
                false, (_, _) -> false, allPresent, null, (l, x, z) -> false, lookup, coarsenBlocked);
        assertEquals(0, coarsenBlocked.size(),
                "Coarsen must be blocked when merging 2->3 would expose 3-to-1 (delta=2) violation");
    }

    @Test
    void dirtyOrRollupPendingResidentLod1CountsTowardOverdueCoarsenSettleNotNearPendingHoles() {
        QuadtreeTileNode tile = new QuadtreeTileNode(0, 0, 2, 2, 0);
        tile.state = QuadtreeTileNode.TileState.RESIDENT_LOD1;
        QuadtreeCutSetSolver.HorizonDiskState dirtyOnly = new QuadtreeCutSetSolver.HorizonDiskState() {
            @Override public boolean hasPyramidPage(int level, int px, int pz) { return true; }
            @Override public boolean hasLod1RegionData(int rx, int rz) { return true; }
            @Override public boolean isQuadrantRolledUpOnDisk(int rx, int rz) { return false; }
            @Override public boolean isPageRollupPending(int px, int pz) { return true; }
            @Override public boolean hasDirtyRegionInPage(int px, int pz) { return true; }
            @Override public boolean isRegionDirty(int rx, int rz) { return true; }
        };
        assertEquals(0, QuadtreeCutSetSolver.countPendingNearSubtree(
                tile, 0.0, 0.0, 64.0 * 64.0, 4, dirtyOnly, (_, _, _) -> false));
        assertEquals(1, QuadtreeCutSetSolver.countOverdueLod1Subtree(
                tile, 0.0, 0.0, 64.0, 4, false, (_, _) -> false, dirtyOnly, null, (_, _, _) -> false));
    }
}
