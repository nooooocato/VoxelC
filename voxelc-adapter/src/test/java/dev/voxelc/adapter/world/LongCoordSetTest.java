package dev.voxelc.adapter.world;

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
            set.add(VclodRegionDiskCache.packRegionKey(i, -i * 3));
        }
        assertEquals(301, set.size());
        assertTrue(set.contains(Long.MIN_VALUE));
        for (int i = -100; i < 200; i++) {
            assertTrue(set.contains(VclodRegionDiskCache.packRegionKey(i, -i * 3)));
        }
        assertFalse(set.contains(VclodRegionDiskCache.packRegionKey(999, 999)));

        set.clear();
        assertEquals(0, set.size());
        assertFalse(set.contains(Long.MIN_VALUE));
        assertFalse(set.contains(VclodRegionDiskCache.packRegionKey(0, 0)));
    }
}
