package dev.voxelc.core.vulkan.compute;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.PrimId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SectionSortOrderTest {

    @Test
    void sortsResidentSlotsFrontToBackWithTieBreakAndEmptySlotsLast() {
        SectionSortOrder sortOrder = new SectionSortOrder();
        // Slot 0: inactive
        // Slot 1: section (3, 0, 0) -> center (56, 8, 8)
        // Slot 2: section (1, 0, 0) -> center (24, 8, 8)
        // Slot 3: section (-1, 0, 0) -> center (-8, 8, 8) (same distance to cam (8,8,8) as Slot 2!)
        // Slot 4: section (0, 0, 0) -> center (8, 8, 8) (closest, dist 0)
        boolean[] active = {false, true, true, true, true};
        int[] sx = {0, 3, 1, -1, 0};
        int[] sy = {0, 0, 0, 0, 0};
        int[] sz = {0, 0, 0, 0, 0};

        SectionSortOrder.ResidentSectionSource source = arraySource(active, sx, sy, sz);
        List<Integer> uploadedSlots = new ArrayList<>();

        boolean ran =
                sortOrder.updateAndUpload(
                        77L,
                        8.0,
                        8.0,
                        8.0,
                        5,
                        source,
                        false,
                        (dstBuf, dstOff, chunk) -> {
                            assertEquals(77L, dstBuf);
                            assertEquals(0L, dstOff);
                            assertEquals(20, chunk.remaining());
                            for (int i = 0; i < 5; i++) {
                                uploadedSlots.add(chunk.getInt(i * 4));
                            }
                        });

        assertTrue(ran);
        assertArrayEquals(new int[] {4, 2, 3, 1, 0}, sortOrder.sortedSlotsSnapshot());
        assertEquals(List.of(4, 2, 3, 1, 0), uploadedSlots);
    }

    @Test
    void enforces16BlockHysteresisAnd256SlotGrowthThreshold() {
        SectionSortOrder sortOrder = new SectionSortOrder();
        int maxSlots = 600;
        boolean[] active = new boolean[maxSlots];
        int[] sx = new int[maxSlots];
        int[] sy = new int[maxSlots];
        int[] sz = new int[maxSlots];
        for (int i = 0; i < maxSlots; i++) {
            active[i] = true;
            sx[i] = i;
        }
        SectionSortOrder.ResidentSectionSource source = arraySource(active, sx, sy, sz);

        // Initial sort at (0, 0, 0) with 300 slots
        assertTrue(
                sortOrder.updateAndUpload(1L, 0.0, 0.0, 0.0, 300, source, false, (_, _, _) -> {}));

        // Move 15.9 blocks -> within 16-block hysteresis -> no re-sort
        assertFalse(
                sortOrder.updateAndUpload(1L, 15.9, 0.0, 0.0, 300, source, false, (_, _, _) -> {}));

        // Move 16.0 blocks -> triggers re-sort
        assertTrue(
                sortOrder.updateAndUpload(1L, 16.0, 0.0, 0.0, 300, source, false, (_, _, _) -> {}));

        // Shrink by 255 slots -> below 256 threshold -> no re-sort
        assertFalse(
                sortOrder.updateAndUpload(1L, 16.0, 0.0, 0.0, 45, source, false, (_, _, _) -> {}));

        // Shrink by 256 slots (from 300 to 44) -> triggers re-sort
        assertTrue(
                sortOrder.updateAndUpload(1L, 16.0, 0.0, 0.0, 44, source, false, (_, _, _) -> {}));
    }

    @Test
    void uploadsFull16384SlotsInFourIsolated16KiBMemoryStackChunksWithoutOverflow() {
        SectionSortOrder sortOrder = new SectionSortOrder();
        int fullCap = PrimId.MAX_RESIDENT_SECTIONS; // 16,384 slots = 64 KiB total
        SectionSortOrder.ResidentSectionSource source =
                new SectionSortOrder.ResidentSectionSource() {
                    @Override
                    public boolean isActive(int slot) {
                        return true;
                    }

                    @Override
                    public int sectionX(int slot) {
                        return fullCap - slot;
                    }

                    @Override
                    public int sectionY(int slot) {
                        return 0;
                    }

                    @Override
                    public int sectionZ(int slot) {
                        return 0;
                    }
                };

        List<Long> offsets = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();

        // Spec 5.3 regression: uploading 16,384 uint32s (64 KiB) in isolated 16 KiB MemoryStack
        // frames
        // must never overflow the 64 KiB LWJGL MemoryStack!
        boolean uploaded =
                sortOrder.updateAndUpload(
                        99L,
                        0.0,
                        0.0,
                        0.0,
                        fullCap,
                        source,
                        true,
                        (_, dstOff, chunk) -> {
                            offsets.add(dstOff);
                            sizes.add(chunk.remaining());
                        });

        assertTrue(uploaded);
        assertEquals(4, offsets.size());
        assertEquals(List.of(0L, 16384L, 32768L, 49152L), offsets);
        assertEquals(List.of(16384, 16384, 16384, 16384), sizes);
        // Slot 16383 has sectionX=1 (closest), slot 0 has sectionX=16384 (farthest)
        int[] sorted = sortOrder.sortedSlotsSnapshot();
        assertEquals(fullCap - 1, sorted[0]);
        assertEquals(0, sorted[fullCap - 1]);
    }

    @Test
    void rejectsActiveSlotBoundAboveClipmapSectionCeiling() {
        SectionSortOrder sortOrder = new SectionSortOrder();
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        sortOrder.needsResort(
                                0.0, 0.0, 0.0, PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS + 1, false));
    }

    @Test
    void uploadsCompactFilteredSlotsIn16KiBChunksAndHandlesZeroCount() {
        SectionSortOrder sortOrder = new SectionSortOrder();
        int count = 5000;
        int[] filtered = new int[count];
        for (int i = 0; i < count; i++) {
            filtered[i] = count - 1 - i;
        }

        List<Long> offsets = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        List<Integer> uploaded = new ArrayList<>();

        int uploadedCount =
                sortOrder.uploadFilteredSlots(
                        99L,
                        filtered,
                        count,
                        (dstBuf, dstOff, chunk) -> {
                            assertEquals(99L, dstBuf);
                            offsets.add(dstOff);
                            sizes.add(chunk.remaining());
                            for (int i = 0; i < chunk.remaining() / Integer.BYTES; i++) {
                                uploaded.add(chunk.getInt(i * Integer.BYTES));
                            }
                        });

        assertEquals(count, uploadedCount);
        assertEquals(count, sortOrder.sortedSlotCount());
        assertEquals(List.of(0L, 16_384L), offsets);
        assertEquals(List.of(4096 * 4, 904 * 4), sizes);
        assertEquals(count, uploaded.size());
        assertEquals(4999, uploaded.getFirst());
        assertEquals(0, uploaded.getLast());

        // Zero count should emit zero chunks and reset sortedSlotCount to 0.
        List<Long> zeroOffsets = new ArrayList<>();
        int zeroCount =
                sortOrder.uploadFilteredSlots(
                        99L, filtered, 0, (dstBuf, dstOff, chunk) -> zeroOffsets.add(dstOff));
        assertEquals(0, zeroCount);
        assertEquals(0, sortOrder.sortedSlotCount());
        assertTrue(zeroOffsets.isEmpty());
    }

    private static SectionSortOrder.ResidentSectionSource arraySource(
            boolean[] active, int[] sx, int[] sy, int[] sz) {
        return new SectionSortOrder.ResidentSectionSource() {
            @Override
            public boolean isActive(int slot) {
                return active[slot];
            }

            @Override
            public int sectionX(int slot) {
                return sx[slot];
            }

            @Override
            public int sectionY(int slot) {
                return sy[slot];
            }

            @Override
            public int sectionZ(int slot) {
                return sz[slot];
            }
        };
    }
}
