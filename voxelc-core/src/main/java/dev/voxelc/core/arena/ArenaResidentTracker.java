package dev.voxelc.core.arena;

import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Tracks resident section slots, CPU-side 15-bit visibility masks, empty occluder coordinates,
 * per-slot LRU frame stamps, and dirty-tracked resident section Y bounds for {@link VmaRegionArena}.
 */
final class ArenaResidentTracker {

    private static final int[] EMPTY_SLOTS = new int[0];

    private final Map<VmaRegionArena.SectionKey, VmaRegionArena.ResidentSection> residents = new HashMap<>();
    private final SectionSlotIndex slotIndex = new SectionSlotIndex(1024);
    private final SectionSlotIndex opaqueEmptyIndex = new SectionSlotIndex(4096);
    private final VmaRegionArena.ResidentSection[] slotToResident;
    private final SectionMetaLayout.SectionMeta[] slotToMeta;
    private final int[][] primaryToContinuations;
    private final long[] slotLastUsedFrame;
    private final short[] slotVisibilityMasks;
    private long mutationVersion;
    private int minResidentY = Integer.MAX_VALUE;
    private int maxResidentY = Integer.MIN_VALUE;
    private boolean yBoundsDirty;

    ArenaResidentTracker(int maxSections) {
        this.slotToResident = new VmaRegionArena.ResidentSection[maxSections];
        this.slotToMeta = new SectionMetaLayout.SectionMeta[maxSections];
        this.primaryToContinuations = new int[maxSections][];
        this.slotLastUsedFrame = new long[maxSections];
        this.slotVisibilityMasks = new short[maxSections];
        Arrays.fill(this.slotVisibilityMasks, SectionVisibilityBuilder.ALL_VISIBLE);
    }

    VmaRegionArena.ResidentSection get(VmaRegionArena.SectionKey key) {
        return residents.get(key);
    }

    boolean containsKey(VmaRegionArena.SectionKey key) {
        return residents.containsKey(key);
    }

    int size() {
        return residents.size();
    }

    Collection<VmaRegionArena.ResidentSection> values() {
        return residents.values();
    }

    Set<Map.Entry<VmaRegionArena.SectionKey, VmaRegionArena.ResidentSection>> entrySet() {
        return residents.entrySet();
    }

    Set<VmaRegionArena.SectionKey> keySet() {
        return residents.keySet();
    }

    void recordUpload(
            VmaRegionArena.SectionKey key,
            VmaRegionArena.ResidentSection updated,
            SectionMetaLayout.SectionMeta primaryMeta,
            int[] continuationSlots,
            SectionMetaLayout.SectionMeta[] continuationMetas,
            long frameIndex,
            short visibilityMask) {
        VmaRegionArena.ResidentSection previous = residents.get(key);
        if (previous != null) {
            clearCpuSlotEntries(previous.sectionSlot());
        }
        int sectionSlot = updated.sectionSlot();
        clearCpuContinuationEntries(sectionSlot);
        residents.put(key, updated);
        slotIndex.put(key.sx(), key.sy(), key.sz(), sectionSlot);
        opaqueEmptyIndex.remove(key.sx(), key.sy(), key.sz());
        slotToResident[sectionSlot] = updated;
        slotToMeta[sectionSlot] = primaryMeta;
        slotLastUsedFrame[sectionSlot] = frameIndex;
        slotVisibilityMasks[sectionSlot] = visibilityMask;
        int[] safeCont = (continuationSlots != null && continuationSlots.length > 0) ? continuationSlots : EMPTY_SLOTS;
        primaryToContinuations[sectionSlot] = safeCont;
        for (int i = 0; i < safeCont.length; i++) {
            int cs = safeCont[i];
            slotToResident[cs] = updated;
            slotToMeta[cs] = continuationMetas[i];
            slotLastUsedFrame[cs] = frameIndex;
            slotVisibilityMasks[cs] = visibilityMask;
        }
        if (residents.size() == 1) {
            minResidentY = key.sy();
            maxResidentY = key.sy();
            yBoundsDirty = false;
        } else if (!yBoundsDirty) {
            if (key.sy() < minResidentY) {
                minResidentY = key.sy();
            }
            if (key.sy() > maxResidentY) {
                maxResidentY = key.sy();
            }
        }
        mutationVersion++;
    }

    private void clearCpuSlotEntries(int oldPrimarySlot) {
        clearCpuContinuationEntries(oldPrimarySlot);
        if (oldPrimarySlot >= 0 && oldPrimarySlot < slotToResident.length) {
            slotToResident[oldPrimarySlot] = null;
            slotToMeta[oldPrimarySlot] = null;
            primaryToContinuations[oldPrimarySlot] = null;
            slotLastUsedFrame[oldPrimarySlot] = 0L;
            slotVisibilityMasks[oldPrimarySlot] = SectionVisibilityBuilder.ALL_VISIBLE;
        }
    }

    private void clearCpuContinuationEntries(int primarySlot) {
        for (int oldCs : continuationSlots(primarySlot)) {
            if (oldCs >= 0 && oldCs < slotToResident.length) {
                slotToResident[oldCs] = null;
                slotToMeta[oldCs] = null;
                slotLastUsedFrame[oldCs] = 0L;
                slotVisibilityMasks[oldCs] = SectionVisibilityBuilder.ALL_VISIBLE;
            }
        }
    }

    int[] continuationSlots(int primarySlot) {
        if (primarySlot < 0 || primarySlot >= primaryToContinuations.length) {
            return EMPTY_SLOTS;
        }
        int[] slots = primaryToContinuations[primarySlot];
        return slots != null ? slots : EMPTY_SLOTS;
    }

    SectionMetaLayout.SectionMeta metaAtSlot(int slot) {
        return (slot >= 0 && slot < slotToMeta.length) ? slotToMeta[slot] : null;
    }

    void updateSlotMeta(int slot, SectionMetaLayout.SectionMeta meta, long frameIndex) {
        if (slot >= 0 && slot < slotToMeta.length) {
            slotToMeta[slot] = meta;
            if (slotLastUsedFrame[slot] < frameIndex) {
                slotLastUsedFrame[slot] = frameIndex;
            }
        }
    }

    VmaRegionArena.ResidentSection removeResident(VmaRegionArena.SectionKey key) {
        VmaRegionArena.ResidentSection removed = residents.remove(key);
        if (removed == null) {
            return null;
        }
        clearSlotMetadata(key, removed.sectionSlot());
        return removed;
    }

    void clearSlotMetadata(VmaRegionArena.SectionKey key, int sectionSlot) {
        residents.remove(key);
        slotIndex.remove(key.sx(), key.sy(), key.sz());
        int[] cont = continuationSlots(sectionSlot);
        for (int cs : cont) {
            slotToResident[cs] = null;
            slotToMeta[cs] = null;
            slotLastUsedFrame[cs] = 0L;
            slotVisibilityMasks[cs] = SectionVisibilityBuilder.ALL_VISIBLE;
        }
        primaryToContinuations[sectionSlot] = null;
        slotToResident[sectionSlot] = null;
        slotToMeta[sectionSlot] = null;
        slotLastUsedFrame[sectionSlot] = 0L;
        slotVisibilityMasks[sectionSlot] = SectionVisibilityBuilder.ALL_VISIBLE;
        markYBoundsAfterRemoval(key.sy());
        mutationVersion++;
    }

    void recordEmptyMask(VmaRegionArena.SectionKey key, short visibilityMask) {
        if (visibilityMask != SectionVisibilityBuilder.ALL_VISIBLE) {
            opaqueEmptyIndex.put(key.sx(), key.sy(), key.sz(), visibilityMask & 0x7FFF);
            mutationVersion++;
        } else if (opaqueEmptyIndex.getSlot(key.sx(), key.sy(), key.sz()) >= 0) {
            opaqueEmptyIndex.remove(key.sx(), key.sy(), key.sz());
            mutationVersion++;
        }
    }

    int emptySectionVisibilityMask(int sx, int sy, int sz) {
        return opaqueEmptyIndex.getSlot(sx, sy, sz);
    }

    int opaqueEmptyCount() {
        return opaqueEmptyIndex.size();
    }

    void touchSectionSlots(int[] slots, int count, long frameIndex) {
        Objects.requireNonNull(slots, "slots");
        int limit = Math.min(count, slots.length);
        for (int i = 0; i < limit; i++) {
            int slot = slots[i];
            if (slot < 0 || slot >= slotToResident.length) {
                continue;
            }
            if (slotToResident[slot] != null && slotLastUsedFrame[slot] < frameIndex) {
                slotLastUsedFrame[slot] = frameIndex;
            }
        }
    }

    long slotLastUsedFrame(int slot) {
        if (slot < 0 || slot >= slotLastUsedFrame.length) {
            return 0L;
        }
        return slotLastUsedFrame[slot];
    }

    long mutationVersion() {
        return mutationVersion;
    }

    boolean containsSection(int sx, int sy, int sz) {
        return slotIndex.getSlot(sx, sy, sz) >= 0;
    }

    int findSectionSlot(int sx, int sy, int sz) {
        return slotIndex.getSlot(sx, sy, sz);
    }

    short visibilityMask(int slot) {
        if (slot < 0 || slot >= slotVisibilityMasks.length || slotToResident[slot] == null) {
            return SectionVisibilityBuilder.ALL_VISIBLE;
        }
        return slotVisibilityMasks[slot];
    }

    int minResidentY(int activeSlotBound) {
        ensureYBounds(activeSlotBound);
        return minResidentY;
    }

    int maxResidentY(int activeSlotBound) {
        ensureYBounds(activeSlotBound);
        return maxResidentY;
    }

    Optional<VmaRegionArena.ResidentSection> findSection(VmaRegionArena.SectionKey key) {
        VmaRegionArena.ResidentSection sec = residents.get(key);
        if (sec == null) {
            return Optional.empty();
        }
        long touched = slotLastUsedFrame[sec.sectionSlot()];
        if (sec.lastUsedFrame() == touched) {
            return Optional.of(sec);
        }
        return Optional.of(new VmaRegionArena.ResidentSection(
                sec.key(), sec.sectionSlot(),
                sec.voxelQuadOffset(), sec.voxelQuadCount(),
                sec.generalQuadOffset(), sec.generalQuadCount(),
                touched));
    }

    boolean isActive(int slot) {
        return slot >= 0 && slot < slotToResident.length && slotToResident[slot] != null;
    }

    VmaRegionArena.ResidentSection residentAtSlot(int slot) {
        return (slot >= 0 && slot < slotToResident.length) ? slotToResident[slot] : null;
    }

    int sectionX(int slot) {
        VmaRegionArena.ResidentSection s = slotToResident[slot];
        return s != null ? s.key().sx() : 0;
    }

    int sectionY(int slot) {
        VmaRegionArena.ResidentSection s = slotToResident[slot];
        return s != null ? s.key().sy() : 0;
    }

    int sectionZ(int slot) {
        VmaRegionArena.ResidentSection s = slotToResident[slot];
        return s != null ? s.key().sz() : 0;
    }

    int sectionLod(int slot) {
        if (slot < 0 || slot >= slotToMeta.length) {
            return 0;
        }
        SectionMetaLayout.SectionMeta meta = slotToMeta[slot];
        return meta != null ? SectionMetaLayout.unpackLod(meta.lodAndFlags()) : 0;
    }

    long collectEvictionCandidates(
            ToIntFunction<VmaRegionArena.ResidentSection> contributionFn,
            VmaRegionArena.SectionKey protectedKey,
            int incomingLodLevel,
            boolean incomingInFrustum,
            int incomingDist,
            long currentFrame,
            long minIdleProtectionFrames,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            List<ArenaEvictionHelper.ResidentCandidate<VmaRegionArena.SectionKey>> outCandidates) {
        long totalEvictableSlots = 0L;
        for (VmaRegionArena.ResidentSection sec : residents.values()) {
            if (sec.key().equals(protectedKey)) {
                continue;
            }
            // Never evict hot in-frustum sections or sections touched within < minIdleProtectionFrames (180 frames).
            boolean secInFrustum = inFrustumFn.test(sec.key());
            if (secInFrustum) {
                continue;
            }
            long lastUsed = slotLastUsedFrame[sec.sectionSlot()];
            if (currentFrame - lastUsed < minIdleProtectionFrames) {
                continue;
            }
            // LOD-weighted protection: never evict a near LOD 0 section to make room for a far LOD >= 1 section.
            SectionMetaLayout.SectionMeta secMeta = slotToMeta[sec.sectionSlot()];
            int secLod = secMeta != null ? SectionMetaLayout.unpackLod(secMeta.lodAndFlags()) : 0;
            if (secLod == 0 && incomingLodLevel > 0) {
                continue;
            }
            int contribution = contributionFn.applyAsInt(sec);
            if (contribution <= 0) {
                continue;
            }
            int secDist = chebyshevDistFn.applyAsInt(sec.key());
            totalEvictableSlots += contribution;
            outCandidates.add(new ArenaEvictionHelper.ResidentCandidate<>(
                    sec.key(), false, lastUsed, secDist, secLod));
        }
        return totalEvictableSlots;
    }

    List<VmaRegionArena.SectionKey> collectOutOfRetentionKeys(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn) {
        List<VmaRegionArena.SectionKey> toEvict = new ArrayList<>();
        for (VmaRegionArena.SectionKey key : residents.keySet()) {
            if (!ArenaEvictionHelper.shouldRetain(
                    inFrustumFn.test(key),
                    chebyshevDistFn.applyAsInt(key),
                    maxFrustumDist,
                    outOfFrustumRetentionDist)) {
                toEvict.add(key);
            }
        }
        return toEvict;
    }

    List<VmaRegionArena.SectionKey> collectOutOfRetentionWithGraceKeys(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn) {
        int effectiveRetentionDist = Math.min(
                maxFrustumDist,
                Math.max(outOfFrustumRetentionDist, Math.max(0, minRetentionFloorDist)));
        List<VmaRegionArena.SectionKey> toEvict = new ArrayList<>();
        for (Map.Entry<VmaRegionArena.SectionKey, VmaRegionArena.ResidentSection> entry : residents.entrySet()) {
            VmaRegionArena.SectionKey key = entry.getKey();
            int dist = chebyshevDistFn.applyAsInt(key);
            if (dist > maxFrustumDist) {
                toEvict.add(key);
                continue;
            }
            if (dist <= effectiveRetentionDist) {
                continue;
            }
            long idleFrames = currentFrame - slotLastUsedFrame[entry.getValue().sectionSlot()];
            if (!inFrustumFn.test(key) && idleFrames >= outOfFrustumGraceFrames) {
                toEvict.add(key);
            }
        }
        return toEvict;
    }

    List<VmaRegionArena.SectionKey> collectChunkColumnKeys(int chunkX, int chunkZ) {
        List<VmaRegionArena.SectionKey> toEvict = new ArrayList<>();
        for (VmaRegionArena.SectionKey key : residents.keySet()) {
            if (key.sx() == chunkX && key.sz() == chunkZ) {
                toEvict.add(key);
            }
        }
        return toEvict;
    }

    void clear() {
        residents.clear();
        slotIndex.clear();
        opaqueEmptyIndex.clear();
        Arrays.fill(slotToResident, null);
        Arrays.fill(slotToMeta, null);
        Arrays.fill(primaryToContinuations, null);
        Arrays.fill(slotLastUsedFrame, 0L);
        Arrays.fill(slotVisibilityMasks, SectionVisibilityBuilder.ALL_VISIBLE);
        minResidentY = Integer.MAX_VALUE;
        maxResidentY = Integer.MIN_VALUE;
        yBoundsDirty = false;
        mutationVersion++;
    }

    private void markYBoundsAfterRemoval(int removedSy) {
        if (residents.isEmpty()) {
            minResidentY = Integer.MAX_VALUE;
            maxResidentY = Integer.MIN_VALUE;
            yBoundsDirty = false;
        } else if (removedSy == minResidentY || removedSy == maxResidentY) {
            yBoundsDirty = true;
        }
    }

    private void ensureYBounds(int activeSlotBound) {
        if (!yBoundsDirty) {
            return;
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < activeSlotBound; i++) {
            VmaRegionArena.ResidentSection sec = slotToResident[i];
            if (sec != null) {
                int sy = sec.key().sy();
                if (sy < min) {
                    min = sy;
                }
                if (sy > max) {
                    max = sy;
                }
            }
        }
        minResidentY = min;
        maxResidentY = max;
        yBoundsDirty = false;
    }
}
