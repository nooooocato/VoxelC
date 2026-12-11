package dev.voxelc.core.streaming;

import java.util.Arrays;

/**
 * Package-private primitive open-addressed column horizon state table owned by
 * {@link WorldSectionResidencyTable} (retires {@code HorizonColumnTable} in {@code voxelc-adapter}).
 */
final class ColumnHorizonIndex {

    static final int FLAG_LIVE_LOADED = 1;
    static final int FLAG_LIVE_COMMITTED = 1 << 1;
    static final int FLAG_RESIDENT = 1 << 2;
    static final int FLAG_NEEDS_MACRO_RECONCILE = 1 << 3;

    private static final byte EMPTY = 0;
    private static final byte OCCUPIED = 1;
    private static final byte TOMBSTONE = 2;

    long[] keys;
    byte[] occ;
    byte[] flags;
    byte[] residentLod;
    byte[] reconciledTargetLod;
    long[] inFlightMask;
    long[] residentMask;
    int mask;
    int size;
    int usedSlots;
    int residentCount;

    ColumnHorizonIndex(int initialCapacity) {
        int cap = Integer.highestOneBit(Math.max(16, initialCapacity) - 1) << 1;
        allocate(cap);
    }

    private void allocate(int cap) {
        this.keys = new long[cap];
        this.occ = new byte[cap];
        this.flags = new byte[cap];
        this.residentLod = new byte[cap];
        this.reconciledTargetLod = new byte[cap];
        this.inFlightMask = new long[cap];
        this.residentMask = new long[cap];
        this.mask = cap - 1;
        this.size = 0;
        this.usedSlots = 0;
        this.residentCount = 0;
    }

    void clear() {
        Arrays.fill(occ, EMPTY);
        Arrays.fill(keys, 0L);
        Arrays.fill(flags, (byte) 0);
        Arrays.fill(residentLod, (byte) 0);
        Arrays.fill(reconciledTargetLod, (byte) 0);
        Arrays.fill(inFlightMask, 0L);
        Arrays.fill(residentMask, 0L);
        size = 0;
        usedSlots = 0;
        residentCount = 0;
    }

    int findSlot(long colKey) {
        int slot = WorldSectionResidencyTable.mixHash(colKey) & mask;
        while (true) {
            byte o = occ[slot];
            if (o == EMPTY) {
                return -1;
            }
            if (o == OCCUPIED && keys[slot] == colKey) {
                return slot;
            }
            slot = (slot + 1) & mask;
        }
    }

    int findOrInsert(long colKey) {
        if ((usedSlots + 1) * 10 >= keys.length * 7) {
            rehash(size * 2 >= keys.length ? keys.length * 2 : keys.length);
        }
        int slot = WorldSectionResidencyTable.mixHash(colKey) & mask;
        int tombstone = -1;
        while (true) {
            byte o = occ[slot];
            if (o == OCCUPIED && keys[slot] == colKey) {
                return slot;
            }
            if (o == TOMBSTONE && tombstone < 0) {
                tombstone = slot;
            } else if (o == EMPTY) {
                int target = tombstone >= 0 ? tombstone : slot;
                if (tombstone < 0) {
                    usedSlots++;
                }
                occ[target] = OCCUPIED;
                keys[target] = colKey;
                flags[target] = 0;
                residentLod[target] = 0;
                reconciledTargetLod[target] = 0;
                inFlightMask[target] = 0L;
                residentMask[target] = 0L;
                size++;
                return target;
            }
            slot = (slot + 1) & mask;
        }
    }

    void markLiveLoaded(long colKey) {
        int slot = findOrInsert(colKey);
        flags[slot] = (byte) ((flags[slot] & 0xFF) | FLAG_LIVE_LOADED);
    }

    void markLiveCommitted(long colKey) {
        int slot = findOrInsert(colKey);
        if ((flags[slot] & FLAG_RESIDENT) != 0) {
            residentCount--;
        }
        flags[slot] = (byte) (((flags[slot] & 0xFF) | FLAG_LIVE_LOADED | FLAG_LIVE_COMMITTED) & ~FLAG_RESIDENT);
        residentLod[slot] = 0;
        reconciledTargetLod[slot] = 0;
        residentMask[slot] = 0L;
    }

    void onLiveLod0SectionCommitted(long colKey, long sectionBit) {
        int slot = findOrInsert(colKey);
        flags[slot] = (byte) ((flags[slot] & 0xFF) | FLAG_LIVE_LOADED | FLAG_LIVE_COMMITTED);
        inFlightMask[slot] &= ~sectionBit;
        if ((flags[slot] & FLAG_RESIDENT) != 0) {
            long updated = residentMask[slot] & ~sectionBit;
            residentMask[slot] = updated;
            if (updated == 0L) {
                flags[slot] = (byte) ((flags[slot] & 0xFF) & ~FLAG_RESIDENT);
                residentLod[slot] = 0;
                reconciledTargetLod[slot] = 0;
                residentCount--;
            }
        }
    }

    void onLiveSectionEmpty(long colKey, long sectionBit) {
        int slot = findSlot(colKey);
        if (slot < 0) {
            return;
        }
        inFlightMask[slot] &= ~sectionBit;
        if ((flags[slot] & FLAG_RESIDENT) != 0) {
            long updated = residentMask[slot] & ~sectionBit;
            residentMask[slot] = updated;
            if (updated == 0L) {
                flags[slot] = (byte) ((flags[slot] & 0xFF) & ~FLAG_RESIDENT);
                residentLod[slot] = 0;
                reconciledTargetLod[slot] = 0;
                residentCount--;
            }
        }
    }

    void addInFlightMask(long colKey, long mask64) {
        addInFlightMask(colKey, mask64, (byte) 0);
    }

    void addInFlightMask(long colKey, long mask64, byte targetLod) {
        if (mask64 == 0L) {
            return;
        }
        int slot = findOrInsert(colKey);
        inFlightMask[slot] |= mask64;
        if (targetLod > 0) {
            reconciledTargetLod[slot] = targetLod;
        }
    }

    void setHorizonResidentMask(long colKey, long mask64) {
        setHorizonResidentMask(colKey, mask64, (byte) 0, (byte) 0);
    }

    void setHorizonResidentMask(long colKey, long mask64, byte actualLod, byte targetLod) {
        int slot = findOrInsert(colKey);
        boolean wasResident = (flags[slot] & FLAG_RESIDENT) != 0;
        flags[slot] = (byte) (((flags[slot] & 0xFF) | FLAG_RESIDENT)
                & ~(FLAG_LIVE_LOADED | FLAG_LIVE_COMMITTED));
        residentMask[slot] |= mask64;
        if (actualLod > 0) {
            residentLod[slot] = actualLod;
        }
        if (targetLod > 0) {
            reconciledTargetLod[slot] = targetLod;
        }
        if (!wasResident && residentMask[slot] != 0L) {
            residentCount++;
        }
    }

    void markNeedsMacroReconcile(long colKey) {
        int slot = findOrInsert(colKey);
        flags[slot] = (byte) ((flags[slot] & 0xFF) | FLAG_NEEDS_MACRO_RECONCILE);
    }

    void clearNeedsMacroReconcileAtSlot(int slot) {
        if (slot >= 0) {
            flags[slot] = (byte) ((flags[slot] & 0xFF) & ~FLAG_NEEDS_MACRO_RECONCILE);
        }
    }

    void promoteHorizonSectionAtSlot(int slot, long sectionBit, byte lodLevel) {
        boolean wasResident = (flags[slot] & FLAG_RESIDENT) != 0;
        flags[slot] = (byte) ((flags[slot] & 0xFF) | FLAG_RESIDENT);
        residentMask[slot] |= sectionBit;
        if (lodLevel > 0) {
            residentLod[slot] = lodLevel;
        }
        if (!wasResident && residentMask[slot] != 0L) {
            residentCount++;
        }
    }

    void clearInFlightSectionAtSlot(int slot, long sectionBit) {
        if (slot >= 0) {
            inFlightMask[slot] &= ~sectionBit;
        }
    }

    void clearInFlightSection(long colKey, long sectionBit) {
        clearInFlightSectionAtSlot(findSlot(colKey), sectionBit);
    }

    boolean clearHorizonSectionInFlight(long colKey, long sectionBit) {
        int slot = findSlot(colKey);
        if (slot < 0) {
            return false;
        }
        long prevInFlight = inFlightMask[slot];
        if ((prevInFlight & sectionBit) == 0L) {
            return false;
        }
        inFlightMask[slot] = prevInFlight & ~sectionBit;
        if ((flags[slot] & FLAG_RESIDENT) != 0 || inFlightMask[slot] != 0L) {
            flags[slot] = (byte) ((flags[slot] & 0xFF) | FLAG_NEEDS_MACRO_RECONCILE);
        }
        return true;
    }

    void clearHorizonAtSlot(int slot) {
        if ((flags[slot] & FLAG_RESIDENT) != 0) {
            residentCount--;
        }
        flags[slot] = (byte) ((flags[slot] & 0xFF) & ~(FLAG_RESIDENT | FLAG_NEEDS_MACRO_RECONCILE));
        residentLod[slot] = 0;
        reconciledTargetLod[slot] = 0;
        residentMask[slot] = 0L;
        inFlightMask[slot] = 0L;
    }

    boolean clearHorizonIfTracked(long colKey) {
        int slot = findSlot(colKey);
        if (slot < 0) {
            return false;
        }
        boolean tracked = (flags[slot] & (FLAG_RESIDENT | FLAG_LIVE_COMMITTED)) != 0 || inFlightMask[slot] != 0L;
        clearHorizonAtSlot(slot);
        flags[slot] = (byte) ((flags[slot] & 0xFF) & ~FLAG_LIVE_COMMITTED);
        return tracked;
    }

    void clearLiveFlagsAtSlot(int slot) {
        if (slot >= 0) {
            flags[slot] = (byte) ((flags[slot] & 0xFF) & ~(FLAG_LIVE_LOADED | FLAG_LIVE_COMMITTED));
        }
    }

    void clearLiveFlags(long colKey) {
        clearLiveFlagsAtSlot(findSlot(colKey));
    }

    void clearLiveAndHorizon(long colKey) {
        int slot = findSlot(colKey);
        if (slot >= 0) {
            clearHorizonAtSlot(slot);
            flags[slot] = (byte) ((flags[slot] & 0xFF) & ~(FLAG_LIVE_LOADED | FLAG_LIVE_COMMITTED));
        }
    }

    void remove(long colKey) {
        int slot = findSlot(colKey);
        if (slot >= 0) {
            removeAtSlot(slot);
        }
    }

    private void removeAtSlot(int slot) {
        if ((flags[slot] & FLAG_RESIDENT) != 0) {
            residentCount--;
        }
        occ[slot] = TOMBSTONE;
        keys[slot] = 0L;
        flags[slot] = 0;
        residentLod[slot] = 0;
        reconciledTargetLod[slot] = 0;
        inFlightMask[slot] = 0L;
        residentMask[slot] = 0L;
        size--;
    }

    int countEmptyResidentColumns(
            WorldSectionResidencyTable.HorizonSectionPresencePredicate predicate, int minSecY, int maxSecY) {
        int emptyCols = 0;
        for (int i = 0; i < keys.length; i++) {
            if (occ[i] != OCCUPIED || (flags[i] & FLAG_RESIDENT) == 0) {
                continue;
            }
            long colKey = keys[i];
            int cx = NodeKey.nx(colKey);
            int cz = NodeKey.nz(colKey);
            boolean anyResident = false;
            for (int sy = minSecY; sy <= maxSecY; sy++) {
                if (predicate.isResident(cx, sy, cz)) {
                    anyResident = true;
                    break;
                }
            }
            if (!anyResident) {
                emptyCols++;
            }
        }
        return emptyCols;
    }

    void pruneOutsideChebyshev(int camCx, int camCz, int maxChebRadius) {
        if (size == 0) {
            return;
        }
        for (int i = 0; i < keys.length; i++) {
            if (occ[i] != OCCUPIED) {
                continue;
            }
            long colKey = keys[i];
            int cx = NodeKey.nx(colKey);
            int cz = NodeKey.nz(colKey);
            if (Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) > maxChebRadius) {
                removeAtSlot(i);
            }
        }
    }

    private void rehash(int newCap) {
        long[] oldKeys = keys;
        byte[] oldOcc = occ;
        byte[] oldFlags = flags;
        byte[] oldLod = residentLod;
        byte[] oldTargetLod = reconciledTargetLod;
        long[] oldInFlight = inFlightMask;
        long[] oldMask = residentMask;
        int oldRes = residentCount;
        allocate(newCap);
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldOcc[i] != OCCUPIED) {
                continue;
            }
            long k = oldKeys[i];
            int slot = WorldSectionResidencyTable.mixHash(k) & mask;
            while (occ[slot] != EMPTY) {
                slot = (slot + 1) & mask;
            }
            occ[slot] = OCCUPIED;
            keys[slot] = k;
            flags[slot] = oldFlags[i];
            residentLod[slot] = oldLod[i];
            reconciledTargetLod[slot] = oldTargetLod[i];
            inFlightMask[slot] = oldInFlight[i];
            residentMask[slot] = oldMask[i];
            size++;
            usedSlots++;
        }
        residentCount = oldRes;
    }
}
