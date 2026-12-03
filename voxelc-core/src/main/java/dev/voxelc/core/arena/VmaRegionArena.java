package dev.voxelc.core.arena;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Persistent 9-pool VMA Region Arena managing static Stream 0/1 geometry, per-section auxiliary pools,
 * residency eviction, and hard 14-bit {@code MAX_RESIDENT_SECTIONS = 16,384} enforcement (Spec 2.8 & 4.2).
 */
public final class VmaRegionArena implements SectionSortOrder.ResidentSectionSource, AutoCloseable {

    /** World section coordinate key. */
    public record SectionKey(int sx, int sy, int sz) {
    }

    /** Metadata describing a resident section in the arena. */
    public record ResidentSection(
            SectionKey key,
            int sectionSlot,
            int voxelQuadOffset,
            int voxelQuadCount,
            int generalQuadOffset,
            int generalQuadCount,
            long lastUsedFrame
    ) {
    }

    private static final long HIGH_WATER_PERCENT = 92L;
    private static final int MAX_EVICTIONS_PER_ALLOC = 128;

    private enum EvictionPoolKind {
        SECTION_SLOT,
        VOXEL_QUADS,
        GENERAL_QUADS
    }

    private final ArenaPoolBackend backend;
    private final int maxResidentSections;
    private final RegionArenaAllocator sectionSlotAllocator;
    private final RegionArenaAllocator voxelQuadAllocator;
    private final RegionArenaAllocator generalQuadAllocator;
    private final Map<SectionKey, ResidentSection> residents = new HashMap<>();
    private final SectionSlotIndex slotIndex = new SectionSlotIndex(1024);
    /** CPU-only 15-bit visibility masks for 0-quad opaque occluders (e.g. buried solid stone), using zero GPU slots. */
    private final SectionSlotIndex opaqueEmptyIndex = new SectionSlotIndex(4096);
    private final ResidentSection[] slotToResident = new ResidentSection[PrimId.MAX_RESIDENT_SECTIONS];
    private final long[] slotLastUsedFrame = new long[PrimId.MAX_RESIDENT_SECTIONS];
    private final short[] slotVisibilityMasks = new short[PrimId.MAX_RESIDENT_SECTIONS];
    private final ByteBuffer metaScratch =
            ByteBuffer.allocate(SectionMetaLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private boolean occupancyBitmapEnabled;
    private long mutationVersion;
    private int minResidentY = Integer.MAX_VALUE;
    private int maxResidentY = Integer.MIN_VALUE;
    private boolean yBoundsDirty;

    /**
     * Initializes all 9 VMA Arena pools via {@code backend}.
     *
     * @param backend      pool storage backend
     * @param quadCapacity Stream 0 quad slot capacity ({@code > 0})
     * @param maxSections  maximum resident sections ({@code [1, 16_384]})
     */
    public VmaRegionArena(ArenaPoolBackend backend, int quadCapacity, int maxSections) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.maxResidentSections = maxSections;
        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> specs =
                VmaBufferFactory.createArenaPoolSpecs(quadCapacity, maxSections);
        for (VmaBufferFactory.PoolSpec spec : specs.values()) {
            backend.allocatePool(spec.pool(), spec.byteSize(), spec.usageFlags());
        }
        this.sectionSlotAllocator = new RegionArenaAllocator(maxSections);
        this.voxelQuadAllocator = new RegionArenaAllocator(quadCapacity);
        this.generalQuadAllocator = new RegionArenaAllocator(
                VmaBufferFactory.staticGeneralQuadCapacity(quadCapacity));
        Arrays.fill(this.slotVisibilityMasks, SectionVisibilityBuilder.ALL_VISIBLE);
    }

    /**
     * Uploads or re-uploads a compiled section into the arena, reusing its existing {@code sectionSlot}
     * on re-upload and evicting lower-priority sections on capacity pressure.
     *
     * @param key              section world coordinates
     * @param voxelQuads       packed Stream 0 quads ({@code voxelQuadCount * 8} bytes)
     * @param voxelQuadCount   Stream 0 quad count
     * @param generalQuads     packed Stream 1 quads ({@code generalQuadCount * 80} bytes)
     * @param generalQuadCount Stream 1 quad count
     * @param occupancy        optional 512B occupancy bitmap
     * @param lightGrid        optional 5,832B light grid
     * @param biomePalette     optional 1,024B biome palette
     * @param hasTranslucent   whether section contains translucent Stream 1 quads
     * @param frameIndex       current frame index
     * @param inFrustumFn      frustum predicate for eviction candidates
     * @param chebyshevDistFn  Chebyshev distance function for eviction candidates
     * @return resident section record
     */
    public ResidentSection uploadSection(
            SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer occupancy,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn
    ) {
        return uploadSection(
                key, voxelQuads, voxelQuadCount, generalQuads, generalQuadCount,
                occupancy, lightGrid, biomePalette, hasTranslucent, frameIndex,
                inFrustumFn, chebyshevDistFn, SectionVisibilityBuilder.ALL_VISIBLE);
    }

    /**
     * Uploads or re-uploads a compiled section with its precomputed 15-bit {@code visibilityMask}
     * (FR-4.1, stored CPU-side per slot with zero GPU struct layout change).
     */
    public ResidentSection uploadSection(
            SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer occupancy,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn,
            short visibilityMask
    ) {
        return uploadSection(
                key, voxelQuads, voxelQuadCount, generalQuads, generalQuadCount,
                occupancy, lightGrid, biomePalette, hasTranslucent, frameIndex,
                inFrustumFn, chebyshevDistFn, visibilityMask,
                SectionMetaLayout.Stream1Bounds.EMPTY);
    }

    /**
     * Uploads or re-uploads a compiled section with precomputed {@link SectionMetaLayout.Stream1Bounds}
     * stored inside {@code SectionMeta.reserved} for empty-read avoidance in {@code quad_setup}.
     */
    public ResidentSection uploadSection(
            SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer occupancy,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds
    ) {
        return uploadSection(
                key, voxelQuads, voxelQuadCount, generalQuads, generalQuadCount,
                occupancy, lightGrid, biomePalette, hasTranslucent, frameIndex,
                inFrustumFn, chebyshevDistFn, visibilityMask, stream1Bounds,
                SectionMetaLayout.Stream0LayoutHints.EMPTY);
    }

    /**
     * Uploads or re-uploads a compiled section with precomputed {@link SectionMetaLayout.Stream1Bounds}
     * and {@link SectionMetaLayout.Stream0LayoutHints} packed into the 64B {@code SectionMeta}.
     */
    public ResidentSection uploadSection(
            SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer occupancy,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints
    ) {
        Objects.requireNonNull(key, "key");
        if (voxelQuadCount > voxelQuadAllocator.capacity()
                || generalQuadCount > generalQuadAllocator.capacity()) {
            return null;
        }
        boolean incomingInFrustum = inFrustumFn.test(key);
        int incomingDist = chebyshevDistFn.applyAsInt(key);
        ResidentSection existing = residents.get(key);
        int sectionSlot;
        if (existing != null) {
            sectionSlot = existing.sectionSlot();
            voxelQuadAllocator.free(existing.voxelQuadOffset(), existing.voxelQuadCount());
            generalQuadAllocator.free(existing.generalQuadOffset(), existing.generalQuadCount());
        } else {
            if (isAboveHighWater() && !incomingInFrustum && incomingDist > 2) {
                return null;
            }
            sectionSlot = allocatePoolWithEviction(
                    EvictionPoolKind.SECTION_SLOT, 1, key,
                    incomingInFrustum, incomingDist, inFrustumFn, chebyshevDistFn);
            if (sectionSlot < 0 || sectionSlot >= PrimId.MAX_RESIDENT_SECTIONS) {
                return null;
            }
        }

        int voxelOffset = allocatePoolWithEviction(
                EvictionPoolKind.VOXEL_QUADS, voxelQuadCount, key,
                incomingInFrustum, incomingDist, inFrustumFn, chebyshevDistFn);
        if (voxelOffset < 0) {
            if (existing == null) {
                sectionSlotAllocator.free(sectionSlot, 1);
            } else {
                evictExistingWithQuadsAlreadyFreed(key, sectionSlot);
            }
            return null;
        }

        int generalOffset = allocatePoolWithEviction(
                EvictionPoolKind.GENERAL_QUADS, generalQuadCount, key,
                incomingInFrustum, incomingDist, inFrustumFn, chebyshevDistFn);
        if (generalOffset < 0) {
            voxelQuadAllocator.free(voxelOffset, voxelQuadCount);
            if (existing == null) {
                sectionSlotAllocator.free(sectionSlot, 1);
            } else {
                evictExistingWithQuadsAlreadyFreed(key, sectionSlot);
            }
            return null;
        }

        if (voxelQuadCount > 0 && voxelQuads != null && voxelQuads.remaining() > 0) {
            backend.writePool(ArenaPoolId.QUAD_DATA, (long) voxelOffset * QuadData.BYTE_SIZE, voxelQuads);
        }
        if (generalQuadCount > 0 && generalQuads != null && generalQuads.remaining() > 0) {
            backend.writePool(ArenaPoolId.STATIC_GENERAL_QUAD,
                    (long) generalOffset * GeneralQuadLayout.BYTE_SIZE, generalQuads);
        }
        if (occupancyBitmapEnabled) {
            writeSectionAux(ArenaPoolId.OCCUPANCY_BITMAP, sectionSlot, occupancy);
        }
        writeSectionAux(ArenaPoolId.LIGHT_GRID, sectionSlot, lightGrid);
        writeSectionAux(ArenaPoolId.BIOME_PALETTE, sectionSlot, biomePalette);

        SectionMetaLayout.Stream1Bounds safeBounds =
                stream1Bounds != null ? stream1Bounds : SectionMetaLayout.Stream1Bounds.EMPTY;
        SectionMetaLayout.Stream0LayoutHints safeHints =
                stream0Hints != null ? stream0Hints : SectionMetaLayout.Stream0LayoutHints.EMPTY;
        int packedUniformLight = safeHints.uniformLight()
                ? SectionMetaLayout.packUniformLight(
                        safeHints.uniformLightByte() & 0xF,
                        (safeHints.uniformLightByte() >>> 4) & 0xF)
                : 0;
        SectionMetaLayout.SectionMeta meta = new SectionMetaLayout.SectionMeta(
                key.sx(), key.sy(), key.sz(),
                voxelOffset, voxelQuadCount,
                generalOffset, generalQuadCount,
                sectionSlot * SectionMetaLayout.OCCUPANCY_WORDS_PER_SECTION,
                SectionMetaLayout.packLodAndFlags(
                        0, true, hasTranslucent, safeBounds.valid(), safeHints.uniformLight()),
                sectionSlot,
                safeBounds.boundsLow(),
                safeBounds.boundsHigh(),
                safeHints.voxelDirEnd01(),
                safeHints.voxelDirEnd23(),
                safeHints.voxelDirEnd45(),
                packedUniformLight
        );
        metaScratch.clear();
        SectionMetaLayout.writeTo(meta, metaScratch, 0);
        metaScratch.position(0).limit(SectionMetaLayout.BYTE_SIZE);
        backend.writePool(ArenaPoolId.SECTION_META, (long) sectionSlot * SectionMetaLayout.BYTE_SIZE, metaScratch);

        ResidentSection updated = new ResidentSection(
                key, sectionSlot, voxelOffset, voxelQuadCount, generalOffset, generalQuadCount, frameIndex);
        residents.put(key, updated);
        slotIndex.put(key.sx(), key.sy(), key.sz(), sectionSlot);
        opaqueEmptyIndex.remove(key.sx(), key.sy(), key.sz());
        slotToResident[sectionSlot] = updated;
        slotLastUsedFrame[sectionSlot] = frameIndex;
        slotVisibilityMasks[sectionSlot] = visibilityMask;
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
        return updated;
    }

    /**
     * Records a 0-quad section without consuming any GPU {@code sectionSlot} or PCIe upload bandwidth.
     *
     * <p>If the section was previously GPU-resident, its GPU slot and quad spans are freed immediately.
     * Non-trivial occluders (such as {@code NONE_VISIBLE} buried solid stone) are retained in a tiny
     * CPU-only primitive index so {@code SectionVisibilityTraverser} preserves cave occlusion for free.
     */
    public void recordEmptySection(SectionKey key, short visibilityMask) {
        Objects.requireNonNull(key, "key");
        if (residents.containsKey(key)) {
            evictSection(key);
        }
        if (visibilityMask != SectionVisibilityBuilder.ALL_VISIBLE) {
            opaqueEmptyIndex.put(key.sx(), key.sy(), key.sz(), visibilityMask & 0x7FFF);
            mutationVersion++;
        } else if (opaqueEmptyIndex.getSlot(key.sx(), key.sy(), key.sz()) >= 0) {
            opaqueEmptyIndex.remove(key.sx(), key.sy(), key.sz());
            mutationVersion++;
        }
    }

    /**
     * Returns the CPU-only 15-bit visibility mask for a 0-quad opaque section at {@code (sx, sy, sz)},
     * or {@code -1} if no 0-quad occluder is recorded at that coordinate.
     */
    public int emptySectionVisibilityMask(int sx, int sy, int sz) {
        return opaqueEmptyIndex.getSlot(sx, sy, sz);
    }

    /** Returns the number of 0-quad opaque occluder sections tracked on CPU (using zero GPU slots). */
    public int opaqueEmptyCount() {
        return opaqueEmptyIndex.size();
    }

    /** Returns whether {@code OCCUPANCY_BITMAP} uploads are currently enabled (FR-3). */
    public boolean isOccupancyBitmapEnabled() {
        return occupancyBitmapEnabled;
    }

    /** Enables or disables {@code OCCUPANCY_BITMAP} uploads (only needed for voxel-tracing packs). */
    public void setOccupancyBitmapEnabled(boolean enabled) {
        this.occupancyBitmapEnabled = enabled;
    }

    private void writeSectionAux(ArenaPoolId pool, int sectionSlot, ByteBuffer data) {
        if (data != null && data.remaining() > 0) {
            backend.writePool(pool, (long) sectionSlot * pool.elementByteSize(), data);
        }
    }

    private boolean isAboveHighWater() {
        return (long) residents.size() * 100L > (long) maxResidentSections * HIGH_WATER_PERCENT;
    }

    /** @return configured maximum resident section capacity. */
    public int maxResidentSections() {
        return maxResidentSections;
    }

    private int allocatePoolWithEviction(
            EvictionPoolKind poolKind,
            int requestedCount,
            SectionKey protectedKey,
            boolean incomingInFrustum,
            int incomingDist,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn
    ) {
        RegionArenaAllocator allocator = switch (poolKind) {
            case SECTION_SLOT -> sectionSlotAllocator;
            case VOXEL_QUADS -> voxelQuadAllocator;
            case GENERAL_QUADS -> generalQuadAllocator;
        };
        int offset = allocator.allocate(requestedCount);
        if (offset >= 0 || requestedCount > allocator.capacity()) {
            return offset;
        }

        List<ArenaEvictionHelper.ResidentCandidate<SectionKey>> candidates =
                new ArrayList<>(Math.min(residents.size(), 1024));
        long totalEvictableSlots = 0L;
        for (ResidentSection sec : residents.values()) {
            if (sec.key().equals(protectedKey)) {
                continue;
            }
            int contribution = switch (poolKind) {
                case SECTION_SLOT -> 1;
                case VOXEL_QUADS -> sec.voxelQuadCount();
                case GENERAL_QUADS -> sec.generalQuadCount();
            };
            if (contribution <= 0) {
                continue;
            }
            boolean secInFrustum = inFrustumFn.test(sec.key());
            int secDist = chebyshevDistFn.applyAsInt(sec.key());
            if (secInFrustum && (!incomingInFrustum || secDist <= incomingDist)) {
                continue;
            }
            totalEvictableSlots += contribution;
            candidates.add(new ArenaEvictionHelper.ResidentCandidate<>(
                    sec.key(),
                    secInFrustum,
                    slotLastUsedFrame[sec.sectionSlot()],
                    secDist
            ));
        }

        if (candidates.isEmpty() || (long) allocator.freeSlots() + totalEvictableSlots < requestedCount) {
            return -1;
        }

        candidates.sort(ArenaEvictionHelper.evictionOrder());
        int limit = Math.min(candidates.size(), MAX_EVICTIONS_PER_ALLOC);
        for (int i = 0; i < limit; i++) {
            int mergedSpan = evictSectionAndMeasurePool(candidates.get(i).key(), poolKind);
            if (mergedSpan >= requestedCount) {
                offset = allocator.allocate(requestedCount);
                if (offset >= 0) {
                    return offset;
                }
            }
        }
        return -1;
    }

    /**
     * Evicts a resident section, freeing its quad and section slots and zeroing its 48B {@code SectionMeta}.
     *
     * @param key section key to evict
     * @return {@code true} if the section was resident and evicted
     */
    public boolean evictSection(SectionKey key) {
        return evictSectionAndMeasurePool(key, null) >= 0;
    }

    private int evictSectionAndMeasurePool(SectionKey key, EvictionPoolKind measuredPool) {
        ResidentSection removed = residents.remove(key);
        if (removed == null) {
            return -1;
        }
        slotIndex.remove(key.sx(), key.sy(), key.sz());
        int voxelMerged = voxelQuadAllocator.freeAndMergedLength(
                removed.voxelQuadOffset(), removed.voxelQuadCount());
        int generalMerged = generalQuadAllocator.freeAndMergedLength(
                removed.generalQuadOffset(), removed.generalQuadCount());
        int slotMerged = sectionSlotAllocator.freeAndMergedLength(removed.sectionSlot(), 1);
        slotToResident[removed.sectionSlot()] = null;
        slotLastUsedFrame[removed.sectionSlot()] = 0L;
        slotVisibilityMasks[removed.sectionSlot()] = SectionVisibilityBuilder.ALL_VISIBLE;
        markYBoundsAfterRemoval(key.sy());
        mutationVersion++;

        metaScratch.clear();
        SectionMetaLayout.writeZeroed(metaScratch, 0);
        metaScratch.position(0).limit(SectionMetaLayout.BYTE_SIZE);
        backend.writePool(ArenaPoolId.SECTION_META,
                (long) removed.sectionSlot() * SectionMetaLayout.BYTE_SIZE, metaScratch);

        if (measuredPool == null) {
            return 0;
        }
        return switch (measuredPool) {
            case SECTION_SLOT -> slotMerged;
            case VOXEL_QUADS -> voxelMerged;
            case GENERAL_QUADS -> generalMerged;
        };
    }

    /**
     * Completes eviction of an existing section whose old quad spans were already freed at the
     * start of a re-upload attempt, preventing double-free in {@link RegionArenaAllocator}.
     */
    private void evictExistingWithQuadsAlreadyFreed(SectionKey key, int sectionSlot) {
        residents.remove(key);
        slotIndex.remove(key.sx(), key.sy(), key.sz());
        sectionSlotAllocator.free(sectionSlot, 1);
        slotToResident[sectionSlot] = null;
        slotLastUsedFrame[sectionSlot] = 0L;
        slotVisibilityMasks[sectionSlot] = SectionVisibilityBuilder.ALL_VISIBLE;
        markYBoundsAfterRemoval(key.sy());
        mutationVersion++;

        metaScratch.clear();
        SectionMetaLayout.writeZeroed(metaScratch, 0);
        metaScratch.position(0).limit(SectionMetaLayout.BYTE_SIZE);
        backend.writePool(ArenaPoolId.SECTION_META,
                (long) sectionSlot * SectionMetaLayout.BYTE_SIZE, metaScratch);
    }

    /**
     * Evicts all resident sections failing the Spec 4.2 retention policy.
     *
     * @param maxFrustumDist            maximum frustum distance in sections
     * @param outOfFrustumRetentionDist out-of-frustum retention distance in sections
     * @param inFrustumFn               frustum membership predicate
     * @param chebyshevDistFn           Chebyshev distance function
     * @return number of sections evicted
     */
    public int evictOutOfRetention(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn
    ) {
        List<SectionKey> toEvict = new ArrayList<>();
        for (SectionKey key : residents.keySet()) {
            boolean keep = ArenaEvictionHelper.shouldRetain(
                    inFrustumFn.test(key),
                    chebyshevDistFn.applyAsInt(key),
                    maxFrustumDist,
                    outOfFrustumRetentionDist
            );
            if (!keep) {
                toEvict.add(key);
            }
        }
        for (SectionKey key : toEvict) {
            evictSection(key);
        }
        return toEvict.size();
    }

    /**
     * Refreshes {@code lastUsedFrame} for the given active section slots without mutating GPU buffers.
     *
     * @param slots      array of resident section slots
     * @param count      number of valid entries in {@code slots}
     * @param frameIndex current frame index
     */
    public void touchSectionSlots(int[] slots, int count, long frameIndex) {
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

    /** Returns the last frame index at which {@code slot} was touched or uploaded. */
    public long slotLastUsedFrame(int slot) {
        if (slot < 0 || slot >= slotLastUsedFrame.length) {
            return 0L;
        }
        return slotLastUsedFrame[slot];
    }

    /** Returns a monotonic counter incremented on section upload, eviction, or reset. */
    public long mutationVersion() {
        return mutationVersion;
    }

    /**
     * Two-tier distance eviction with out-of-frustum grace window and shader-pack retention floor:
     * <ul>
     *   <li>{@code dist > maxFrustumDist}: evicted immediately;</li>
     *   <li>{@code effectiveRetentionDist < dist <= maxFrustumDist}: evicted when {@code !inFrustum}
     *       and {@code (currentFrame - lastUsedFrame) >= outOfFrustumGraceFrames};</li>
     *   <li>{@code dist <= effectiveRetentionDist}: retained (where
     *       {@code effectiveRetentionDist = min(maxFrustumDist, max(outOfFrustumRetentionDist, minRetentionFloorDist))}).</li>
     * </ul>
     *
     * @param maxFrustumDist            maximum frustum distance in sections
     * @param outOfFrustumRetentionDist user out-of-frustum retention distance in sections
     * @param minRetentionFloorDist     minimum retention floor (e.g., for future shadow/RTGI passes)
     * @param currentFrame              current frame index
     * @param outOfFrustumGraceFrames   grace window in frames before evicting out-of-frustum mid-range sections
     * @param inFrustumFn               frustum membership predicate
     * @param chebyshevDistFn           Chebyshev distance function
     * @return number of sections evicted
     */
    public int evictOutOfRetentionWithGrace(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn
    ) {
        int effectiveRetentionDist = Math.min(
                maxFrustumDist,
                Math.max(outOfFrustumRetentionDist, Math.max(0, minRetentionFloorDist))
        );
        List<SectionKey> toEvict = new ArrayList<>();
        for (Map.Entry<SectionKey, ResidentSection> entry : residents.entrySet()) {
            SectionKey key = entry.getKey();
            int dist = chebyshevDistFn.applyAsInt(key);
            if (dist > maxFrustumDist) {
                toEvict.add(key);
                continue;
            }
            if (dist <= effectiveRetentionDist) {
                continue;
            }
            if (!inFrustumFn.test(key) && (currentFrame - slotLastUsedFrame[entry.getValue().sectionSlot()]) >= outOfFrustumGraceFrames) {
                toEvict.add(key);
            }
        }
        for (SectionKey key : toEvict) {
            evictSection(key);
        }
        return toEvict.size();
    }

    /** @return exclusive upper bound of active section slots (shrinks on tail eviction). */
    public int activeSectionSlotBound() {
        return sectionSlotAllocator.activeBound();
    }

    /** Returns whether section {@code (sx, sy, sz)} is currently resident (zero allocation). */
    public boolean containsSection(int sx, int sy, int sz) {
        return slotIndex.getSlot(sx, sy, sz) >= 0;
    }

    /** Returns the resident {@code sectionSlot} for {@code (sx, sy, sz)}, or {@code -1} if absent (zero allocation). */
    public int findSectionSlot(int sx, int sy, int sz) {
        return slotIndex.getSlot(sx, sy, sz);
    }

    /** Returns the total number of currently allocated Stream 0 voxel quad slots in the arena. */
    public int allocatedVoxelQuadSlots() {
        return voxelQuadAllocator.usedSlots();
    }

    /** Returns the total number of currently allocated Stream 1 static general quad slots in the arena. */
    public int allocatedGeneralQuadSlots() {
        return generalQuadAllocator.usedSlots();
    }

    /** Returns {@code true} when at least one Stream 1 static general quad is currently resident. */
    public boolean hasActiveStaticGeneralQuads() {
        return generalQuadAllocator.usedSlots() > 0;
    }

    /** Returns the CPU-side 15-bit 6-face visibility mask for {@code slot} (defaults to {@link SectionVisibilityBuilder#ALL_VISIBLE}). */
    public short visibilityMask(int slot) {
        if (slot < 0 || slot >= slotVisibilityMasks.length || slotToResident[slot] == null) {
            return SectionVisibilityBuilder.ALL_VISIBLE;
        }
        return slotVisibilityMasks[slot];
    }

    /** @return minimum section Y coordinate among currently resident sections, or {@code Integer.MAX_VALUE} if empty. */
    public int minResidentY() {
        ensureYBounds();
        return minResidentY;
    }

    /** @return maximum section Y coordinate among currently resident sections, or {@code Integer.MIN_VALUE} if empty. */
    public int maxResidentY() {
        ensureYBounds();
        return maxResidentY;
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

    private void ensureYBounds() {
        if (!yBoundsDirty) {
            return;
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        int bound = sectionSlotAllocator.activeBound();
        for (int i = 0; i < bound; i++) {
            ResidentSection sec = slotToResident[i];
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

    /** @return count of currently resident sections. */
    public int residentCount() {
        return residents.size();
    }

    /**
     * Looks up a resident section by key.
     *
     * @param key section key
     * @return optional resident section
     */
    public Optional<ResidentSection> findSection(SectionKey key) {
        ResidentSection sec = residents.get(key);
        if (sec == null) {
            return Optional.empty();
        }
        long touched = slotLastUsedFrame[sec.sectionSlot()];
        if (sec.lastUsedFrame() == touched) {
            return Optional.of(sec);
        }
        return Optional.of(new ResidentSection(
                sec.key(), sec.sectionSlot(),
                sec.voxelQuadOffset(), sec.voxelQuadCount(),
                sec.generalQuadOffset(), sec.generalQuadCount(),
                touched));
    }

    @Override
    public boolean isActive(int slot) {
        return slot >= 0 && slot < slotToResident.length && slotToResident[slot] != null;
    }

    @Override
    public int sectionX(int slot) {
        ResidentSection s = slotToResident[slot];
        return s != null ? s.key().sx() : 0;
    }

    @Override
    public int sectionY(int slot) {
        ResidentSection s = slotToResident[slot];
        return s != null ? s.key().sy() : 0;
    }

    @Override
    public int sectionZ(int slot) {
        ResidentSection s = slotToResident[slot];
        return s != null ? s.key().sz() : 0;
    }

    /**
     * Evicts all resident sections belonging to chunk column {@code (chunkX, chunkZ)}.
     *
     * @param chunkX chunk X coordinate
     * @param chunkZ chunk Z coordinate
     * @return number of sections evicted
     */
    public int evictChunkColumn(int chunkX, int chunkZ) {
        List<SectionKey> toEvict = new ArrayList<>();
        for (SectionKey key : residents.keySet()) {
            if (key.sx() == chunkX && key.sz() == chunkZ) {
                toEvict.add(key);
            }
        }
        for (SectionKey key : toEvict) {
            evictSection(key);
        }
        return toEvict.size();
    }

    /** Clears all resident state, zeroes active GPU SectionMeta entries, and resets allocators (used on world switch). */
    public void reset() {
        for (ResidentSection sec : residents.values()) {
            metaScratch.clear();
            SectionMetaLayout.writeZeroed(metaScratch, 0);
            metaScratch.position(0).limit(SectionMetaLayout.BYTE_SIZE);
            backend.writePool(ArenaPoolId.SECTION_META,
                    (long) sec.sectionSlot() * SectionMetaLayout.BYTE_SIZE, metaScratch);
        }
        residents.clear();
        slotIndex.clear();
        opaqueEmptyIndex.clear();
        Arrays.fill(slotToResident, null);
        Arrays.fill(slotLastUsedFrame, 0L);
        Arrays.fill(slotVisibilityMasks, SectionVisibilityBuilder.ALL_VISIBLE);
        minResidentY = Integer.MAX_VALUE;
        maxResidentY = Integer.MIN_VALUE;
        yBoundsDirty = false;
        mutationVersion++;
        sectionSlotAllocator.reset();
        voxelQuadAllocator.reset();
        generalQuadAllocator.reset();
    }

    @Override
    public void close() {
        reset();
        backend.destroyAll();
    }
}
