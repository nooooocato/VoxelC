package dev.voxelc.core.lod;

import dev.voxelc.core.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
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
}
