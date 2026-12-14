package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.PyramidPageRecord;
import dev.voxelc.core.lod.QuadtreeTileNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link LongCoordSet} sentinel handling, rehashing, and clear semantics. */
final class LongCoordSetTest {

    @Test
    void handlesSentinelRehashAndClearWithoutCollisions() {
        LongCoordSet set = new LongCoordSet(16);
        assertFalse(set.contains(0L));
        assertFalse(set.contains(Long.MIN_VALUE));

        set.add(Long.MIN_VALUE);
        assertTrue(set.contains(Long.MIN_VALUE));
        for (int i = -100; i < 200; i++) {
            set.add(PyramidPageRecord.packRegionKey(i, -i * 3));
        }
        assertEquals(301, set.size());
        assertTrue(set.contains(Long.MIN_VALUE));
        for (int i = -100; i < 200; i++) {
            assertTrue(set.contains(PyramidPageRecord.packRegionKey(i, -i * 3)));
        }
        assertFalse(set.contains(PyramidPageRecord.packRegionKey(999, 999)));

        set.clear();
        assertEquals(0, set.size());
        assertFalse(set.contains(Long.MIN_VALUE));
        assertFalse(set.contains(PyramidPageRecord.packRegionKey(0, 0)));
    }

    @Test
    void longTileNodeMapHandlesMinKeyTombstoneRemovalsAndRehashWithoutBoxing() {
        LongTileNodeMap map = new LongTileNodeMap(16);
        assertEquals(0, map.size());
        assertEquals(null, map.get(Long.MIN_VALUE));

        QuadtreeTileNode minNode = new QuadtreeTileNode(0, 0, 4, 0, 0);
        map.put(Long.MIN_VALUE, minNode);
        assertEquals(1, map.size());
        assertEquals(minNode, map.get(Long.MIN_VALUE));

        for (int i = -60; i < 120; i++) {
            long k = PyramidPageRecord.packRegionKey(i, -i);
            map.put(k, new QuadtreeTileNode(i, -i, 4, i, -i));
        }
        assertEquals(181, map.size());
        assertEquals(minNode, map.get(Long.MIN_VALUE));

        // Remove half of entries via zero-alloc scan loop (including Long.MIN_VALUE slot)
        int removed = 0;
        for (int i = 0, n = map.slotCount(); i < n; i++) {
            QuadtreeTileNode node = map.valueAt(i);
            if (node != null && (node.pageX < 0 || node == minNode)) {
                map.removeAt(i);
                removed++;
            }
        }
        assertEquals(61, removed);
        assertEquals(120, map.size());
        assertEquals(null, map.get(Long.MIN_VALUE));
        for (int i = -60; i < 0; i++) {
            assertEquals(null, map.get(PyramidPageRecord.packRegionKey(i, -i)));
        }
        for (int i = 0; i < 120; i++) {
            QuadtreeTileNode found = map.get(PyramidPageRecord.packRegionKey(i, -i));
            assertTrue(found != null && found.pageX == i && found.pageZ == -i);
        }

        // Re-insert over tombstones to trigger tombstone-reclaiming rehash
        for (int i = 200; i < 400; i++) {
            map.put(PyramidPageRecord.packRegionKey(i, i), new QuadtreeTileNode(i, i, 4, i, i));
        }
        assertEquals(320, map.size());
        map.clear();
        assertEquals(0, map.size());
        assertEquals(null, map.get(PyramidPageRecord.packRegionKey(10, -10)));
    }
}
