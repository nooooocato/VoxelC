package dev.voxelc.core.arena;

import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.util.ArrayList;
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
public final class VmaRegionArena implements ResidentSectionSource, AutoCloseable {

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

    private enum EvictionPoolKind {
        SECTION_SLOT,
        VOXEL_QUADS,
        GENERAL_QUADS
    }

    private static final int MAX_EVICTIONS_PER_ALLOC = 128;
    private static final long HIGH_WATER_PERCENT = 92L;

    private final ArenaPoolBackend backend;
    private final int maxResidentSections;
    private final RegionArenaAllocator sectionSlotAllocator;
    private final RegionArenaAllocator voxelQuadAllocator;
    private final RegionArenaAllocator generalQuadAllocator;
    private final ArenaResidentTracker tracker;
    private final ArenaSectionPoolWriter poolWriter;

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
        this.tracker = new ArenaResidentTracker(maxSections);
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
        int voxelSlices = sliceCountFor(payload.voxelQuadCount());
        int generalSlices = sliceCountFor(payload.generalQuadCount());
        int totalSlices = Math.max(1, Math.max(voxelSlices, generalSlices));

        ResidentSection existing = tracker.get(key);
        int[] existingCont = existing != null ? tracker.continuationSlots(existing.sectionSlot()) : new int[0];
        int sectionSlot;
        if (existing != null) {
            sectionSlot = existing.sectionSlot();
            voxelQuadAllocator.free(existing.voxelQuadOffset(), existing.voxelQuadCount());
            generalQuadAllocator.free(existing.generalQuadOffset(), existing.generalQuadCount());
            for (int cs : existingCont) {
                sectionSlotAllocator.free(cs, 1);
                poolWriter.zeroSectionMetaSlot(cs);
            }
        } else {
            if (isAboveHighWater() && !incomingInFrustum && incomingDist > 2) {
                return null;
            }
            sectionSlot = allocatePoolWithEviction(
                    EvictionPoolKind.SECTION_SLOT, 1, key,
                    incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
            if (sectionSlot < 0 || sectionSlot >= maxResidentSections) {
                return null;
            }
        }

        int[] contSlots = totalSlices > 1 ? new int[totalSlices - 1] : null;
        if (contSlots != null) {
            for (int i = 0; i < contSlots.length; i++) {
                int cs = allocatePoolWithEviction(
                        EvictionPoolKind.SECTION_SLOT, 1, key,
                        incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
                if (cs < 0 || cs >= maxResidentSections) {
                    for (int j = 0; j < i; j++) {
                        sectionSlotAllocator.free(contSlots[j], 1);
                    }
                    rollbackSlotOnFailure(existing, key, sectionSlot);
                    return null;
                }
                contSlots[i] = cs;
            }
        }

        int voxelOffset = allocatePoolWithEviction(
                EvictionPoolKind.VOXEL_QUADS, payload.voxelQuadCount(), key,
                incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
        if (voxelOffset < 0) {
            freeContSlots(contSlots);
            rollbackSlotOnFailure(existing, key, sectionSlot);
            return null;
        }

        int generalOffset = allocatePoolWithEviction(
                EvictionPoolKind.GENERAL_QUADS, payload.generalQuadCount(), key,
                incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
        if (generalOffset < 0) {
            voxelQuadAllocator.free(voxelOffset, payload.voxelQuadCount());
            freeContSlots(contSlots);
            rollbackSlotOnFailure(existing, key, sectionSlot);
            return null;
        }

        poolWriter.writeSectionDataPools(
                sectionSlot,
                voxelOffset, payload.voxelQuadCount(), payload.voxelQuads(),
                generalOffset, payload.generalQuadCount(), payload.generalQuads(), payload.generalLodSidecars(),
                payload.lightGrid(), payload.biomePalette());

        int worldFrame16 = resolveWorldFrame16(payload.frameIndex());
        int packedStamps = SectionMetaLayout.packModifyStamps(worldFrame16, worldFrame16);
        boolean hasBiomePalette = payload.biomePalette() != null && payload.biomePalette().remaining() > 0;
        int biomePaletteSlot = hasBiomePalette ? sectionSlot : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
        SectionMetaLayout.Stream1Bounds safeBounds =
                totalSlices == 1 && payload.stream1Bounds() != null
                        ? payload.stream1Bounds()
                        : SectionMetaLayout.Stream1Bounds.EMPTY;
        SectionMetaLayout.Stream0LayoutHints safeHints =
                voxelSlices <= 1 && payload.stream0Hints() != null
                        ? payload.stream0Hints()
                        : SectionMetaLayout.Stream0LayoutHints.EMPTY;
        int uniformBlock = safeHints.uniformLight() ? (safeHints.uniformLightByte() & 0xF) : 0;
        int uniformSky = safeHints.uniformLight() ? ((safeHints.uniformLightByte() >>> 4) & 0xF) : 0;
        int uniformLightAndBiome = SectionMetaLayout.packUniformLightAndBiomeSlot(
                uniformBlock, uniformSky, biomePaletteSlot);

        int slice0VoxelCount = Math.min(payload.voxelQuadCount(), SectionMetaLayout.MAX_QUADS_PER_SLICE);
        int slice0GeneralCount = Math.min(payload.generalQuadCount(), SectionMetaLayout.MAX_QUADS_PER_SLICE);
        int slice0Flags = SectionMetaLayout.packLodAndFlags(
                payload.lodLevel(), true, payload.hasTranslucent(), safeBounds.valid(),
                safeHints.uniformLight(), false, payload.fadePhase8(), payload.fadeIn());
        SectionMetaLayout.SectionMeta primaryMeta = new SectionMetaLayout.SectionMeta(
                key.sx(), key.sy(), key.sz(),
                voxelOffset, slice0VoxelCount,
                generalOffset, slice0GeneralCount,
                packedStamps, slice0Flags, sectionSlot,
                safeBounds.boundsLow(), safeBounds.boundsHigh(),
                safeHints.voxelDirEnd01(), safeHints.voxelDirEnd23(), safeHints.voxelDirEnd45(),
                uniformLightAndBiome);
        poolWriter.writeSectionMeta(sectionSlot, primaryMeta);

        SectionMetaLayout.SectionMeta[] contMetas = null;
        if (contSlots != null) {
            contMetas = new SectionMetaLayout.SectionMeta[contSlots.length];
            int contFlags = SectionMetaLayout.packLodAndFlags(
                    payload.lodLevel(), true, payload.hasTranslucent(), false,
                    safeHints.uniformLight(), true, payload.fadePhase8(), payload.fadeIn());
            for (int s = 0; s < contSlots.length; s++) {
                int sliceIdx = s + 1;
                int vStart = sliceIdx * SectionMetaLayout.MAX_QUADS_PER_SLICE;
                int vCount = Math.max(0, Math.min(payload.voxelQuadCount() - vStart, SectionMetaLayout.MAX_QUADS_PER_SLICE));
                int gStart = sliceIdx * SectionMetaLayout.MAX_QUADS_PER_SLICE;
                int gCount = Math.max(0, Math.min(payload.generalQuadCount() - gStart, SectionMetaLayout.MAX_QUADS_PER_SLICE));
                SectionMetaLayout.SectionMeta cm = new SectionMetaLayout.SectionMeta(
                        key.sx(), key.sy(), key.sz(),
                        vCount > 0 ? voxelOffset + vStart : 0, vCount,
                        gCount > 0 ? generalOffset + gStart : 0, gCount,
                        packedStamps, contFlags, sectionSlot,
                        0, 0, 0, 0, 0, uniformLightAndBiome);
                contMetas[s] = cm;
                poolWriter.writeSectionMeta(contSlots[s], cm);
            }
        }

        ResidentSection updated = new ResidentSection(
                key, sectionSlot, voxelOffset, payload.voxelQuadCount(),
                generalOffset, payload.generalQuadCount(), payload.frameIndex());
        tracker.recordUpload(key, updated, primaryMeta, contSlots, contMetas,
                payload.frameIndex(), payload.visibilityMask());
        return updated;
    }

    /**
     * Updates only {@code LightGrid} and {@code SectionMeta.+28 lightModifyFrame16} (plus uniform-light
     * flag/byte) for {@code key} across Slice 0 and all continuation slices, preserving {@code geoModifyFrame16}
     * and 24-bit {@code biomePaletteSlot}.
     */
    public boolean updateSectionLighting(
            SectionKey key,
            ByteBuffer lightGrid,
            SectionMetaLayout.LightUniformity uniformity,
            long frameIndex) {
        Objects.requireNonNull(key, "key");
        ResidentSection existing = tracker.get(key);
        if (existing == null) {
            return false;
        }
        int primarySlot = existing.sectionSlot();
        poolWriter.writeLightGrid(primarySlot, lightGrid);
        int lightFrame16 = resolveWorldFrame16(frameIndex);
        boolean isUniform = uniformity != null && uniformity.uniform();
        int lightByte = isUniform ? (uniformity.packedLightByte() & 0xFF) : 0;

        stampLightingOnSlot(primarySlot, lightFrame16, isUniform, lightByte, frameIndex);
        for (int cs : tracker.continuationSlots(primarySlot)) {
            stampLightingOnSlot(cs, lightFrame16, isUniform, lightByte, frameIndex);
        }
        return true;
    }

    /** Returns any continuation {@code ownerSlot}s attached to {@code primarySlot} (empty for 1:1 sections). */
    public int[] continuationSlots(int primarySlot) {
        return tracker.continuationSlots(primarySlot);
    }

    private void stampLightingOnSlot(
            int slot, int lightFrame16, boolean isUniform, int lightByte, long frameIndex) {
        SectionMetaLayout.SectionMeta prev = tracker.metaAtSlot(slot);
        if (prev == null) {
            return;
        }
        int nextStamps = SectionMetaLayout.withLightModifyFrame16(prev.packedModifyStamps(), lightFrame16);
        int nextFlags = isUniform
                ? (prev.lodAndFlags() | SectionMetaLayout.FLAG_UNIFORM_LIGHT)
                : (prev.lodAndFlags() & ~SectionMetaLayout.FLAG_UNIFORM_LIGHT);
        int nextUniformAndBiome = SectionMetaLayout.withUniformLightByte(
                prev.uniformLightAndReserved(), isUniform ? lightByte : 0);
        SectionMetaLayout.SectionMeta updated = new SectionMetaLayout.SectionMeta(
                prev.sectionX(), prev.sectionY(), prev.sectionZ(),
                prev.voxelQuadOffset(), prev.voxelQuadCount(),
                prev.generalQuadOffset(), prev.generalQuadCount(),
                nextStamps, nextFlags, prev.lightGridSlot(),
                prev.stream1BoundsLow(), prev.stream1BoundsHigh(),
                prev.voxelDirEnd01(), prev.voxelDirEnd23(), prev.voxelDirEnd45(),
                nextUniformAndBiome);
        poolWriter.writeSectionMeta(slot, updated);
        tracker.updateSlotMeta(slot, updated, frameIndex);
    }

    private int resolveWorldFrame16(long frameIndex) {
        int backendFrame16 = backend.currentWorldFrame16();
        return backendFrame16 >= 0 ? (backendFrame16 & 0xFFFF) : (int) (frameIndex & 0xFFFFL);
    }

    private static int sliceCountFor(int quadCount) {
        return quadCount <= 0 ? 0 : (quadCount + SectionMetaLayout.MAX_QUADS_PER_SLICE - 1)
                / SectionMetaLayout.MAX_QUADS_PER_SLICE;
    }

    private void freeContSlots(int[] contSlots) {
        if (contSlots != null) {
            for (int cs : contSlots) {
                sectionSlotAllocator.free(cs, 1);
            }
        }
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

    private boolean isAboveHighWater() {
        return (long) tracker.size() * 100L > (long) maxResidentSections * HIGH_WATER_PERCENT;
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
                new ArrayList<>(Math.min(tracker.size(), 1024));
        ToIntFunction<ResidentSection> contributionFn = switch (poolKind) {
            case SECTION_SLOT -> _ -> 1;
            case VOXEL_QUADS -> ResidentSection::voxelQuadCount;
            case GENERAL_QUADS -> ResidentSection::generalQuadCount;
        };
        long totalEvictableSlots = tracker.collectEvictionCandidates(
                contributionFn, protectedKey, incomingInFrustum, incomingDist,
                inFrustumFn, chebyshevDistFn, candidates);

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

    /** Evicts a resident section, freeing its quad and section slots and zeroing its 64B {@code SectionMeta}. */
    public boolean evictSection(SectionKey key) {
        return evictSectionAndMeasurePool(key, null) >= 0;
    }

    private int evictSectionAndMeasurePool(SectionKey key, EvictionPoolKind measuredPool) {
        ResidentSection existing = tracker.get(key);
        if (existing == null) {
            return -1;
        }
        int[] contSlots = tracker.continuationSlots(existing.sectionSlot());
        ResidentSection removed = tracker.removeResident(key);
        if (removed == null) {
            return -1;
        }
        int voxelMerged = voxelQuadAllocator.freeAndMergedLength(
                removed.voxelQuadOffset(), removed.voxelQuadCount());
        int generalMerged = generalQuadAllocator.freeAndMergedLength(
                removed.generalQuadOffset(), removed.generalQuadCount());
        int slotMerged = sectionSlotAllocator.freeAndMergedLength(removed.sectionSlot(), 1);
        poolWriter.zeroSectionMetaSlot(removed.sectionSlot());
        for (int cs : contSlots) {
            slotMerged = Math.max(slotMerged, sectionSlotAllocator.freeAndMergedLength(cs, 1));
            poolWriter.zeroSectionMetaSlot(cs);
        }

        if (measuredPool == null) {
            return 0;
        }
        return switch (measuredPool) {
            case SECTION_SLOT -> slotMerged;
            case VOXEL_QUADS -> voxelMerged;
            case GENERAL_QUADS -> generalMerged;
        };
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

    /** Returns the resident section descriptor at {@code ownerSlot}, or {@code null}. */
    public ResidentSection residentAtSlot(int ownerSlot) {
        return tracker.residentAtSlot(ownerSlot);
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
            for (int cs : tracker.continuationSlots(sec.sectionSlot())) {
                poolWriter.zeroSectionMetaSlot(cs);
            }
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
