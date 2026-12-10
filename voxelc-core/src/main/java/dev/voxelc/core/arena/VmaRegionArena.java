package dev.voxelc.core.arena;

import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Persistent VMA Region Arena managing static Stream 0/1 geometry, per-section auxiliary pools,
 * residency eviction, and configurable {@code MAX_RESIDENT_SECTIONS} (up to 18-bit {@code 262,144}
 * via {@link VmaBufferFactory.ArenaCapacityConfig}).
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
        GENERAL_QUADS,
        LIGHT_GRID_SLOT,
        BIOME_PALETTE_SLOT
    }

    private static final EvictionPoolKind[] EVICTION_POOLS = EvictionPoolKind.values();
    private static final int MAX_EVICTIONS_PER_ALLOC = 128;
    /** Schmidt-trigger high-water threshold (85%): pauses new non-urgent uploads until pressure drops to 75%. */
    public static final double PRESSURE_HIGH_WATER = 0.85;
    /** Schmidt-trigger low-water threshold (75%): resumes admission and readmits {@code STATE_PRESSURE_EVICTED} sections. */
    public static final double PRESSURE_LOW_WATER = 0.75;
    /** Minimum idle frames before an out-of-frustum section becomes eligible for pressure eviction (3s at 60 FPS). */
    public static final long HOT_SECTION_PROTECTION_FRAMES = 180L;
    private static final int NO_LIGHT_GRID_SLOT = 0xFFFFFFFF;

    private final ArenaPoolBackend backend;
    private final int maxResidentSections;
    private final BitsetSlotAllocator sectionSlotAllocator;
    private final SizeClassSlabAllocator voxelQuadAllocator;
    private final SizeClassSlabAllocator generalQuadAllocator;
    private final BitsetSlotAllocator lightGridSlotAllocator;
    private final BitsetSlotAllocator biomePaletteSlotAllocator;
    private final ArenaResidentTracker tracker;
    private final ArenaSectionPoolWriter poolWriter;
    private final DeferredArenaFreeRing deferredFreeRing = new DeferredArenaFreeRing();
    private final int[] clockVictimScratch = new int[MAX_EVICTIONS_PER_ALLOC];
    private java.util.function.Consumer<SectionKey> evictionListener;
    private long currentFrameIndex;
    private int pausedPoolsMask;
    private int logicalVoxelQuads;
    private int logicalGeneralQuads;

    /** Initializes all VMA Arena pools via {@code backend} with coupled legacy capacities. */
    public VmaRegionArena(ArenaPoolBackend backend, int quadCapacity, int maxSections) {
        this(backend, validatedLegacyConfig(quadCapacity, maxSections));
    }

    private static VmaBufferFactory.ArenaCapacityConfig validatedLegacyConfig(int quadCapacity, int maxSections) {
        if (maxSections < 1 || maxSections > PrimId.MAX_RESIDENT_SECTIONS) {
            throw new IllegalArgumentException(
                    "maxSections must be in [1, " + PrimId.MAX_RESIDENT_SECTIONS + "], got " + maxSections);
        }
        return new VmaBufferFactory.ArenaCapacityConfig(
                quadCapacity,
                VmaBufferFactory.staticGeneralQuadCapacity(quadCapacity),
                maxSections,
                maxSections,
                maxSections);
    }

    /** Initializes Arena V3 with decoupled Stream-0/1/Section/LightGrid/BiomePalette capacities and O(1) buddy slabs. */
    public VmaRegionArena(ArenaPoolBackend backend, VmaBufferFactory.ArenaCapacityConfig cfg) {
        this.backend = Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(cfg, "cfg");
        this.poolWriter = new ArenaSectionPoolWriter(this.backend);
        this.maxResidentSections = cfg.maxSectionSlots();
        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> specs =
                VmaBufferFactory.createDecoupledArenaPoolSpecs(cfg);
        for (VmaBufferFactory.PoolSpec spec : specs.values()) {
            backend.allocatePool(spec.pool(), spec.byteSize(), spec.usageFlags());
        }
        this.tracker = new ArenaResidentTracker(cfg.maxSectionSlots());
        this.sectionSlotAllocator = new BitsetSlotAllocator(cfg.maxSectionSlots());
        this.voxelQuadAllocator = new SizeClassSlabAllocator(cfg.voxelQuadCapacity());
        this.generalQuadAllocator = new SizeClassSlabAllocator(cfg.generalQuadCapacity());
        this.lightGridSlotAllocator = new BitsetSlotAllocator(cfg.maxLightGridSlots());
        this.biomePaletteSlotAllocator = new BitsetSlotAllocator(cfg.maxBiomePaletteSlots());
    }

    /**
     * Uploads or COW-reuploads a compiled section described by {@link SectionUploadPayload}.
     *
     * <p>Updating an existing section allocates a fresh {@code ownerSlot}, geometry slabs,
     * {@code LightGrid}, and {@code BiomePalette}, atomically swaps CPU residency, and defers
     * freeing the replaced bundle to {@code frameIndex + 3} via {@link DeferredArenaFreeRing}.
     */
    public ResidentSection uploadSection(SectionUploadPayload payload) {
        Objects.requireNonNull(payload, "payload");
        drainDeferredFrees(payload.frameIndex());

        SectionKey key = payload.key();
        if (payload.voxelQuadCount() > voxelQuadAllocator.capacity()
                || payload.generalQuadCount() > generalQuadAllocator.capacity()) {
            return null;
        }
        boolean incomingInFrustum = payload.inFrustumFn().test(key);
        int incomingDist = payload.chebyshevDistFn().applyAsInt(key);
        int incomingLod = payload.lodLevel();
        int voxelSlices = sliceCountFor(payload.voxelQuadCount());
        int generalSlices = sliceCountFor(payload.generalQuadCount());
        int totalSlices = Math.max(1, Math.max(voxelSlices, generalSlices));
        boolean needsLightGrid = incomingLod == 0
                && payload.lightGrid() != null && payload.lightGrid().remaining() > 0;
        boolean needsBiomePalette = payload.biomePalette() != null && payload.biomePalette().remaining() > 0;

        int existingSlot = tracker.findSectionSlot(key.sx(), key.sy(), key.sz());
        if (existingSlot < 0 && incomingDist > 2
                && isRequestedPoolAdmissionPaused(
                        payload.voxelQuadCount() > 0, payload.generalQuadCount() > 0,
                        needsLightGrid, needsBiomePalette)
                && (!incomingInFrustum || incomingLod > 0)) {
            return null;
        }

        int sectionSlot = allocatePoolWithEviction(
                EvictionPoolKind.SECTION_SLOT, 1, key, incomingLod,
                incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
        if (sectionSlot < 0 || sectionSlot >= maxResidentSections) {
            return null;
        }

        int lightGridSlot = NO_LIGHT_GRID_SLOT;
        if (needsLightGrid) {
            lightGridSlot = allocatePoolWithEviction(
                    EvictionPoolKind.LIGHT_GRID_SLOT, 1, key, incomingLod,
                    incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
            if (lightGridSlot < 0) {
                sectionSlotAllocator.freeOne(sectionSlot);
                return null;
            }
        }

        int biomePaletteSlot = SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
        if (needsBiomePalette) {
            biomePaletteSlot = allocatePoolWithEviction(
                    EvictionPoolKind.BIOME_PALETTE_SLOT, 1, key, incomingLod,
                    incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
            if (biomePaletteSlot < 0) {
                releaseAllocatedAux(lightGridSlot, SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);
                sectionSlotAllocator.freeOne(sectionSlot);
                return null;
            }
        }

        int[] contSlots = totalSlices > 1 ? new int[totalSlices - 1] : null;
        if (contSlots != null) {
            for (int i = 0; i < contSlots.length; i++) {
                int cs = allocatePoolWithEviction(
                        EvictionPoolKind.SECTION_SLOT, 1, key, incomingLod,
                        incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
                if (cs < 0 || cs >= maxResidentSections) {
                    for (int j = 0; j < i; j++) {
                        sectionSlotAllocator.freeOne(contSlots[j]);
                    }
                    releaseAllocatedAux(lightGridSlot, biomePaletteSlot);
                    sectionSlotAllocator.freeOne(sectionSlot);
                    return null;
                }
                contSlots[i] = cs;
            }
        }

        int voxelOffset = allocatePoolWithEviction(
                EvictionPoolKind.VOXEL_QUADS, payload.voxelQuadCount(), key, incomingLod,
                incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
        if (voxelOffset < 0) {
            freeContSlots(contSlots);
            releaseAllocatedAux(lightGridSlot, biomePaletteSlot);
            sectionSlotAllocator.freeOne(sectionSlot);
            return null;
        }

        int generalOffset = allocatePoolWithEviction(
                EvictionPoolKind.GENERAL_QUADS, payload.generalQuadCount(), key, incomingLod,
                incomingInFrustum, incomingDist, payload.inFrustumFn(), payload.chebyshevDistFn());
        if (generalOffset < 0) {
            voxelQuadAllocator.free(voxelOffset, payload.voxelQuadCount());
            freeContSlots(contSlots);
            releaseAllocatedAux(lightGridSlot, biomePaletteSlot);
            sectionSlotAllocator.freeOne(sectionSlot);
            return null;
        }

        int prevSlot = tracker.findSectionSlot(key.sx(), key.sy(), key.sz());
        SectionMetaLayout.SectionMeta existingMeta = prevSlot >= 0 ? tracker.metaAtSlot(prevSlot) : null;
        int prevLightGridSlot = existingMeta != null ? existingMeta.lightGridSlot() : NO_LIGHT_GRID_SLOT;
        int prevBiomeSlot = existingMeta != null
                ? SectionMetaLayout.unpackBiomePaletteSlot(existingMeta.uniformLightAndReserved())
                : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
        int[] existingCont = prevSlot >= 0 ? tracker.continuationSlots(prevSlot) : null;
        int prevVoxelOffset = prevSlot >= 0 ? tracker.voxelOffsetAt(prevSlot) : 0;
        int prevVoxelCount = prevSlot >= 0 ? tracker.voxelCountAt(prevSlot) : 0;
        int prevGeneralOffset = prevSlot >= 0 ? tracker.generalOffsetAt(prevSlot) : 0;
        int prevGeneralCount = prevSlot >= 0 ? tracker.generalCountAt(prevSlot) : 0;

        poolWriter.writeSectionDataPools(
                lightGridSlot, biomePaletteSlot,
                voxelOffset, payload.voxelQuadCount(), payload.voxelQuads(),
                generalOffset, payload.generalQuadCount(), payload.generalQuads(), payload.generalLodSidecars(),
                payload.lightGrid(), payload.biomePalette());

        int worldFrame16 = resolveWorldFrame16(payload.frameIndex());
        int packedStamps = SectionMetaLayout.packModifyStamps(worldFrame16, worldFrame16);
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
                packedStamps, slice0Flags, lightGridSlot,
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
                        packedStamps, contFlags, lightGridSlot,
                        0, 0, 0, 0, 0, uniformLightAndBiome);
                contMetas[s] = cm;
                poolWriter.writeSectionMeta(contSlots[s], cm);
            }
        }

        ResidentSection updated = new ResidentSection(
                key, sectionSlot, voxelOffset, payload.voxelQuadCount(),
                generalOffset, payload.generalQuadCount(), payload.frameIndex());
        tracker.recordUpload(
                key, sectionSlot, voxelOffset, payload.voxelQuadCount(),
                generalOffset, payload.generalQuadCount(), payload.lodLevel(),
                primaryMeta, contSlots, contMetas,
                payload.frameIndex(), payload.visibilityMask());
        if (prevSlot >= 0) {
            logicalVoxelQuads -= prevVoxelCount;
            logicalGeneralQuads -= prevGeneralCount;
            deferredFreeRing.enqueue(
                    prevSlot, existingCont,
                    prevVoxelOffset, prevVoxelCount,
                    prevGeneralOffset, prevGeneralCount,
                    prevLightGridSlot, prevBiomeSlot,
                    currentFrameIndex);
        }
        logicalVoxelQuads += payload.voxelQuadCount();
        logicalGeneralQuads += payload.generalQuadCount();
        updateAdmissionPressureState();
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
        int primarySlot = tracker.findSectionSlot(key.sx(), key.sy(), key.sz());
        if (primarySlot < 0) {
            return false;
        }
        SectionMetaLayout.SectionMeta primaryMeta = tracker.metaAtSlot(primarySlot);
        int lightGridSlot = primaryMeta != null ? primaryMeta.lightGridSlot() : NO_LIGHT_GRID_SLOT;
        boolean isUniform = uniformity != null && uniformity.uniform();
        if (!isUniform && lightGridSlot == NO_LIGHT_GRID_SLOT) {
            lightGridSlot = lightGridSlotAllocator.allocateOne();
            if (lightGridSlot < 0) {
                return false;
            }
        }
        if (lightGridSlot != NO_LIGHT_GRID_SLOT && lightGrid != null) {
            poolWriter.writeLightGrid(lightGridSlot, lightGrid);
        }
        int lightFrame16 = resolveWorldFrame16(frameIndex);
        int lightByte = isUniform ? (uniformity.packedLightByte() & 0xFF) : 0;

        stampLightingOnSlot(primarySlot, lightGridSlot, lightFrame16, isUniform, lightByte, frameIndex);
        for (int cs : tracker.continuationSlots(primarySlot)) {
            stampLightingOnSlot(cs, lightGridSlot, lightFrame16, isUniform, lightByte, frameIndex);
        }
        return true;
    }

    /** Returns the cached {@link SectionMetaLayout.SectionMeta} at {@code slot}, or {@code null}. */
    public SectionMetaLayout.SectionMeta sectionMetaAtSlot(int slot) {
        return tracker.metaAtSlot(slot);
    }

    /** Returns any continuation {@code ownerSlot}s attached to {@code primarySlot} (empty for 1:1 sections). */
    public int[] continuationSlots(int primarySlot) {
        return tracker.continuationSlots(primarySlot);
    }

    /** Returns {@code true} iff at least one resident section currently has continuation slices. */
    public boolean hasAnyContinuations() {
        return tracker.hasAnyContinuations();
    }

    private void stampLightingOnSlot(
            int slot, int lightGridSlot, int lightFrame16, boolean isUniform, int lightByte, long frameIndex) {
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
                nextStamps, nextFlags, lightGridSlot,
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
                sectionSlotAllocator.freeOne(cs);
            }
        }
    }

    private void releaseAllocatedAux(int lightGridSlot, int biomePaletteSlot) {
        if (lightGridSlot != NO_LIGHT_GRID_SLOT) {
            lightGridSlotAllocator.freeOne(lightGridSlot);
        }
        if (biomePaletteSlot != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE) {
            biomePaletteSlotAllocator.freeOne(biomePaletteSlot);
        }
    }

    /** Drains all COW-retired section slots/slabs whose {@code frameIndex + 3} GPU fence has expired. */
    public int drainDeferredFrees(long frameIndex) {
        if (frameIndex > currentFrameIndex) {
            currentFrameIndex = frameIndex;
        }
        int drained = deferredFreeRing.drainExpired(currentFrameIndex, this::releaseRetiredBundle);
        if (drained > 0) {
            updateAdmissionPressureState();
        }
        return drained;
    }

    /** Returns the number of retired section bundles awaiting {@code N+3} deferred reclamation. */
    public int deferredFreePendingCount() {
        return deferredFreeRing.pendingCount();
    }

    /** Returns the highest utilization ratio in {@code [0.0, 1.0]} across all 5 dynamic Arena pools. */
    public double maxPoolUtilization() {
        double maxUtil = 0.0;
        for (EvictionPoolKind kind : EVICTION_POOLS) {
            maxUtil = Math.max(maxUtil, poolUtilization(kind));
        }
        return maxUtil;
    }

    /** Evaluates and returns Schmidt-trigger admission pause state across all 5 Arena pools ({@code >= 85%} / {@code <= 75%}). */
    public boolean isAdmissionPaused() {
        updateAdmissionPressureState();
        return pausedPoolsMask != 0;
    }

    /** Returns compact per-pool utilization percentages and deferred-free queue depth for live diagnostics. */
    public String poolUtilizationSummary() {
        return String.format(java.util.Locale.ROOT,
                "sec=%.3f(%d/%d) vox=%.3f gen=%.3f lgt=%.3f(%d/%d) bio=%.3f def=%d",
                poolUtilization(EvictionPoolKind.SECTION_SLOT),
                sectionSlotAllocator.capacity() - sectionSlotAllocator.freeSlots(), sectionSlotAllocator.capacity(),
                poolUtilization(EvictionPoolKind.VOXEL_QUADS),
                poolUtilization(EvictionPoolKind.GENERAL_QUADS),
                poolUtilization(EvictionPoolKind.LIGHT_GRID_SLOT),
                lightGridSlotAllocator.capacity() - lightGridSlotAllocator.freeSlots(), lightGridSlotAllocator.capacity(),
                poolUtilization(EvictionPoolKind.BIOME_PALETTE_SLOT),
                deferredFreePendingCount());
    }

    private double poolUtilization(EvictionPoolKind kind) {
        int cap = poolCapacity(kind);
        return cap > 0 ? (double) (cap - poolFreeSlots(kind)) / cap : 0.0;
    }

    private boolean isRequestedPoolAdmissionPaused(
            boolean needsVoxel, boolean needsGeneral, boolean needsLight, boolean needsBiome) {
        updateAdmissionPressureState();
        int reqMask = 1 << EvictionPoolKind.SECTION_SLOT.ordinal();
        if (needsVoxel) {
            reqMask |= 1 << EvictionPoolKind.VOXEL_QUADS.ordinal();
        }
        if (needsGeneral) {
            reqMask |= 1 << EvictionPoolKind.GENERAL_QUADS.ordinal();
        }
        if (needsLight) {
            reqMask |= 1 << EvictionPoolKind.LIGHT_GRID_SLOT.ordinal();
        }
        if (needsBiome) {
            reqMask |= 1 << EvictionPoolKind.BIOME_PALETTE_SLOT.ordinal();
        }
        return (pausedPoolsMask & reqMask) != 0;
    }

    private void updateAdmissionPressureState() {
        for (EvictionPoolKind kind : EvictionPoolKind.values()) {
            int bit = 1 << kind.ordinal();
            double util = poolUtilization(kind);
            if ((pausedPoolsMask & bit) == 0 && util >= PRESSURE_HIGH_WATER) {
                pausedPoolsMask |= bit;
            } else if ((pausedPoolsMask & bit) != 0 && util <= PRESSURE_LOW_WATER) {
                pausedPoolsMask &= ~bit;
            }
        }
    }

    private void releaseRetiredBundle(DeferredArenaFreeRing.RetiredBundle b) {
        voxelQuadAllocator.free(b.voxelOffset(), b.voxelCount());
        generalQuadAllocator.free(b.generalOffset(), b.generalCount());
        releaseAllocatedAux(b.lightGridSlot(), b.biomePaletteSlot());
        sectionSlotAllocator.freeOne(b.primarySlot());
        poolWriter.zeroSectionMetaSlot(b.primarySlot());
        for (int cs : b.continuationSlots()) {
            sectionSlotAllocator.freeOne(cs);
            poolWriter.zeroSectionMetaSlot(cs);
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

    /** Stamps CPU-only {@code NONE_VISIBLE} empty occluders inside {@code [winMin..winMin+dim)} into {@code outWindow}. */
    public void stampOpaqueEmptyIntoWindow(
            int winMinX, int winMinY, int winMinZ, int dimXz, int dimY, int[] outWindow, int sentinel) {
        tracker.stampOpaqueEmptyIntoWindow(winMinX, winMinY, winMinZ, dimXz, dimY, outWindow, sentinel);
    }

    /** @return configured maximum resident section capacity. */
    public int maxResidentSections() {
        return maxResidentSections;
    }

    private int allocatePoolWithEviction(
            EvictionPoolKind poolKind,
            int requestedCount,
            SectionKey protectedKey,
            int incomingLod,
            boolean incomingInFrustum,
            int incomingDist,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn
    ) {
        int offset = tryAllocateFromPool(poolKind, requestedCount);
        int poolCap = poolCapacity(poolKind);
        if (offset >= 0 || requestedCount > poolCap) {
            return offset;
        }

        IntUnaryOperator contributionFn = contributionFnForPool(poolKind);
        int neededSlab = neededSlabForPool(poolKind, requestedCount);
        int deficit = Math.max(1, neededSlab - poolFreeSlots(poolKind));
        int picked = tracker.selectClockEvictionSlots(
                contributionFn, protectedKey, incomingLod,
                currentFrameIndex, HOT_SECTION_PROTECTION_FRAMES,
                deficit, inFrustumFn, chebyshevDistFn, clockVictimScratch);
        if (picked <= 0) {
            return -1;
        }
        for (int i = 0; i < picked; i++) {
            int mergedSpan = evictSlotInternal(clockVictimScratch[i], poolKind, true);
            if (mergedSpan >= neededSlab) {
                offset = tryAllocateFromPool(poolKind, requestedCount);
                if (offset >= 0) {
                    return offset;
                }
            }
        }
        return tryAllocateFromPool(poolKind, requestedCount);
    }

    /** Evicts farthest/coarsest victims via N+3 deferred free when admission is paused at {@code >= 85%}. */
    public int evictPressureVictims(
            long frameIndex,
            int maxVictimSections,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn) {
        if (frameIndex > currentFrameIndex) {
            currentFrameIndex = frameIndex;
        }
        if (maxVictimSections <= 0 || deferredFreePendingCount() > 0 || !isAdmissionPaused()) {
            return 0;
        }
        EvictionPoolKind targetPool = mostPressuredPool();
        int cap = poolCapacity(targetPool);
        int deficit = Math.max(1, (int) Math.ceil((poolUtilization(targetPool) - PRESSURE_LOW_WATER) * cap));
        IntUnaryOperator contrib = contributionFnForPool(targetPool);
        Predicate<SectionKey> safeFrustum = inFrustumFn != null ? inFrustumFn : _ -> false;
        ToIntFunction<SectionKey> safeDist = chebyshevDistFn != null ? chebyshevDistFn : _ -> 0;
        int picked = tracker.selectClockEvictionSlots(
                contrib, null, 1, currentFrameIndex, HOT_SECTION_PROTECTION_FRAMES,
                deficit, safeFrustum, safeDist, clockVictimScratch);
        if (picked <= 0) {
            picked = tracker.selectClockEvictionSlots(
                    contrib, null, 1, currentFrameIndex, 0L, deficit, _ -> false, safeDist, clockVictimScratch);
        }
        if (picked <= 0) {
            picked = tracker.selectClockEvictionSlots(
                    contrib, null, 0, currentFrameIndex, 0L, deficit, _ -> false, safeDist, clockVictimScratch);
        }
        int evicted = 0;
        for (int i = 0; i < picked && evicted < maxVictimSections; i++) {
            if (evictSlotInternal(clockVictimScratch[i], null, false) >= 0) {
                evicted++;
            }
        }
        return evicted;
    }

    private EvictionPoolKind mostPressuredPool() {
        EvictionPoolKind best = EVICTION_POOLS[0];
        double bestUtil = poolUtilization(best);
        for (int i = 1; i < EVICTION_POOLS.length; i++) {
            EvictionPoolKind k = EVICTION_POOLS[i];
            double u = poolUtilization(k);
            if (u > bestUtil) {
                bestUtil = u;
                best = k;
            }
        }
        return best;
    }

    private IntUnaryOperator contributionFnForPool(EvictionPoolKind poolKind) {
        return switch (poolKind) {
            case SECTION_SLOT -> slot -> 1 + tracker.continuationSlots(slot).length;
            case VOXEL_QUADS -> slot -> voxelQuadAllocator.slabSizeFor(tracker.voxelCountAt(slot));
            case GENERAL_QUADS -> slot -> generalQuadAllocator.slabSizeFor(tracker.generalCountAt(slot));
            case LIGHT_GRID_SLOT -> slot -> {
                SectionMetaLayout.SectionMeta m = tracker.metaAtSlot(slot);
                return (m != null && m.lightGridSlot() != NO_LIGHT_GRID_SLOT) ? 1 : 0;
            };
            case BIOME_PALETTE_SLOT -> slot -> {
                SectionMetaLayout.SectionMeta m = tracker.metaAtSlot(slot);
                return (m != null && SectionMetaLayout.unpackBiomePaletteSlot(m.uniformLightAndReserved())
                        != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE) ? 1 : 0;
            };
        };
    }

    private int tryAllocateFromPool(EvictionPoolKind k, int req) {
        return switch (k) {
            case SECTION_SLOT -> sectionSlotAllocator.allocateOne();
            case VOXEL_QUADS -> voxelQuadAllocator.allocate(req);
            case GENERAL_QUADS -> generalQuadAllocator.allocate(req);
            case LIGHT_GRID_SLOT -> lightGridSlotAllocator.allocateOne();
            case BIOME_PALETTE_SLOT -> biomePaletteSlotAllocator.allocateOne();
        };
    }

    private int poolCapacity(EvictionPoolKind k) {
        return switch (k) {
            case SECTION_SLOT -> sectionSlotAllocator.capacity();
            case VOXEL_QUADS -> voxelQuadAllocator.capacity();
            case GENERAL_QUADS -> generalQuadAllocator.capacity();
            case LIGHT_GRID_SLOT -> lightGridSlotAllocator.capacity();
            case BIOME_PALETTE_SLOT -> biomePaletteSlotAllocator.capacity();
        };
    }

    private int poolFreeSlots(EvictionPoolKind k) {
        return switch (k) {
            case SECTION_SLOT -> sectionSlotAllocator.freeSlots();
            case VOXEL_QUADS -> voxelQuadAllocator.freeSlots();
            case GENERAL_QUADS -> generalQuadAllocator.freeSlots();
            case LIGHT_GRID_SLOT -> lightGridSlotAllocator.freeSlots();
            case BIOME_PALETTE_SLOT -> biomePaletteSlotAllocator.freeSlots();
        };
    }

    private int neededSlabForPool(EvictionPoolKind k, int req) {
        return switch (k) {
            case VOXEL_QUADS -> voxelQuadAllocator.slabSizeFor(req);
            case GENERAL_QUADS -> generalQuadAllocator.slabSizeFor(req);
            default -> 1;
        };
    }

    public boolean evictSection(SectionKey key) {
        int slot = tracker.findSectionSlot(key.sx(), key.sy(), key.sz());
        return slot >= 0 && evictSlotInternal(slot, null, false) >= 0;
    }

    private int evictSlotInternal(int primarySlot, EvictionPoolKind measuredPool, boolean immediateColdReclaim) {
        if (!tracker.isActive(primarySlot)) {
            return -1;
        }
        int sx = tracker.sectionX(primarySlot);
        int sy = tracker.sectionY(primarySlot);
        int sz = tracker.sectionZ(primarySlot);
        int voxelOffset = tracker.voxelOffsetAt(primarySlot);
        int voxelCount = tracker.voxelCountAt(primarySlot);
        int generalOffset = tracker.generalOffsetAt(primarySlot);
        int generalCount = tracker.generalCountAt(primarySlot);
        SectionMetaLayout.SectionMeta existingMeta = tracker.metaAtSlot(primarySlot);
        int lightGridSlot = existingMeta != null ? existingMeta.lightGridSlot() : NO_LIGHT_GRID_SLOT;
        int biomePaletteSlot = existingMeta != null
                ? SectionMetaLayout.unpackBiomePaletteSlot(existingMeta.uniformLightAndReserved())
                : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
        int[] contSlots = tracker.continuationSlots(primarySlot);
        if (!tracker.removePrimarySlot(primarySlot)) {
            return -1;
        }
        logicalVoxelQuads -= voxelCount;
        logicalGeneralQuads -= generalCount;

        int measured = 0;
        if (immediateColdReclaim) {
            int voxelMerged = voxelQuadAllocator.freeAndMergedLength(voxelOffset, voxelCount);
            int generalMerged = generalQuadAllocator.freeAndMergedLength(generalOffset, generalCount);
            int lightMerged = lightGridSlot != NO_LIGHT_GRID_SLOT ? lightGridSlotAllocator.freeOne(lightGridSlot) : 0;
            int biomeMerged = biomePaletteSlot != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE
                    ? biomePaletteSlotAllocator.freeOne(biomePaletteSlot) : 0;
            int slotMerged = sectionSlotAllocator.freeOne(primarySlot);
            poolWriter.zeroSectionMetaSlot(primarySlot);
            for (int cs : contSlots) {
                slotMerged = Math.max(slotMerged, sectionSlotAllocator.freeOne(cs));
                poolWriter.zeroSectionMetaSlot(cs);
            }
            updateAdmissionPressureState();
            if (measuredPool != null) {
                measured = switch (measuredPool) {
                    case SECTION_SLOT -> slotMerged;
                    case VOXEL_QUADS -> voxelMerged;
                    case GENERAL_QUADS -> generalMerged;
                    case LIGHT_GRID_SLOT -> lightMerged;
                    case BIOME_PALETTE_SLOT -> biomeMerged;
                };
            }
        } else {
            deferredFreeRing.enqueue(
                    primarySlot, contSlots,
                    voxelOffset, voxelCount,
                    generalOffset, generalCount,
                    lightGridSlot, biomePaletteSlot,
                    currentFrameIndex);
        }
        java.util.function.Consumer<SectionKey> listener = evictionListener;
        if (listener != null) {
            listener.accept(new SectionKey(sx, sy, sz));
        }
        return measured;
    }

    public void setEvictionListener(java.util.function.Consumer<SectionKey> listener) { this.evictionListener = listener; }

    public int evictOutOfRetention(
            int maxFrustumDist, int outOfFrustumRetentionDist,
            Predicate<SectionKey> inFrustumFn, ToIntFunction<SectionKey> chebyshevDistFn) {
        return evictCollectedSlots(tracker.collectOutOfRetentionSlots(
                maxFrustumDist, outOfFrustumRetentionDist, inFrustumFn, chebyshevDistFn));
    }

    public void touchSectionSlots(int[] slots, int count, long frameIndex) { tracker.touchSectionSlots(slots, count, frameIndex); }
    public long slotLastUsedFrame(int slot) { return tracker.slotLastUsedFrame(slot); }
    public long mutationVersion() { return tracker.mutationVersion(); }

    public boolean applyMutationDeltasToWindow(
            long fromVersionExclusive, int winMinX, int winMinY, int winMinZ,
            int dimXz, int dimY, int[] slotWindow) {
        return tracker.applyMutationDeltasToWindow(
                fromVersionExclusive, winMinX, winMinY, winMinZ, dimXz, dimY, slotWindow);
    }

    public int evictOutOfRetentionWithGrace(
            int maxFrustumDist, int outOfFrustumRetentionDist, int minRetentionFloorDist,
            long currentFrame, long outOfFrustumGraceFrames,
            Predicate<SectionKey> inFrustumFn, ToIntFunction<SectionKey> chebyshevDistFn) {
        return evictCollectedSlots(tracker.collectOutOfRetentionWithGraceSlots(
                maxFrustumDist, outOfFrustumRetentionDist, minRetentionFloorDist,
                currentFrame, outOfFrustumGraceFrames, inFrustumFn, chebyshevDistFn));
    }

    public int activeSectionSlotBound() { return sectionSlotAllocator.activeBound(); }

    /** @return number of compacted active primary sections in {@link #activePrimarySlotsArray()}. */
    public int activePrimaryCount() { return tracker.size(); }
    /** @return dense array of active primary {@code ownerSlot}s in indices {@code [0 .. activePrimaryCount() - 1]}. */
    public int[] activePrimarySlotsArray() { return tracker.activeSlotsArray(); }
    /** @return dense array of packed {@code (sx, sy, sz, lod)} words aligned 1:1 with {@link #activePrimarySlotsArray()}. */
    public long[] activePrimaryPackedPosLodArray() { return tracker.activePackedPosLodArray(); }
    public static int unpackPackedX(long packedPosLod) { return ArenaResidentTracker.unpackX(packedPosLod); }
    public static int unpackPackedY(long packedPosLod) { return ArenaResidentTracker.unpackY(packedPosLod); }
    public static int unpackPackedZ(long packedPosLod) { return ArenaResidentTracker.unpackZ(packedPosLod); }
    public static int unpackPackedLod(long packedPosLod) { return ArenaResidentTracker.unpackLod(packedPosLod); }

    public boolean containsSection(int sx, int sy, int sz) { return tracker.containsSection(sx, sy, sz); }
    public int findSectionSlot(int sx, int sy, int sz) { return tracker.findSectionSlot(sx, sy, sz); }
    public ResidentSection residentAtSlot(int ownerSlot) { return tracker.residentAtSlot(ownerSlot); }
    public int sectionLodAtSlot(int ownerSlot) { return tracker.sectionLod(ownerSlot); }
    public int allocatedVoxelQuadSlots() { return logicalVoxelQuads; }
    public int allocatedGeneralQuadSlots() { return logicalGeneralQuads; }
    public boolean hasActiveStaticGeneralQuads() { return logicalGeneralQuads > 0; }
    public short visibilityMask(int slot) { return tracker.visibilityMask(slot); }
    public short[] visibilityMasksArray() { return tracker.visibilityMasksArray(); }
    public int regionBucketCount() { return tracker.regionBucketCount(); }
    public ArenaRegionBuckets.RegionBucket[] regionBucketsArray() { return tracker.regionBucketsArray(); }
    public int minResidentY() { return tracker.minResidentY(); }
    public int maxResidentY() { return tracker.maxResidentY(); }
    public int residentCount() { return tracker.size(); }
    public Optional<ResidentSection> findSection(SectionKey key) { return tracker.findSection(key); }
    @Override public boolean isActive(int slot) { return tracker.isActive(slot); }
    @Override public int sectionX(int slot) { return tracker.sectionX(slot); }
    @Override public int sectionY(int slot) { return tracker.sectionY(slot); }
    @Override public int sectionZ(int slot) { return tracker.sectionZ(slot); }
    public int sectionLod(int slot) { return tracker.sectionLod(slot); }

    /** Evicts all resident sections belonging to chunk column {@code (chunkX, chunkZ)}. */
    public int evictChunkColumn(int chunkX, int chunkZ) {
        int count = tracker.collectChunkColumnSlots(chunkX, chunkZ);
        return evictCollectedSlots(count);
    }

    private int evictCollectedSlots(int count) {
        int[] slots = tracker.evictionSlotScratch();
        int evicted = 0;
        for (int i = 0; i < count; i++) {
            if (evictSlotInternal(slots[i], null, false) >= 0) {
                evicted++;
            }
        }
        return evicted;
    }

    /** Clears all resident state, drains deferred frees, zeroes active GPU SectionMeta entries, and resets allocators. */
    public void reset() {
        deferredFreeRing.drainAll(this::releaseRetiredBundle);
        int activeCount = tracker.size();
        int[] active = tracker.activeSlotsArray();
        for (int i = 0; i < activeCount; i++) {
            int primarySlot = active[i];
            poolWriter.zeroSectionMetaSlot(primarySlot);
            for (int cs : tracker.continuationSlots(primarySlot)) {
                poolWriter.zeroSectionMetaSlot(cs);
            }
        }
        tracker.clear();
        sectionSlotAllocator.reset();
        voxelQuadAllocator.reset();
        generalQuadAllocator.reset();
        lightGridSlotAllocator.reset();
        biomePaletteSlotAllocator.reset();
        logicalVoxelQuads = 0;
        logicalGeneralQuads = 0;
        pausedPoolsMask = 0;
    }

    @Override
    public void close() {
        reset();
        backend.destroyAll();
    }
}
