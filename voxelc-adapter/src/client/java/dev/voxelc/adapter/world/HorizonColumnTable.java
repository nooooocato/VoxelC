package dev.voxelc.adapter.world;

import java.util.Arrays;

/**
 * Zero-boxing open-addressed primitive hash table tracking horizon &amp; live-handoff state per chunk column.
 */
final class HorizonColumnTable {

    private static final byte SLOT_EMPTY = 0;
    private static final byte SLOT_OCCUPIED = 1;
    private static final byte SLOT_TOMBSTONE = 2;

    static final byte FLAG_RESIDENT = 1;
    static final byte FLAG_LIVE_COMMITTED = 1 << 1;
    static final byte FLAG_LIVE_LOADED = 1 << 2;
    static final byte FLAG_NEEDS_MACRO_RECONCILE = 1 << 3;

    private long[] keys;
    private byte[] occupancy;
    byte[] flags;
    int[] inFlight;
    private long[] residentSectionMask;
    private int mask;
    private int size;
    private int usedSlots;
    private int residentCount;

    HorizonColumnTable(int initialCapacity) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
        allocate(cap);
    }

    private void allocate(int cap) {
        keys = new long[cap];
        occupancy = new byte[cap];
        flags = new byte[cap];
        inFlight = new int[cap];
        residentSectionMask = new long[cap];
        mask = cap - 1;
    }

    int residentCount() {
        return residentCount;
    }

    void clear() {
        Arrays.fill(occupancy, SLOT_EMPTY);
        size = 0;
        usedSlots = 0;
        residentCount = 0;
    }

    int findSlot(long colKey) {
        int idx = mix64(colKey) & mask;
        while (true) {
            byte occ = occupancy[idx];
            if (occ == SLOT_EMPTY) {
                return -1;
            }
            if (occ == SLOT_OCCUPIED && keys[idx] == colKey) {
                return idx;
            }
            idx = (idx + 1) & mask;
        }
    }

    private int findOrInsert(long colKey) {
        if ((usedSlots + 1) * 10 >= keys.length * 7) {
            rehash(size * 2 >= keys.length ? keys.length << 1 : keys.length);
        }
        int idx = mix64(colKey) & mask;
        int firstTombstone = -1;
        while (true) {
            byte occ = occupancy[idx];
            if (occ == SLOT_EMPTY) {
                int target = firstTombstone >= 0 ? firstTombstone : idx;
                if (occupancy[target] == SLOT_EMPTY) {
                    usedSlots++;
                }
                keys[target] = colKey;
                occupancy[target] = SLOT_OCCUPIED;
                flags[target] = 0;
                inFlight[target] = 0;
                residentSectionMask[target] = 0L;
                size++;
                return target;
            }
            if (occ == SLOT_TOMBSTONE) {
                if (firstTombstone < 0) {
                    firstTombstone = idx;
                }
            } else if (keys[idx] == colKey) {
                return idx;
            }
            idx = (idx + 1) & mask;
        }
    }

    private void rehash(int newCap) {
        long[] oldKeys = keys;
        byte[] oldOcc = occupancy;
        byte[] oldFlags = flags;
        int[] oldInFlight = inFlight;
        long[] oldMask = residentSectionMask;
        allocate(newCap);
        size = 0;
        usedSlots = 0;
        residentCount = 0;
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldOcc[i] != SLOT_OCCUPIED) {
                continue;
            }
            int idx = mix64(oldKeys[i]) & mask;
            while (occupancy[idx] == SLOT_OCCUPIED) {
                idx = (idx + 1) & mask;
            }
            keys[idx] = oldKeys[i];
            occupancy[idx] = SLOT_OCCUPIED;
            flags[idx] = oldFlags[i];
            inFlight[idx] = oldInFlight[i];
            residentSectionMask[idx] = oldMask[i];
            size++;
            usedSlots++;
            if ((oldFlags[i] & FLAG_RESIDENT) != 0) {
                residentCount++;
            }
        }
    }

    void markLiveLoaded(long colKey) {
        int slot = findOrInsert(colKey);
        flags[slot] = (byte) ((flags[slot] | FLAG_LIVE_LOADED) & ~FLAG_LIVE_COMMITTED);
    }

    void markLiveCommitted(long colKey) {
        int slot = findOrInsert(colKey);
        flags[slot] |= FLAG_LIVE_COMMITTED;
    }

    void onLiveLod0SectionCommitted(long colKey, long secBit) {
        int slot = findOrInsert(colKey);
        flags[slot] |= FLAG_LIVE_COMMITTED;
        residentSectionMask[slot] &= ~secBit;
        if (residentSectionMask[slot] == 0L) {
            if ((flags[slot] & FLAG_RESIDENT) != 0) {
                flags[slot] &= ~FLAG_RESIDENT;
                residentCount--;
            }
            inFlight[slot] = 0;
        }
    }

    void onLiveSectionEmpty(long colKey, long secBit) {
        int slot = findSlot(colKey);
        if (slot < 0) {
            return;
        }
        residentSectionMask[slot] &= ~secBit;
        if (residentSectionMask[slot] == 0L && (flags[slot] & FLAG_RESIDENT) != 0) {
            flags[slot] &= ~FLAG_RESIDENT;
            residentCount--;
            inFlight[slot] = 0;
        }
    }

    void setInFlight(long colKey, int count) {
        int slot = findOrInsert(colKey);
        inFlight[slot] = Math.max(0, count);
    }

    void setHorizonResidentMask(long colKey, long maskBits) {
        int slot = findOrInsert(colKey);
        if ((flags[slot] & FLAG_RESIDENT) == 0) {
            flags[slot] |= FLAG_RESIDENT;
            residentCount++;
        }
        residentSectionMask[slot] |= maskBits;
    }

    void markNeedsMacroReconcile(long colKey) {
        int slot = findOrInsert(colKey);
        flags[slot] |= FLAG_NEEDS_MACRO_RECONCILE;
    }

    void clearNeedsMacroReconcileAtSlot(int slot) {
        if (slot >= 0) {
            flags[slot] &= ~FLAG_NEEDS_MACRO_RECONCILE;
        }
    }

    void promoteHorizonSectionAtSlot(int slot, long secBit) {
        if ((flags[slot] & FLAG_RESIDENT) == 0) {
            flags[slot] |= FLAG_RESIDENT;
            residentCount++;
        }
        flags[slot] &= ~FLAG_NEEDS_MACRO_RECONCILE;
        residentSectionMask[slot] |= secBit;
    }

    void decrementInFlightAtSlot(int slot) {
        if (inFlight[slot] > 0) {
            inFlight[slot]--;
        }
    }

    void clearHorizonAtSlot(int slot) {
        if ((flags[slot] & FLAG_RESIDENT) != 0) {
            flags[slot] &= ~FLAG_RESIDENT;
            residentCount--;
        }
        flags[slot] &= ~FLAG_NEEDS_MACRO_RECONCILE;
        inFlight[slot] = 0;
        residentSectionMask[slot] = 0L;
    }

    boolean clearHorizonIfTracked(long colKey) {
        int slot = findSlot(colKey);
        if (slot < 0) {
            return false;
        }
        boolean tracked = (flags[slot] & FLAG_RESIDENT) != 0 || inFlight[slot] > 0;
        clearHorizonAtSlot(slot);
        if (flags[slot] == 0) {
            removeAtSlot(slot);
        }
        return tracked;
    }

    void clearLiveAndHorizon(long colKey) {
        int slot = findSlot(colKey);
        if (slot >= 0) {
            if ((flags[slot] & FLAG_RESIDENT) != 0) {
                residentCount--;
            }
            removeAtSlot(slot);
        }
    }

    void remove(long colKey) {
        int slot = findSlot(colKey);
        if (slot >= 0) {
            if ((flags[slot] & FLAG_RESIDENT) != 0) {
                residentCount--;
            }
            removeAtSlot(slot);
        }
    }

    private void removeAtSlot(int slot) {
        occupancy[slot] = SLOT_TOMBSTONE;
        flags[slot] = 0;
        inFlight[slot] = 0;
        residentSectionMask[slot] = 0L;
        size--;
    }

    int countEmptyResidentColumns(VclodHorizonStreamer.ResidentSectionPredicate residentPredicate, int minSecY, int maxSecY) {
        int holes = 0;
        for (int i = 0; i < keys.length; i++) {
            if (occupancy[i] != SLOT_OCCUPIED || (flags[i] & FLAG_RESIDENT) == 0) {
                continue;
            }
            long colKey = keys[i];
            int cx = (int) (colKey >> 32);
            int cz = (int) colKey;
            boolean anyResident = false;
            for (int sy = minSecY; sy <= maxSecY; sy++) {
                if (residentPredicate.isResident(cx, sy, cz)) {
                    anyResident = true;
                    break;
                }
            }
            if (!anyResident) {
                holes++;
            }
        }
        return holes;
    }

    void pruneOutsideChebyshev(int camCx, int camCz, int maxChebXz) {
        for (int i = 0; i < keys.length; i++) {
            if (occupancy[i] != SLOT_OCCUPIED) {
                continue;
            }
            long colKey = keys[i];
            int cx = (int) (colKey >> 32);
            int cz = (int) colKey;
            if (Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) > maxChebXz) {
                if ((flags[i] & FLAG_RESIDENT) != 0) {
                    residentCount--;
                }
                removeAtSlot(i);
            }
        }
    }

    private static int mix64(long z) {
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return (int) (z ^ (z >>> 33));
    }
}
