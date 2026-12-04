package dev.voxelc.core.arena;

import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Persistent VMA Region Arena managing static Stream 0/1 geometry, per-section auxiliary pools,
 * residency eviction, and hard 14-bit {@code MAX_RESIDENT_SECTIONS = 16,384} enforcement (Spec 2.8 &amp; 4.2).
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

    private final ArenaPoolBackend backend;
    private final int maxResidentSections;
    private final RegionArenaAllocator sectionSlotAllocator;
    private final RegionArenaAllocator voxelQuadAllocator;
    private final RegionArenaAllocator generalQuadAllocator;
    private final ArenaResidentTracker tracker = new ArenaResidentTracker();
    private final ArenaSectionPoolWriter poolWriter;
    private boolean occupancyBitmapEnabled;

    /** Initializes all VMA Arena pools via {@code backend}. */
    public VmaRegionArena(ArenaPoolBackend backend, int quadCapacity, int maxSections) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.poolWriter = new ArenaSectionPoolWriter(this.backend);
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
    }

    /** Uploads or re-uploads a compiled section described by {@link SectionUploadPayload}. */
    public ResidentSection uploadSection(SectionUploadPayload payload) {
        Objects.requireNonNull(payload, "payload");
        SectionKey key = payload.key();
        if (payload.voxelQuadCount() > voxelQuadAllocator.capacity()
                || payload.generalQuadCount() > generalQuadAllocator.capacity()) {
            return null;
        }
        boolean incomingInFrustum = payload.inFrustumFn().test(key);
        int incomingDist = payload.chebyshevDistFn().applyAsInt(key);
        ResidentSection existing = tracker.get(key);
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
                    ArenaPoolEvictionSupport.EvictionPoolKind.SECTION_SLOT, 1, key,
                    incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
            if (sectionSlot < 0 || sectionSlot >= PrimId.MAX_RESIDENT_SECTIONS) {
                return null;
            }
        }

        int voxelOffset = allocatePoolWithEviction(
                ArenaPoolEvictionSupport.EvictionPoolKind.VOXEL_QUADS, payload.voxelQuadCount(), key,
                incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
        if (voxelOffset < 0) {
            rollbackSlotOnFailure(existing, key, sectionSlot);
            return null;
        }

        int generalOffset = allocatePoolWithEviction(
                ArenaPoolEvictionSupport.EvictionPoolKind.GENERAL_QUADS, payload.generalQuadCount(), key,
                incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
        if (generalOffset < 0) {
            voxelQuadAllocator.free(voxelOffset, payload.voxelQuadCount());
            rollbackSlotOnFailure(existing, key, sectionSlot);
            return null;
        }

        poolWriter.writeSectionBuffersAndMeta(
                key, sectionSlot,
                voxelOffset, payload.voxelQuadCount(), payload.voxelQuads(),
                generalOffset, payload.generalQuadCount(), payload.generalQuads(), payload.generalLodSidecars(),
                occupancyBitmapEnabled, payload.occupancy(), payload.lightGrid(), payload.biomePalette(),
                payload.hasTranslucent(), payload.stream1Bounds(), payload.stream0Hints());

        ResidentSection updated = new ResidentSection(
                key, sectionSlot, voxelOffset, payload.voxelQuadCount(),
                generalOffset, payload.generalQuadCount(), payload.frameIndex());
        tracker.recordUpload(key, updated, payload.frameIndex(), payload.visibilityMask());
        return updated;
    }

    private void rollbackSlotOnFailure(ResidentSection existing, SectionKey key, int sectionSlot) {
        if (existing == null) {
            sectionSlotAllocator.free(sectionSlot, 1);
        } else {
            tracker.clearSlotMetadata(key, sectionSlot);
            sectionSlotAllocator.free(sectionSlot, 1);
            poolWriter.zeroSectionMetaSlot(sectionSlot);
        }
    }

    // ---- Transitional @Deprecated(forRemoval = true) forwarding shims for voxelc-adapter until Track E ----

    /** @deprecated Use {@link #uploadSection(SectionUploadPayload)}. */
    @Deprecated(forRemoval = true)
    public ResidentSection uploadSection(
            SectionKey key, ByteBuffer voxelQuads, int voxelQuadCount, ByteBuffer generalQuads,
            int generalQuadCount, ByteBuffer occupancy, ByteBuffer lightGrid, ByteBuffer biomePalette,
            boolean hasTranslucent, long frameIndex, Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn) {
        return uploadSection(new SectionUploadPayload(
                key, voxelQuads, voxelQuadCount, generalQuads, null, generalQuadCount,
                occupancy, lightGrid, biomePalette, hasTranslucent, frameIndex, inFrustumFn, chebyshevDistFn,
                SectionVisibilityBuilder.ALL_VISIBLE, SectionMetaLayout.Stream1Bounds.EMPTY,
                SectionMetaLayout.Stream0LayoutHints.EMPTY));
    }

    /** @deprecated Use {@link #uploadSection(SectionUploadPayload)}. */
    @Deprecated(forRemoval = true)
    public ResidentSection uploadSection(
            SectionKey key, ByteBuffer voxelQuads, int voxelQuadCount, ByteBuffer generalQuads,
            int generalQuadCount, ByteBuffer occupancy, ByteBuffer lightGrid, ByteBuffer biomePalette,
            boolean hasTranslucent, long frameIndex, Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn, short visibilityMask) {
        return uploadSection(new SectionUploadPayload(
                key, voxelQuads, voxelQuadCount, generalQuads, null, generalQuadCount,
                occupancy, lightGrid, biomePalette, hasTranslucent, frameIndex, inFrustumFn, chebyshevDistFn,
                visibilityMask, SectionMetaLayout.Stream1Bounds.EMPTY,
                SectionMetaLayout.Stream0LayoutHints.EMPTY));
    }

    /** @deprecated Use {@link #uploadSection(SectionUploadPayload)}. */
    @Deprecated(forRemoval = true)
    public ResidentSection uploadSection(
            SectionKey key, ByteBuffer voxelQuads, int voxelQuadCount, ByteBuffer generalQuads,
            int generalQuadCount, ByteBuffer occupancy, ByteBuffer lightGrid, ByteBuffer biomePalette,
            boolean hasTranslucent, long frameIndex, Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn, short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds) {
        return uploadSection(new SectionUploadPayload(
                key, voxelQuads, voxelQuadCount, generalQuads, null, generalQuadCount,
                occupancy, lightGrid, biomePalette, hasTranslucent, frameIndex, inFrustumFn, chebyshevDistFn,
                visibilityMask, stream1Bounds, SectionMetaLayout.Stream0LayoutHints.EMPTY));
    }

    /** @deprecated Use {@link #uploadSection(SectionUploadPayload)}. */
    @Deprecated(forRemoval = true)
    public ResidentSection uploadSection(
            SectionKey key, ByteBuffer voxelQuads, int voxelQuadCount, ByteBuffer generalQuads,
            int generalQuadCount, ByteBuffer occupancy, ByteBuffer lightGrid, ByteBuffer biomePalette,
            boolean hasTranslucent, long frameIndex, Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn, short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds, SectionMetaLayout.Stream0LayoutHints stream0Hints) {
        return uploadSection(new SectionUploadPayload(
                key, voxelQuads, voxelQuadCount, generalQuads, null, generalQuadCount,
                occupancy, lightGrid, biomePalette, hasTranslucent, frameIndex, inFrustumFn, chebyshevDistFn,
                visibilityMask, stream1Bounds, stream0Hints));
    }

    /** @deprecated Use {@link #uploadSection(SectionUploadPayload)}. */
    @Deprecated(forRemoval = true)
    public ResidentSection uploadSection(
            SectionKey key, ByteBuffer voxelQuads, int voxelQuadCount, ByteBuffer generalQuads,
            ByteBuffer generalLodSidecars, int generalQuadCount, ByteBuffer occupancy, ByteBuffer lightGrid,
            ByteBuffer biomePalette, boolean hasTranslucent, long frameIndex, Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn, short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds, SectionMetaLayout.Stream0LayoutHints stream0Hints) {
        return uploadSection(new SectionUploadPayload(
                key, voxelQuads, voxelQuadCount, generalQuads, generalLodSidecars, generalQuadCount,
                occupancy, lightGrid, biomePalette, hasTranslucent, frameIndex, inFrustumFn, chebyshevDistFn,
                visibilityMask, stream1Bounds, stream0Hints));
    }

    /** Records a 0-quad section without consuming any GPU {@code sectionSlot} or PCIe upload bandwidth. */
    public void recordEmptySection(SectionKey key, short visibilityMask) {
        Objects.requireNonNull(key, "key");
        if (tracker.containsKey(key)) {
            evictSection(key);
        }
        tracker.recordEmptyMask(key, visibilityMask);
    }

    /** Returns the CPU-only 15-bit visibility mask for a 0-quad opaque section, or {@code -1}. */
    public int emptySectionVisibilityMask(int sx, int sy, int sz) {
        return tracker.emptySectionVisibilityMask(sx, sy, sz);
    }

    /** Returns the number of 0-quad opaque occluder sections tracked on CPU. */
    public int opaqueEmptyCount() {
        return tracker.opaqueEmptyCount();
    }

    /** Returns whether {@code OCCUPANCY_BITMAP} uploads are currently enabled (FR-3). */
    public boolean isOccupancyBitmapEnabled() {
        return occupancyBitmapEnabled;
    }

    /** Enables or disables {@code OCCUPANCY_BITMAP} uploads. */
    public void setOccupancyBitmapEnabled(boolean enabled) {
        this.occupancyBitmapEnabled = enabled;
    }

    private boolean isAboveHighWater() {
        return (long) tracker.size() * 100L > (long) maxResidentSections * HIGH_WATER_PERCENT;
    }

    /** @return configured maximum resident section capacity. */
    public int maxResidentSections() {
        return maxResidentSections;
    }

    private int allocatePoolWithEviction(
            ArenaPoolEvictionSupport.EvictionPoolKind poolKind,
            int requestedCount,
            SectionKey protectedKey,
            boolean incomingInFrustum,
            int incomingDist,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn
    ) {
        return ArenaPoolEvictionSupport.allocatePoolWithEviction(
                poolKind, requestedCount, protectedKey, incomingInFrustum, incomingDist,
                inFrustumFn, chebyshevDistFn, sectionSlotAllocator, voxelQuadAllocator,
                generalQuadAllocator, tracker, poolWriter);
    }

    /** Evicts a resident section, freeing its quad and section slots and zeroing its 64B {@code SectionMeta}. */
    public boolean evictSection(SectionKey key) {
        return ArenaPoolEvictionSupport.evictSectionAndMeasurePool(
                key, null, sectionSlotAllocator, voxelQuadAllocator,
                generalQuadAllocator, tracker, poolWriter) >= 0;
    }

    /** Evicts all resident sections failing the Spec 4.2 retention policy. */
    public int evictOutOfRetention(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn
    ) {
        return evictAll(tracker.collectOutOfRetentionKeys(
                maxFrustumDist, outOfFrustumRetentionDist, inFrustumFn, chebyshevDistFn));
    }

    /** Refreshes {@code lastUsedFrame} for the given active section slots without mutating GPU buffers. */
    public void touchSectionSlots(int[] slots, int count, long frameIndex) {
        tracker.touchSectionSlots(slots, count, frameIndex);
    }

    /** Returns the last frame index at which {@code slot} was touched or uploaded. */
    public long slotLastUsedFrame(int slot) {
        return tracker.slotLastUsedFrame(slot);
    }

    /** Returns a monotonic counter incremented on section upload, eviction, or reset. */
    public long mutationVersion() {
        return tracker.mutationVersion();
    }

    /** Two-tier distance eviction with out-of-frustum grace window and shader-pack retention floor. */
    public int evictOutOfRetentionWithGrace(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn
    ) {
        return evictAll(tracker.collectOutOfRetentionWithGraceKeys(
                maxFrustumDist, outOfFrustumRetentionDist, minRetentionFloorDist,
                currentFrame, outOfFrustumGraceFrames, inFrustumFn, chebyshevDistFn));
    }

    /** @return exclusive upper bound of active section slots. */
    public int activeSectionSlotBound() {
        return sectionSlotAllocator.activeBound();
    }

    /** Returns whether section {@code (sx, sy, sz)} is currently resident (zero allocation). */
    public boolean containsSection(int sx, int sy, int sz) {
        return tracker.containsSection(sx, sy, sz);
    }

    /** Returns the resident {@code sectionSlot} for {@code (sx, sy, sz)}, or {@code -1}. */
    public int findSectionSlot(int sx, int sy, int sz) {
        return tracker.findSectionSlot(sx, sy, sz);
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

    /** Returns the CPU-side 15-bit 6-face visibility mask for {@code slot}. */
    public short visibilityMask(int slot) {
        return tracker.visibilityMask(slot);
    }

    /** @return minimum section Y coordinate among currently resident sections. */
    public int minResidentY() {
        return tracker.minResidentY(sectionSlotAllocator.activeBound());
    }

    /** @return maximum section Y coordinate among currently resident sections. */
    public int maxResidentY() {
        return tracker.maxResidentY(sectionSlotAllocator.activeBound());
    }

    /** @return count of currently resident sections. */
    public int residentCount() {
        return tracker.size();
    }

    /** Looks up a resident section by key. */
    public Optional<ResidentSection> findSection(SectionKey key) {
        return tracker.findSection(key);
    }

    @Override
    public boolean isActive(int slot) {
        return tracker.isActive(slot);
    }

    @Override
    public int sectionX(int slot) {
        return tracker.sectionX(slot);
    }

    @Override
    public int sectionY(int slot) {
        return tracker.sectionY(slot);
    }

    @Override
    public int sectionZ(int slot) {
        return tracker.sectionZ(slot);
    }

    /** Evicts all resident sections belonging to chunk column {@code (chunkX, chunkZ)}. */
    public int evictChunkColumn(int chunkX, int chunkZ) {
        return evictAll(tracker.collectChunkColumnKeys(chunkX, chunkZ));
    }

    private int evictAll(List<SectionKey> toEvict) {
        for (SectionKey key : toEvict) {
            evictSection(key);
        }
        return toEvict.size();
    }

    /** Clears all resident state, zeroes active GPU SectionMeta entries, and resets allocators. */
    public void reset() {
        for (ResidentSection sec : tracker.values()) {
            poolWriter.zeroSectionMetaSlot(sec.sectionSlot());
        }
        tracker.clear();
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
