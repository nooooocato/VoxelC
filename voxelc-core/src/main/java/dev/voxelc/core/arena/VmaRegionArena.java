package dev.voxelc.core.arena;

import dev.voxelc.core.layout.PrimId;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Persistent VMA Region Arena managing static Stream 0/1 geometry, per-section auxiliary pools,
 * residency eviction, and configurable {@code MAX_RESIDENT_SECTIONS} (up to 18-bit {@code 262,144}
 * via {@link VmaBufferFactory.ArenaCapacityConfig}).
 */
public final class VmaRegionArena implements ResidentSectionSource, AutoCloseable {

    private static final class SwapReservation {
        final int sectionSlot;
        final int lightGridSlot;
        final int biomePaletteSlot;
        final boolean biomeSlotReused;
        final int[] contSlots;
        final int voxelOffset;
        final int generalOffset;
        final int effectiveGeneralCount;
        final boolean stream1StrippedOnAdmit;

        SwapReservation(
                int sectionSlot,
                int lightGridSlot,
                int biomePaletteSlot,
                boolean biomeSlotReused,
                int[] contSlots,
                int voxelOffset,
                int generalOffset,
                int effectiveGeneralCount,
                boolean stream1StrippedOnAdmit) {
            this.sectionSlot = sectionSlot;
            this.lightGridSlot = lightGridSlot;
            this.biomePaletteSlot = biomePaletteSlot;
            this.biomeSlotReused = biomeSlotReused;
            this.contSlots = contSlots;
            this.voxelOffset = voxelOffset;
            this.generalOffset = generalOffset;
            this.effectiveGeneralCount = effectiveGeneralCount;
            this.stream1StrippedOnAdmit = stream1StrippedOnAdmit;
        }
    }

    /** World section coordinate key. */
    public record SectionKey(int sx, int sy, int sz) {}

    /** Zero-allocation primitive predicate over section coordinates {@code (sx, sy, sz)}. */
    @FunctionalInterface
    public interface SectionCoordPredicate {
        boolean test(int sx, int sy, int sz);
    }

    /**
     * Zero-allocation primitive distance function over section coordinates {@code (sx, sy, sz)}.
     */
    @FunctionalInterface
    public interface SectionCoordToInt {
        int applyAsInt(int sx, int sy, int sz);
    }

    /** Metadata describing a resident section in the arena. */
    public record ResidentSection(
            SectionKey key,
            int sectionSlot,
            int voxelQuadOffset,
            int voxelQuadCount,
            int generalQuadOffset,
            int generalQuadCount,
            long lastUsedFrame) {}

    enum EvictionPoolKind {
        SECTION_SLOT,
        VOXEL_QUADS,
        GENERAL_QUADS,
        LIGHT_GRID_SLOT,
        BIOME_PALETTE_SLOT
    }

    /**
     * Schmidt-trigger high-water threshold (85%): pauses new non-urgent uploads until pressure
     * drops to 75%.
     */
    public static final double PRESSURE_HIGH_WATER = 0.85;

    /**
     * Schmidt-trigger low-water threshold (75%): resumes admission and readmits {@code
     * STATE_PRESSURE_EVICTED} sections.
     */
    public static final double PRESSURE_LOW_WATER = 0.75;

    /**
     * Minimum idle frames before an out-of-frustum section becomes eligible for pressure eviction
     * (3s at 60 FPS).
     */
    public static final long HOT_SECTION_PROTECTION_FRAMES = 180L;

    /**
     * Live-section Chebyshev distance (in chunks) beyond which {@code LightGrid} valve forces
     * {@code FLAG_UNIFORM_LIGHT}.
     */
    public static final int LIGHT_GRID_VALVE_DISTANCE_CHUNKS = 16;

    /**
     * {@code LightGrid} occupancy threshold ({@code 85%}) engaging the {@code FLAG_UNIFORM_LIGHT}
     * pressure valve.
     */
    public static final double LIGHT_GRID_VALVE_OCCUPANCY = 0.85;

    /**
     * Hard global {@code LOD 1..2} {@code MacroCard16} Stream-1 quad cap ({@code <= 1.50M} quads,
     * {@code ~49 MiB} ceiling).
     */
    public static final int LOD12_GENERAL_QUAD_CAP = 1_500_000;

    /**
     * Fraction of free {@code STATIC_GENERAL_QUAD} capacity above {@code LOD 0} allocated to {@code
     * LOD 1..2} proxies.
     */
    public static final double LOD12_GENERAL_QUOTA_FREE_RATIO = 0.70;

    /**
     * {@code GENERAL_QUADS} occupancy triggering in-place Stream-1-only strip across {@code LOD >=
     * 1} ({@code 72%}).
     */
    public static final double STREAM1_STRIP_TRIGGER_UTIL = 0.72;

    /**
     * {@code GENERAL_QUADS} occupancy switching incoming {@code LOD >= 1} uploads to Stream-0-only
     * admission ({@code 78%}).
     */
    public static final double STREAM0_ONLY_ADMISSION_UTIL = 0.78;

    /**
     * {@code GENERAL_QUADS} low-water mark permitting lazy re-hydration of stripped {@code LOD
     * 1..2} proxies ({@code 62%}).
     */
    public static final double STREAM1_REHYDRATE_LOW_WATER = 0.62;

    /**
     * Default warmup frames before a newly uploaded slot is eligible for GPU-occluded
     * classification.
     */
    public static final int GPU_VIS_WARMUP_GRACE_FRAMES = 6;

    /** Default frames without GPU visibility before a slot is classified GPU-occluded. */
    public static final int GPU_VIS_OCCLUSION_GRACE_FRAMES = 4;

    static final int NO_LIGHT_GRID_SLOT = 0xFFFFFFFF;

    private final ArenaPoolBackend backend;
    private final int maxResidentSections;
    private final BitsetSlotAllocator sectionSlotAllocator;
    private final SizeClassSlabAllocator voxelQuadAllocator;
    private final SizeClassSlabAllocator generalQuadAllocator;
    private final BitsetSlotAllocator lightGridSlotAllocator;
    private final BitsetSlotAllocator biomePaletteSlotAllocator;
    private final BiomePaletteDedupIndex biomePaletteDedup;
    private final ArenaResidentTracker tracker;
    private final Stream1LodClassAudit stream1Audit;
    private final ArenaSectionPoolWriter poolWriter;
    private final DeferredArenaFreeRing deferredFreeRing = new DeferredArenaFreeRing();
    private final QuarantineMetaBatchSorter quarantineMetaBatch =
            new QuarantineMetaBatchSorter(256);
    private final ArenaPressureEvictionGovernor governor;

    /** Classifies why a section was evicted so CPU shadow tables react without ping-pong churn. */
    public enum EvictionReason {
        /**
         * Reclaimed under VRAM pool pressure ({@code >= 85%}); eligible for live {@code LOD 0}
         * readmission.
         */
        PRESSURE,
        /**
         * Swept by periodic out-of-frustum/retention cleanup; must NOT trigger pressure
         * readmission.
         */
        RETENTION_SWEEP,
        /** Retired inside {@link #retireNodes} (quadtree-owned transition). */
        SWAP_RETIRE,
        /** Evicted by explicit chunk-column unload ({@link #evictChunkColumn}). */
        CHUNK_UNLOAD,
        /**
         * Explicit single-section/node eviction ({@link #evictSection} / {@link #evictNode} / empty
         * overwrite).
         */
        EXPLICIT
    }

    /**
     * Zero-allocation typed callback notifying residency &amp; quadtree owners of {@code nodeShift
     * == 0} evictions.
     */
    @FunctionalInterface
    public interface DetailedEvictionListener {
        void onSectionEvicted(int sx, int sy, int sz, int evictedLod, EvictionReason reason);
    }

    private Consumer<SectionKey> evictionListener;
    private volatile DetailedEvictionListener detailedEvictionListener;
    private long currentFrameIndex;
    private long superNodeEvictionVersion;
    private int logicalVoxelQuads;
    private int logicalGeneralQuads;

    /** Initializes all VMA Arena pools via {@code backend} with coupled legacy capacities. */
    public VmaRegionArena(ArenaPoolBackend backend, int quadCapacity, int maxSections) {
        this(backend, validatedLegacyConfig(quadCapacity, maxSections));
    }

    private static VmaBufferFactory.ArenaCapacityConfig validatedLegacyConfig(
            int quadCapacity, int maxSections) {
        if (maxSections < 1 || maxSections > PrimId.MAX_RESIDENT_SECTIONS) {
            throw new IllegalArgumentException(
                    "maxSections must be in [1, "
                            + PrimId.MAX_RESIDENT_SECTIONS
                            + "], got "
                            + maxSections);
        }
        return new VmaBufferFactory.ArenaCapacityConfig(
                quadCapacity,
                VmaBufferFactory.staticGeneralQuadCapacity(quadCapacity),
                maxSections,
                maxSections,
                maxSections);
    }

    /**
     * Initializes Arena V3 with decoupled Stream-0/1/Section/LightGrid/BiomePalette capacities and
     * O(1) buddy slabs.
     */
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
        this.stream1Audit = new Stream1LodClassAudit(cfg.maxSectionSlots());
        this.sectionSlotAllocator = new BitsetSlotAllocator(cfg.maxSectionSlots());
        this.voxelQuadAllocator = new SizeClassSlabAllocator(cfg.voxelQuadCapacity());
        this.generalQuadAllocator =
                new SizeClassSlabAllocator(
                        cfg.generalQuadCapacity(),
                        cfg.generalQuadCapacity() >= 4_096
                                ? SizeClassSlabAllocator.GENERAL_MIN_SLAB_QUADS
                                : 1);
        this.lightGridSlotAllocator = new BitsetSlotAllocator(cfg.maxLightGridSlots());
        this.biomePaletteSlotAllocator = new BitsetSlotAllocator(cfg.maxBiomePaletteSlots());
        this.biomePaletteDedup = new BiomePaletteDedupIndex(cfg.maxBiomePaletteSlots());
        this.governor =
                new ArenaPressureEvictionGovernor(
                        this,
                        this.tracker,
                        this.poolWriter,
                        this.deferredFreeRing,
                        this.sectionSlotAllocator,
                        this.voxelQuadAllocator,
                        this.generalQuadAllocator,
                        this.lightGridSlotAllocator,
                        this.biomePaletteSlotAllocator,
                        this.biomePaletteDedup);
    }

    /**
     * Uploads or COW-reuploads a compiled section described by {@link SectionUploadPayload}.
     *
     * <p>Updating an existing section allocates a fresh {@code ownerSlot}, geometry slabs, {@code
     * LightGrid}, and {@code BiomePalette}, atomically swaps CPU residency, and defers freeing the
     * replaced bundle to {@code frameIndex + 3} via {@link DeferredArenaFreeRing}.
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
        boolean needsLightGrid = needsLightGrid(payload, incomingDist);
        boolean needsBiomePalette = needsBiomePalette(payload);
        boolean needsFreshBiomeSlot =
                needsBiomePalette
                        && (incomingLod == 0
                                || !biomePaletteDedup.contains(payload.biomePalette()));

        int existingSlot = tracker.findNodeSlot(payload.nodeKey());
        boolean checkGeneralPause = incomingLod == 0 && payload.generalQuadCount() > 0;
        if (existingSlot < 0
                && incomingDist > 2
                && governor.isRequestedPoolAdmissionPaused(
                        payload.voxelQuadCount() > 0,
                        checkGeneralPause,
                        needsLightGrid,
                        needsFreshBiomeSlot)
                && (!incomingInFrustum || incomingLod > 0)) {
            governor.recordPausedReject();
            return null;
        }
        if (existingSlot < 0
                && !incomingInFrustum
                && incomingDist > 12
                && checkGeneralPause
                && governor.poolUtilization(EvictionPoolKind.GENERAL_QUADS) >= PRESSURE_LOW_WATER) {
            governor.recordPausedReject();
            return null;
        }

        SwapReservation res = reservePayload(payload, null, 0);
        if (res == null) {
            return null;
        }
        ResidentSection updated =
                commitPayload(payload, res, resolveWorldFrame16(payload.frameIndex()));
        governor.updateAdmissionPressureState();
        return updated;
    }

    private static boolean hasUniformLight(SectionUploadPayload payload) {
        return sliceCountFor(payload.voxelQuadCount()) <= 1
                && payload.stream0Hints() != null
                && payload.stream0Hints().uniformLight();
    }

    private boolean needsLightGrid(SectionUploadPayload payload, int incomingDist) {
        return payload.lodLevel() == 0
                && !hasUniformLight(payload)
                && payload.lightGrid() != null
                && payload.lightGrid().remaining() > 0
                && !governor.shouldUseLightGridValve(incomingDist);
    }

    static int computeFallbackUniformLightByte(ByteBuffer lightGrid) {
        return ArenaLightGridFallback.computeUniformLightByte(lightGrid);
    }

    private static boolean needsBiomePalette(SectionUploadPayload payload) {
        return payload.biomePalette() != null && payload.biomePalette().remaining() > 0;
    }

    private SwapReservation reservePayload(
            SectionUploadPayload payload, long[] pinnedKeys, int pinnedCount) {
        SectionKey key = payload.key();
        int lod = payload.lodLevel();
        int incomingDist = payload.chebyshevDistFn().applyAsInt(key);
        int requestedGeneral = payload.generalQuadCount();
        boolean admitStream0Only = false;
        if (lod >= 1 && requestedGeneral > 0) {
            double genUtil = governor.poolUtilization(EvictionPoolKind.GENERAL_QUADS);
            if (genUtil >= STREAM0_ONLY_ADMISSION_UTIL) {
                requestedGeneral = 0;
                admitStream0Only = true;
            } else {
                int quota = governor.globalLod12GeneralQuota();
                if (tracker.lod12GeneralQuads() + requestedGeneral > quota) {
                    int over = (tracker.lod12GeneralQuads() + requestedGeneral) - quota;
                    stripLodGeneralQuadsInPlace(
                            over,
                            true,
                            key,
                            pinnedKeys,
                            pinnedCount,
                            (sx, sy, sz) -> payload.inFrustumFn().test(new SectionKey(sx, sy, sz)),
                            (sx, sy, sz) ->
                                    payload.chebyshevDistFn()
                                            .applyAsInt(new SectionKey(sx, sy, sz)));
                    if (tracker.lod12GeneralQuads() + requestedGeneral
                            > governor.globalLod12GeneralQuota()) {
                        requestedGeneral = 0;
                        admitStream0Only = true;
                    }
                }
            }
        }
        int totalSlices =
                Math.max(
                        1,
                        Math.max(
                                sliceCountFor(payload.voxelQuadCount()),
                                sliceCountFor(requestedGeneral)));
        boolean lightNeeded = needsLightGrid(payload, incomingDist);
        boolean biomeNeeded = needsBiomePalette(payload);

        int sectionSlot =
                governor.allocatePoolWithEviction(
                        EvictionPoolKind.SECTION_SLOT,
                        1,
                        key,
                        pinnedKeys,
                        pinnedCount,
                        lod,
                        payload.inFrustumFn(),
                        payload.chebyshevDistFn());
        if (sectionSlot < 0 || sectionSlot >= maxResidentSections) {
            governor.recordAuxFailure();
            return null;
        }
        int lightGridSlot =
                lightNeeded
                        ? governor.allocatePoolWithEviction(
                                EvictionPoolKind.LIGHT_GRID_SLOT,
                                1,
                                key,
                                pinnedKeys,
                                pinnedCount,
                                lod,
                                payload.inFrustumFn(),
                                payload.chebyshevDistFn())
                        : NO_LIGHT_GRID_SLOT;
        if (lightNeeded && lightGridSlot < 0) {
            governor.recordAuxFailure();
            sectionSlotAllocator.freeOne(sectionSlot);
            return null;
        }
        int biomeSlot = SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
        boolean biomeSlotReused = false;
        if (biomeNeeded) {
            if (lod > 0) {
                int shared = biomePaletteDedup.tryAcquireExisting(payload.biomePalette());
                if (shared >= 0) {
                    biomeSlot = shared;
                    biomeSlotReused = true;
                }
            }
            if (!biomeSlotReused) {
                biomeSlot =
                        governor.allocatePoolWithEviction(
                                EvictionPoolKind.BIOME_PALETTE_SLOT,
                                1,
                                key,
                                pinnedKeys,
                                pinnedCount,
                                lod,
                                payload.inFrustumFn(),
                                payload.chebyshevDistFn());
                if (biomeSlot >= 0 && lod > 0) {
                    biomePaletteDedup.registerNewSlot(biomeSlot, payload.biomePalette());
                }
            }
        }
        if (biomeNeeded && biomeSlot < 0) {
            governor.recordAuxFailure();
            releaseAllocatedAux(lightGridSlot, SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);
            sectionSlotAllocator.freeOne(sectionSlot);
            return null;
        }
        int[] contSlots =
                reserveContSlots(totalSlices - 1, key, pinnedKeys, pinnedCount, lod, payload);
        if (totalSlices > 1 && contSlots == null) {
            governor.recordAuxFailure();
            releaseAllocatedAux(lightGridSlot, biomeSlot);
            sectionSlotAllocator.freeOne(sectionSlot);
            return null;
        }
        int voxelOffset =
                governor.allocatePoolWithEviction(
                        EvictionPoolKind.VOXEL_QUADS,
                        payload.voxelQuadCount(),
                        key,
                        pinnedKeys,
                        pinnedCount,
                        lod,
                        payload.inFrustumFn(),
                        payload.chebyshevDistFn());
        if (voxelOffset < 0) {
            governor.recordVoxelFailure(
                    payload.voxelQuadCount(), payload.inFrustumFn().test(key), lod);
            freeContSlots(contSlots);
            releaseAllocatedAux(lightGridSlot, biomeSlot);
            sectionSlotAllocator.freeOne(sectionSlot);
            return null;
        }
        int generalOffset = 0;
        if (requestedGeneral > 0) {
            if (governor.poolUtilization(EvictionPoolKind.GENERAL_QUADS)
                    >= STREAM1_STRIP_TRIGGER_UTIL) {
                int stripNeed =
                        Math.max(
                                generalQuadAllocator.slabSizeFor(requestedGeneral),
                                (int)
                                        Math.ceil(
                                                (governor.poolUtilization(
                                                                        EvictionPoolKind
                                                                                .GENERAL_QUADS)
                                                                - STREAM1_REHYDRATE_LOW_WATER)
                                                        * generalQuadAllocator.capacity()));
                stripLodGeneralQuadsInPlace(
                        stripNeed,
                        true,
                        key,
                        pinnedKeys,
                        pinnedCount,
                        (sx, sy, sz) -> payload.inFrustumFn().test(new SectionKey(sx, sy, sz)),
                        (sx, sy, sz) ->
                                payload.chebyshevDistFn().applyAsInt(new SectionKey(sx, sy, sz)));
            }
            generalOffset =
                    governor.allocatePoolWithEviction(
                            EvictionPoolKind.GENERAL_QUADS,
                            requestedGeneral,
                            key,
                            pinnedKeys,
                            pinnedCount,
                            lod,
                            payload.inFrustumFn(),
                            payload.chebyshevDistFn());
            if (generalOffset < 0) {
                if (lod >= 1) {
                    // FR-2b hard invariant: GENERAL_QUADS shortage NEVER rejects Stream-0 LOD >= 1
                    // terrain!
                    generalOffset = 0;
                    requestedGeneral = 0;
                    admitStream0Only = true;
                } else {
                    governor.recordGeneralFailure(
                            requestedGeneral, payload.inFrustumFn().test(key), lod);
                    voxelQuadAllocator.free(voxelOffset, payload.voxelQuadCount());
                    freeContSlots(contSlots);
                    releaseAllocatedAux(lightGridSlot, biomeSlot);
                    sectionSlotAllocator.freeOne(sectionSlot);
                    return null;
                }
            }
        }
        if (admitStream0Only) {
            governor.recordStream0OnlyAdmission();
        }
        return new SwapReservation(
                sectionSlot,
                lightGridSlot,
                biomeSlot,
                biomeSlotReused,
                contSlots,
                voxelOffset,
                generalOffset,
                requestedGeneral,
                admitStream0Only);
    }

    private int[] reserveContSlots(
            int contCount,
            SectionKey key,
            long[] pinnedKeys,
            int pinnedCount,
            int lod,
            SectionUploadPayload payload) {
        if (contCount <= 0) {
            return null;
        }
        int[] contSlots = new int[contCount];
        for (int i = 0; i < contCount; i++) {
            int cs =
                    governor.allocatePoolWithEviction(
                            EvictionPoolKind.SECTION_SLOT,
                            1,
                            key,
                            pinnedKeys,
                            pinnedCount,
                            lod,
                            payload.inFrustumFn(),
                            payload.chebyshevDistFn());
            if (cs < 0 || cs >= maxResidentSections) {
                for (int j = 0; j < i; j++) {
                    sectionSlotAllocator.freeOne(contSlots[j]);
                }
                return null;
            }
            contSlots[i] = cs;
        }
        return contSlots;
    }

    private ResidentSection commitPayload(
            SectionUploadPayload payload, SwapReservation res, int worldFrame16) {
        SectionKey key = payload.key();
        long nodeKey = payload.nodeKey();
        int prevSlot = tracker.findNodeSlot(nodeKey);
        SectionMetaLayout.SectionMeta existingMeta =
                prevSlot >= 0 ? tracker.metaAtSlot(prevSlot) : null;
        int prevLightGridSlot =
                existingMeta != null ? existingMeta.lightGridSlot() : NO_LIGHT_GRID_SLOT;
        int prevBiomeSlot =
                existingMeta != null
                        ? SectionMetaLayout.unpackBiomePaletteSlot(
                                existingMeta.uniformLightAndReserved())
                        : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
        int[] existingCont = prevSlot >= 0 ? tracker.continuationSlots(prevSlot) : null;
        int prevVoxelOffset = prevSlot >= 0 ? tracker.voxelOffsetAt(prevSlot) : 0;
        int prevVoxelCount = prevSlot >= 0 ? tracker.voxelCountAt(prevSlot) : 0;
        int prevGeneralOffset = prevSlot >= 0 ? tracker.generalOffsetAt(prevSlot) : 0;
        int prevGeneralCount = prevSlot >= 0 ? tracker.generalCountAt(prevSlot) : 0;

        int effGenCount = res.effectiveGeneralCount;
        int writeBiomeSlot =
                res.biomeSlotReused
                        ? SectionMetaLayout.BIOME_PALETTE_SLOT_NONE
                        : res.biomePaletteSlot;
        poolWriter.writeSectionDataPools(
                res.lightGridSlot,
                writeBiomeSlot,
                res.voxelOffset,
                payload.voxelQuadCount(),
                payload.voxelQuads(),
                res.generalOffset,
                effGenCount,
                effGenCount > 0 ? payload.generalQuads() : null,
                payload.lightGrid(),
                payload.biomePalette());

        int voxelSlices = sliceCountFor(payload.voxelQuadCount());
        int totalSlices = Math.max(1, Math.max(voxelSlices, sliceCountFor(effGenCount)));
        int packedStamps = SectionMetaLayout.packModifyStamps(worldFrame16, worldFrame16);
        SectionMetaLayout.Stream1Bounds safeBounds =
                totalSlices == 1 && effGenCount > 0 && payload.stream1Bounds() != null
                        ? payload.stream1Bounds()
                        : SectionMetaLayout.Stream1Bounds.EMPTY;
        SectionMetaLayout.Stream0LayoutHints safeHints =
                voxelSlices <= 1 && payload.stream0Hints() != null
                        ? payload.stream0Hints()
                        : SectionMetaLayout.Stream0LayoutHints.EMPTY;
        boolean valveForcedUniform =
                res.lightGridSlot == NO_LIGHT_GRID_SLOT
                        && payload.lodLevel() == 0
                        && !safeHints.uniformLight()
                        && payload.lightGrid() != null
                        && payload.lightGrid().remaining() > 0;
        boolean effectiveUniformLight = safeHints.uniformLight() || valveForcedUniform;
        int effectiveUniformByte =
                safeHints.uniformLight()
                        ? safeHints.uniformLightByte()
                        : (valveForcedUniform
                                ? computeFallbackUniformLightByte(payload.lightGrid())
                                : 0);
        int uniformBlock = effectiveUniformLight ? (effectiveUniformByte & 0xF) : 0;
        int uniformSky = effectiveUniformLight ? ((effectiveUniformByte >>> 4) & 0xF) : 0;
        int uniformLightAndBiome =
                SectionMetaLayout.packUniformLightAndBiomeSlot(
                        uniformBlock, uniformSky, res.biomePaletteSlot);

        SectionMetaLayout.SectionMeta primaryMeta =
                buildPrimaryMeta(
                        payload,
                        res,
                        packedStamps,
                        safeBounds,
                        safeHints,
                        effectiveUniformLight,
                        uniformLightAndBiome);
        poolWriter.writeSectionMeta(res.sectionSlot, primaryMeta);
        SectionMetaLayout.SectionMeta[] contMetas =
                buildAndWriteContMetas(
                        payload, res, packedStamps, effectiveUniformLight, uniformLightAndBiome);

        ResidentSection updated =
                new ResidentSection(
                        key,
                        res.sectionSlot,
                        res.voxelOffset,
                        payload.voxelQuadCount(),
                        res.generalOffset,
                        effGenCount,
                        payload.frameIndex());
        tracker.recordUpload(
                key,
                nodeKey,
                res.sectionSlot,
                res.voxelOffset,
                payload.voxelQuadCount(),
                res.generalOffset,
                effGenCount,
                payload.lodLevel(),
                primaryMeta,
                res.contSlots,
                contMetas,
                payload.frameIndex(),
                payload.visibilityMask());
        if (res.stream1StrippedOnAdmit) {
            tracker.markStream1Stripped(res.sectionSlot, true);
            tracker.setP0Data(res.sectionSlot, 0, null);
        } else {
            int effP0 = Math.min(payload.p0GeneralQuadCount(), effGenCount);
            byte[] p0Bytes =
                    ArenaPressureEvictionGovernor.extractP0PrefixBytes(
                            payload.generalQuads(), effP0);
            tracker.setP0Data(res.sectionSlot, effP0, p0Bytes);
        }
        if (prevSlot >= 0) {
            stream1Audit.removeSection(prevSlot);
            logicalVoxelQuads -= prevVoxelCount;
            logicalGeneralQuads -= prevGeneralCount;
            int retireBiomeSlot =
                    (prevBiomeSlot != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE
                                    && biomePaletteDedup.releaseSlot(prevBiomeSlot))
                            ? prevBiomeSlot
                            : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
            deferredFreeRing.enqueue(
                    prevSlot,
                    existingCont,
                    prevVoxelOffset,
                    prevVoxelCount,
                    prevGeneralOffset,
                    prevGeneralCount,
                    prevLightGridSlot,
                    retireBiomeSlot,
                    currentFrameIndex);
        }
        stream1Audit.recordSection(res.sectionSlot, payload);
        logicalVoxelQuads += payload.voxelQuadCount();
        logicalGeneralQuads += effGenCount;
        return updated;
    }

    private static SectionMetaLayout.SectionMeta buildPrimaryMeta(
            SectionUploadPayload payload,
            SwapReservation res,
            int packedStamps,
            SectionMetaLayout.Stream1Bounds safeBounds,
            SectionMetaLayout.Stream0LayoutHints safeHints,
            boolean uniformLight,
            int uniformLightAndBiome) {
        int slice0VoxelCount =
                Math.min(payload.voxelQuadCount(), SectionMetaLayout.MAX_QUADS_PER_SLICE);
        int slice0GeneralCount =
                Math.min(res.effectiveGeneralCount, SectionMetaLayout.MAX_QUADS_PER_SLICE);
        int slice0Flags =
                SectionMetaLayout.packLodAndFlags(
                        payload.lodLevel(),
                        true,
                        payload.hasTranslucent(),
                        safeBounds.valid(),
                        uniformLight,
                        false,
                        payload.nodeShift(),
                        payload.fine1mCells() && payload.lodLevel() == 1);
        long nk = payload.nodeKey();
        return new SectionMetaLayout.SectionMeta(
                PackedNodeKey.originSectionX(nk),
                PackedNodeKey.originSectionY(nk),
                PackedNodeKey.originSectionZ(nk),
                res.voxelOffset,
                slice0VoxelCount,
                res.generalOffset,
                slice0GeneralCount,
                packedStamps,
                slice0Flags,
                res.lightGridSlot,
                safeBounds.boundsLow(),
                safeBounds.boundsHigh(),
                safeHints.voxelDirEnd01(),
                safeHints.voxelDirEnd23(),
                safeHints.voxelDirEnd45(),
                uniformLightAndBiome);
    }

    private SectionMetaLayout.SectionMeta[] buildAndWriteContMetas(
            SectionUploadPayload payload,
            SwapReservation res,
            int packedStamps,
            boolean uniformLight,
            int uniformLightAndBiome) {
        if (res.contSlots == null) {
            return null;
        }
        SectionMetaLayout.SectionMeta[] contMetas =
                new SectionMetaLayout.SectionMeta[res.contSlots.length];
        int contFlags =
                SectionMetaLayout.packLodAndFlags(
                        payload.lodLevel(),
                        true,
                        payload.hasTranslucent(),
                        false,
                        uniformLight,
                        true,
                        payload.nodeShift(),
                        payload.fine1mCells() && payload.lodLevel() == 1);
        long nk = payload.nodeKey();
        int ox = PackedNodeKey.originSectionX(nk);
        int oy = PackedNodeKey.originSectionY(nk);
        int oz = PackedNodeKey.originSectionZ(nk);
        for (int s = 0; s < res.contSlots.length; s++) {
            int sliceIdx = s + 1;
            int vStart = sliceIdx * SectionMetaLayout.MAX_QUADS_PER_SLICE;
            int vCount =
                    Math.max(
                            0,
                            Math.min(
                                    payload.voxelQuadCount() - vStart,
                                    SectionMetaLayout.MAX_QUADS_PER_SLICE));
            int gStart = sliceIdx * SectionMetaLayout.MAX_QUADS_PER_SLICE;
            int gCount =
                    Math.max(
                            0,
                            Math.min(
                                    res.effectiveGeneralCount - gStart,
                                    SectionMetaLayout.MAX_QUADS_PER_SLICE));
            SectionMetaLayout.SectionMeta cm =
                    new SectionMetaLayout.SectionMeta(
                            ox,
                            oy,
                            oz,
                            vCount > 0 ? res.voxelOffset + vStart : 0,
                            vCount,
                            gCount > 0 ? res.generalOffset + gStart : 0,
                            gCount,
                            packedStamps,
                            contFlags,
                            res.lightGridSlot,
                            0,
                            0,
                            0,
                            0,
                            0,
                            uniformLightAndBiome);
            contMetas[s] = cm;
            poolWriter.writeSectionMeta(res.contSlots[s], cm);
        }
        return contMetas;
    }

    /**
     * Updates only {@code LightGrid} and {@code SectionMeta.+28 lightModifyFrame16} (plus
     * uniform-light flag/byte) for {@code key} across Slice 0 and all continuation slices,
     * preserving {@code geoModifyFrame16} and 24-bit {@code biomePaletteSlot}.
     */
    public boolean updateSectionLighting(
            SectionKey key,
            ByteBuffer lightGrid,
            SectionMetaLayout.LightUniformity uniformity,
            long frameIndex) {
        return updateSectionLighting(key, lightGrid, uniformity, frameIndex, 0);
    }

    /**
     * Distance-aware {@link #updateSectionLighting} engaging the {@code LightGrid} pressure valve
     * beyond {@code 16c} or at {@code >= 85%} occupancy.
     */
    public boolean updateSectionLighting(
            SectionKey key,
            ByteBuffer lightGrid,
            SectionMetaLayout.LightUniformity uniformity,
            long frameIndex,
            int chebyshevDist) {
        Objects.requireNonNull(key, "key");
        int primarySlot = tracker.findSectionSlot(key.sx(), key.sy(), key.sz());
        if (primarySlot < 0) {
            return false;
        }
        SectionMetaLayout.SectionMeta primaryMeta = tracker.metaAtSlot(primarySlot);
        int lightGridSlot = primaryMeta != null ? primaryMeta.lightGridSlot() : NO_LIGHT_GRID_SLOT;
        boolean isUniform = uniformity != null && uniformity.uniform();
        int lightByte = isUniform ? (uniformity.packedLightByte() & 0xFF) : 0;
        if (!isUniform && lightGridSlot == NO_LIGHT_GRID_SLOT) {
            if (governor.shouldUseLightGridValve(chebyshevDist)) {
                isUniform = true;
                lightByte = computeFallbackUniformLightByte(lightGrid);
            } else {
                lightGridSlot = lightGridSlotAllocator.allocateOne();
                if (lightGridSlot < 0) {
                    return false;
                }
            }
        }
        if (lightGridSlot != NO_LIGHT_GRID_SLOT && lightGrid != null) {
            poolWriter.writeLightGrid(lightGridSlot, lightGrid);
        }
        int lightFrame16 = resolveWorldFrame16(frameIndex);

        stampLightingOnSlot(
                primarySlot, lightGridSlot, lightFrame16, isUniform, lightByte, frameIndex);
        for (int cs : tracker.continuationSlots(primarySlot)) {
            stampLightingOnSlot(cs, lightGridSlot, lightFrame16, isUniform, lightByte, frameIndex);
        }
        return true;
    }

    /**
     * Returns the cached {@link SectionMetaLayout.SectionMeta} at {@code slot}, or {@code null}.
     */
    public SectionMetaLayout.SectionMeta sectionMetaAtSlot(int slot) {
        return tracker.metaAtSlot(slot);
    }

    /**
     * Returns any continuation {@code ownerSlot}s attached to {@code primarySlot} (empty for 1:1
     * sections).
     */
    public int[] continuationSlots(int primarySlot) {
        return tracker.continuationSlots(primarySlot);
    }

    /** Returns {@code true} iff at least one resident section currently has continuation slices. */
    public boolean hasAnyContinuations() {
        return tracker.hasAnyContinuations();
    }

    private void stampLightingOnSlot(
            int slot,
            int lightGridSlot,
            int lightFrame16,
            boolean isUniform,
            int lightByte,
            long frameIndex) {
        SectionMetaLayout.SectionMeta prev = tracker.metaAtSlot(slot);
        if (prev == null) {
            return;
        }
        int nextStamps =
                SectionMetaLayout.withLightModifyFrame16(prev.packedModifyStamps(), lightFrame16);
        int nextFlags =
                isUniform
                        ? (prev.lodAndFlags() | SectionMetaLayout.FLAG_UNIFORM_LIGHT)
                        : (prev.lodAndFlags() & ~SectionMetaLayout.FLAG_UNIFORM_LIGHT);
        int nextUniformAndBiome =
                SectionMetaLayout.withUniformLightByte(
                        prev.uniformLightAndReserved(), isUniform ? lightByte : 0);
        SectionMetaLayout.SectionMeta updated =
                new SectionMetaLayout.SectionMeta(
                        prev.sectionX(),
                        prev.sectionY(),
                        prev.sectionZ(),
                        prev.voxelQuadOffset(),
                        prev.voxelQuadCount(),
                        prev.generalQuadOffset(),
                        prev.generalQuadCount(),
                        nextStamps,
                        nextFlags,
                        lightGridSlot,
                        prev.stream1BoundsLow(),
                        prev.stream1BoundsHigh(),
                        prev.voxelDirEnd01(),
                        prev.voxelDirEnd23(),
                        prev.voxelDirEnd45(),
                        nextUniformAndBiome);
        poolWriter.writeSectionMeta(slot, updated);
        tracker.updateSlotMeta(slot, updated, frameIndex);
    }

    private int resolveWorldFrame16(long frameIndex) {
        int backendFrame16 = backend.currentWorldFrame16();
        return backendFrame16 >= 0 ? (backendFrame16 & 0xFFFF) : (int) (frameIndex & 0xFFFFL);
    }

    static int sliceCountFor(int quadCount) {
        return quadCount <= 0
                ? 0
                : (quadCount + SectionMetaLayout.MAX_QUADS_PER_SLICE - 1)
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
        if (biomePaletteSlot != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE
                && biomePaletteDedup.releaseSlot(biomePaletteSlot)) {
            biomePaletteSlotAllocator.freeOne(biomePaletteSlot);
        }
    }

    /**
     * Drains all COW-retired section slots/slabs whose {@code frameIndex + 3} GPU fence has
     * expired, staging {@code SectionMeta} {@code FLAG_ACTIVE = 0} writes in strictly ascending
     * {@code ownerSlot} order to eliminate {@code RingStagingBelt} overlap scans.
     */
    public int drainDeferredFrees(long frameIndex) {
        if (frameIndex > currentFrameIndex) {
            currentFrameIndex = frameIndex;
        }
        quarantineMetaBatch.clear();
        int drained = deferredFreeRing.drainExpired(currentFrameIndex, this::releaseRetiredBundle);
        if (drained > 0) {
            quarantineMetaBatch.flushZeroedSectionMeta(poolWriter);
            governor.updateAdmissionPressureState();
        }
        return drained;
    }

    long currentFrameIndex() {
        return currentFrameIndex;
    }

    void advanceFrameIndex(long frameIndex) {
        if (frameIndex > currentFrameIndex) {
            currentFrameIndex = frameIndex;
        }
    }

    void decrementLogicalGeneralQuads(int delta) {
        logicalGeneralQuads = Math.max(0, logicalGeneralQuads - delta);
    }

    /** Returns the number of retired section bundles awaiting {@code N+3} deferred reclamation. */
    public int deferredFreePendingCount() {
        return deferredFreeRing.pendingCount();
    }

    /**
     * Returns the highest utilization ratio in {@code [0.0, 1.0]} across all 5 dynamic Arena pools.
     */
    public double maxPoolUtilization() {
        return governor.maxPoolUtilization();
    }

    /**
     * Returns the highest utilization ratio in {@code [0.0, 1.0]} across the 3 Arena pools used by
     * {@code LOD >= 1} horizon sections ({@code SECTION_SLOT}, {@code VOXEL_QUADS}, {@code
     * BIOME_PALETTE_SLOT}), excluding {@code LOD 0}-only {@code GENERAL_QUADS} and {@code
     * LIGHT_GRID_SLOT}.
     */
    public double maxHorizonPoolUtilization() {
        return governor.maxHorizonPoolUtilization();
    }

    /** Returns cumulative hard allocation failures (excluding Schmidt-trigger pause rejections). */
    public long nonPausedAllocationFailureCount() {
        return governor.nonPausedAllocationFailureCount();
    }

    /** Returns cumulative Schmidt-trigger admission pause rejections across all pools. */
    public long pausedAdmissionRejectCount() {
        return governor.pausedAdmissionRejectCount();
    }

    /**
     * Returns cumulative {@code LOD 0} sections evicted by pool pressure or buddy/clock
     * reclamation.
     */
    public long lod0PressureEvictionCount() {
        return governor.lod0PressureEvictionCount();
    }

    /**
     * Evaluates and returns Schmidt-trigger admission pause state across all 5 Arena pools ({@code
     * >= 85%} / {@code <= 75%}).
     */
    public boolean isAdmissionPaused() {
        return governor.isAdmissionPaused();
    }

    /**
     * Evaluates Schmidt-trigger admission pause strictly across the 3 pools used by {@code LOD >=
     * 1} horizon sections ({@code SECTION_SLOT}, {@code VOXEL_QUADS}, {@code BIOME_PALETTE_SLOT})
     * so {@code LOD 0}-only {@code GENERAL_QUADS} foliage pressure never halts out-of-RD horizon
     * streaming.
     */
    public boolean isHorizonAdmissionPaused() {
        return governor.isHorizonAdmissionPaused();
    }

    /**
     * Returns integer utilization percentages [0..100] for VOXEL_QUADS, GENERAL_QUADS, and
     * LIGHT_GRID_SLOT.
     */
    public int voxelPoolUtilizationPct() {
        return governor.poolUtilizationPct(EvictionPoolKind.VOXEL_QUADS);
    }

    public int generalPoolUtilizationPct() {
        return governor.poolUtilizationPct(EvictionPoolKind.GENERAL_QUADS);
    }

    public int lightGridPoolUtilizationPct() {
        return governor.poolUtilizationPct(EvictionPoolKind.LIGHT_GRID_SLOT);
    }

    /**
     * Returns compact per-pool utilization percentages and deferred-free queue depth for live
     * diagnostics.
     */
    public String poolUtilizationSummary() {
        return governor.poolUtilizationSummary();
    }

    private void releaseRetiredBundle(DeferredArenaFreeRing.RetiredBundle b) {
        if (b.voxelCount() > 0) {
            voxelQuadAllocator.free(b.voxelOffset(), b.voxelCount());
        }
        if (b.generalCount() > 0) {
            generalQuadAllocator.free(b.generalOffset(), b.generalCount());
        }
        releaseAllocatedAux(b.lightGridSlot(), b.biomePaletteSlot());
        if (b.primarySlot() >= 0) {
            sectionSlotAllocator.freeOne(b.primarySlot());
            quarantineMetaBatch.add(b.primarySlot());
        }
        for (int cs : b.continuationSlots()) {
            sectionSlotAllocator.freeOne(cs);
            quarantineMetaBatch.add(cs);
        }
    }

    /**
     * Returns the dynamic global {@code LOD 1..2} Stream-1 quad quota: {@code min(1.50M, 0.70 *
     * freeAboveLod0)}.
     */
    public int globalLod12GeneralQuota() {
        return governor.globalLod12GeneralQuota();
    }

    /**
     * Returns {@code true} when {@code GENERAL_QUADS} utilization is at or below {@code 62%} for
     * lazy re-hydration.
     */
    public boolean isStream1RehydrateEligible() {
        return governor.isStream1RehydrateEligible(false);
    }

    /**
     * Returns {@code true} when {@code GENERAL_QUADS} allows stripped Stream-1 re-hydration ({@code
     * <= 62%} normally, or {@code < 72%} when Spyglass borrow mode is active).
     */
    public boolean isStream1RehydrateEligible(boolean spyglassActive) {
        return governor.isStream1RehydrateEligible(spyglassActive);
    }

    /**
     * Collects primary slots whose {@code LOD 1..2} Stream-1 proxies were stripped and await lazy
     * re-hydration.
     */
    public int collectRehydratableStrippedSlots(int[] outSlots) {
        return governor.collectRehydratableStrippedSlots(outSlots, false);
    }

    /**
     * Collects stripped {@code LOD 1..2} slots eligible for re-hydration under normal or Spyglass
     * {@code 62-72%} mode.
     */
    public int collectRehydratableStrippedSlots(int[] outSlots, boolean spyglassActive) {
        return governor.collectRehydratableStrippedSlots(outSlots, spyglassActive);
    }

    /**
     * Returns cumulative {@code LOD >= 1} uploads admitted Stream-0-only under {@code
     * GENERAL_QUADS} pressure.
     */
    public long stream0OnlyAdmissionCount() {
        return governor.stream0OnlyAdmissionCount();
    }

    /**
     * Enables or disables GPU Hi-Z visibility-feedback classification for occlusion-priority
     * stripping/eviction.
     */
    public void setGpuVisibilityFeedbackActive(boolean active) {
        governor.setGpuVisibilityFeedbackActive(active);
    }

    /**
     * Records that {@code slot} (primary or continuation) survived GPU Hi-Z culling on {@code
     * frameIndex}.
     */
    public void markGpuSectionVisible(int slot, long frameIndex) {
        tracker.recordGpuVisibility(slot, frameIndex);
    }

    /**
     * Returns the last GPU-visible frame index recorded for {@code primarySlot}, or {@link
     * Integer#MIN_VALUE}.
     */
    public int lastGpuVisibleFrameAt(int primarySlot) {
        return tracker.lastGpuVisibleFrameAt(primarySlot);
    }

    /**
     * Returns {@code true} if {@code primarySlot} is currently classified GPU-occluded at {@code
     * frameIndex}.
     */
    public boolean isGpuOccluded(int primarySlot, long frameIndex) {
        return governor.isGpuOccluded(primarySlot, frameIndex);
    }

    /**
     * Returns {@code true} when admission is paused ({@code >= 85%}) OR proactive {@code >= 72%}
     * Stream-1 strip applies.
     */
    public boolean needsProactivePressureRelief() {
        return governor.needsProactivePressureRelief();
    }

    /**
     * Performs in-place Stream-1-only stripping on {@code LOD >= 1} sections in strict 5-tier order
     * ({@code Out-of-Frustum LOD2 -> Out-of-Frustum LOD1 -> GPU-Occluded -> In-Frustum LOD2 ->
     * In-Frustum LOD1}), keeping Stream-0 terrain 100% resident and never touching {@code LOD 0}.
     */
    public int stripLodGeneralQuadsInPlace(
            int targetQuads,
            boolean immediateReclaim,
            SectionKey protectedKey,
            long[] pinnedNodeKeys,
            int pinnedCount,
            SectionCoordPredicate inFrustumFn,
            SectionCoordToInt chebyshevDistFn) {
        LongPredicate nodeFrustum =
                inFrustumFn != null
                        ? nk ->
                                inFrustumFn.test(
                                        PackedNodeKey.originSectionX(nk),
                                        PackedNodeKey.originSectionY(nk),
                                        PackedNodeKey.originSectionZ(nk))
                        : null;
        return stripLodGeneralQuadsInPlace(
                targetQuads,
                immediateReclaim,
                protectedKey,
                -1,
                pinnedNodeKeys,
                pinnedCount,
                nodeFrustum,
                chebyshevDistFn);
    }

    /**
     * Node-aware overload testing full {@code 16 << nodeShift} super-node AABBs against the
     * frustum.
     */
    public int sectionP0CountAtSlot(int slot) {
        return tracker.p0CountAt(slot);
    }

    public boolean isSlotNeedingP0Stream0Fallback(int slot) {
        return tracker.needsP0Stream0Fallback(slot);
    }

    /**
     * Performs TLSF-legal two-tier Stream-1 stripping on {@code LOD >= 1} sections in strict 5-tier
     * order: Tier-A ({@code >= 72%}) frees {@code slotP0Count == 0} slabs whole; Tier-B ({@code >=
     * 78%}) copies {@code [0 .. p0Count)} into a fresh compact slab and frees the entire unmodified
     * old slab via {@code N+3 deferredFreeRing}, or marks {@code >= 85%} / pure-{@code P0} slots
     * for COW {@code uploadSection} + {@code retireNodes} Stream-0 {@code MAT_CLASS_GLASS} fallback
     * ({@code 0} allocator errors).
     */
    public int stripLodGeneralQuadsInPlace(
            int targetQuads,
            boolean immediateReclaim,
            SectionKey protectedKey,
            int protectedShift,
            long[] pinnedNodeKeys,
            int pinnedCount,
            LongPredicate inFrustumNodeFn,
            SectionCoordToInt chebyshevDistFn) {
        return governor.stripLodGeneralQuadsInPlace(
                targetQuads,
                immediateReclaim,
                protectedKey,
                protectedShift,
                pinnedNodeKeys,
                pinnedCount,
                inFrustumNodeFn,
                chebyshevDistFn);
    }

    /**
     * Records a 0-quad section without consuming any GPU {@code sectionSlot} or PCIe upload
     * bandwidth.
     */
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

    /**
     * Stamps CPU-only {@code NONE_VISIBLE} empty occluders inside {@code [winMin..winMin+dim)} into
     * {@code outWindow}.
     */
    public void stampOpaqueEmptyIntoWindow(
            int winMinX,
            int winMinY,
            int winMinZ,
            int dimXz,
            int dimY,
            int[] outWindow,
            int sentinel) {
        tracker.stampOpaqueEmptyIntoWindow(
                winMinX, winMinY, winMinZ, dimXz, dimY, outWindow, sentinel);
    }

    /**
     * @return configured maximum resident section capacity.
     */
    public int maxResidentSections() {
        return maxResidentSections;
    }

    /**
     * Evicts farthest/coarsest victims via N+3 deferred free when admission is paused at {@code >=
     * 85%}.
     */
    public int evictPressureVictims(
            long frameIndex,
            int maxVictimSections,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn) {
        SectionCoordPredicate safeFrustum =
                inFrustumFn != null
                        ? (sx, sy, sz) -> inFrustumFn.test(new SectionKey(sx, sy, sz))
                        : (_, _, _) -> false;
        SectionCoordToInt safeDist =
                chebyshevDistFn != null
                        ? (sx, sy, sz) -> chebyshevDistFn.applyAsInt(new SectionKey(sx, sy, sz))
                        : (_, _, _) -> 0;
        return evictPressureVictims(frameIndex, maxVictimSections, safeFrustum, safeDist);
    }

    /**
     * Zero-allocation overload of {@link #evictPressureVictims} that progressively drains pressured
     * pools across N+3 cycles while strictly protecting visible in-frustum {@code LOD 0} sections.
     */
    public int evictPressureVictims(
            long frameIndex,
            int maxVictimSections,
            SectionCoordPredicate inFrustumFn,
            SectionCoordToInt chebyshevDistFn) {
        LongPredicate nodeFrustum =
                inFrustumFn != null
                        ? nk ->
                                inFrustumFn.test(
                                        PackedNodeKey.originSectionX(nk),
                                        PackedNodeKey.originSectionY(nk),
                                        PackedNodeKey.originSectionZ(nk))
                        : nk -> false;
        return evictPressureVictimsByNode(
                frameIndex, maxVictimSections, nodeFrustum, chebyshevDistFn);
    }

    /**
     * Node-aware zero-allocation pressure eviction testing full {@code 16 << nodeShift} super-node
     * AABBs.
     */
    public int evictPressureVictimsByNode(
            long frameIndex,
            int maxVictimSections,
            LongPredicate inFrustumNodeFn,
            SectionCoordToInt chebyshevDistFn) {
        return governor.evictPressureVictimsByNode(
                frameIndex, maxVictimSections, inFrustumNodeFn, chebyshevDistFn);
    }

    /**
     * Evicts farthest/out-of-frustum retained {@code L0_LIVE} sections beyond {@code liveRdDist}
     * when pool utilization reaches {@link #PRESSURE_LOW_WATER} ({@code 75%}), allowing retained
     * {@code L0_LIVE} columns to remain resident past {@code RD} under low pressure without
     * breaking {@code ResidencyTier} isolation.
     */
    public int evictRetainedLod0UnderPressure(
            long frameIndex,
            int liveRdDist,
            int maxVictimSections,
            LongPredicate inFrustumNodeFn,
            SectionCoordToInt chebyshevDistFn) {
        return governor.evictRetainedLod0UnderPressure(
                frameIndex, liveRdDist, maxVictimSections, inFrustumNodeFn, chebyshevDistFn);
    }

    public boolean evictSection(SectionKey key) {
        int slot = tracker.findSectionSlot(key.sx(), key.sy(), key.sz());
        return slot >= 0 && evictSlotInternal(slot, null, false, EvictionReason.EXPLICIT) >= 0;
    }

    /**
     * Evicts a single resident node (any {@code nodeShift = 0..4} and {@code ResidencyTier}) by its
     * tiered key.
     */
    public boolean evictNode(long nodeKey) {
        int slot = tracker.findNodeSlot(nodeKey);
        return slot >= 0
                && evictSlotInternal(slot, null, false, EvictionReason.EXPLICIT, null) >= 0;
    }

    /**
     * Retires a batch of tiered horizon/live nodes through {@code N+3} quarantine.
     *
     * @return number of resident nodes scheduled for {@code N+3} retirement
     */
    public int retireNodes(long[] tieredNodeKeys) {
        if (tieredNodeKeys == null || tieredNodeKeys.length == 0) {
            return 0;
        }
        int retired = 0;
        for (long nk : tieredNodeKeys) {
            int slot = tracker.findNodeSlot(nk);
            if (slot >= 0
                    && evictSlotInternal(slot, null, false, EvictionReason.SWAP_RETIRE, null)
                            >= 0) {
                retired++;
            }
        }
        return retired;
    }

    /**
     * Idempotently hides a resident primary {@code slot} (dormant nested parent) from active
     * traversal buckets without freeing VRAM slabs. Increments {@link #mutationVersion()} iff state
     * changed.
     */
    public boolean hideSlot(int primarySlot) {
        return tracker.hidePrimarySlot(primarySlot);
    }

    /**
     * Idempotently un-hides a dormant hidden primary {@code slot}, returning it to active traversal
     * with {@code 0 B} VRAM allocation. Increments {@link #mutationVersion()} iff state changed.
     */
    public boolean unhideSlot(int primarySlot) {
        return tracker.unhidePrimarySlot(primarySlot);
    }

    /**
     * Idempotently hides the resident node identified by {@code tieredNodeKey} (dormant nested
     * parent).
     */
    public boolean hideNode(long tieredNodeKey) {
        int slot = tracker.findNodeSlot(tieredNodeKey);
        return slot >= 0 && tracker.hidePrimarySlot(slot);
    }

    /** Idempotently un-hides the dormant node identified by {@code tieredNodeKey}. */
    public boolean unhideNode(long tieredNodeKey) {
        int slot = tracker.findNodeSlot(tieredNodeKey);
        return slot >= 0 && tracker.unhidePrimarySlot(slot);
    }

    /**
     * Batch idempotent hide for {@code CutSetDelta.hideKeys()}; returns count of slots that
     * transitioned.
     */
    public int hideNodes(long[] tieredNodeKeys) {
        if (tieredNodeKeys == null || tieredNodeKeys.length == 0) {
            return 0;
        }
        int changed = 0;
        for (long nk : tieredNodeKeys) {
            if (hideNode(nk)) {
                changed++;
            }
        }
        return changed;
    }

    /**
     * Batch idempotent unhide for {@code CutSetDelta.unhideKeys()}; returns count of slots that
     * transitioned.
     */
    public int unhideNodes(long[] tieredNodeKeys) {
        if (tieredNodeKeys == null || tieredNodeKeys.length == 0) {
            return 0;
        }
        int changed = 0;
        for (long nk : tieredNodeKeys) {
            if (unhideNode(nk)) {
                changed++;
            }
        }
        return changed;
    }

    /**
     * Returns {@code true} iff {@code primarySlot} is currently resident in dormant hidden state.
     */
    public boolean isSlotHidden(int primarySlot) {
        return tracker.isSlotHidden(primarySlot);
    }

    /**
     * Returns {@code true} iff {@code tieredNodeKey} is currently resident in dormant hidden state.
     */
    public boolean isNodeHidden(long tieredNodeKey) {
        int slot = tracker.findNodeSlot(tieredNodeKey);
        return slot >= 0 && tracker.isSlotHidden(slot);
    }

    /** Returns the count of resident dormant hidden primary slots. */
    public int hiddenSlotCount() {
        return tracker.hiddenSlotCount();
    }

    private int evictSlotInternal(
            int primarySlot,
            EvictionPoolKind measuredPool,
            boolean immediateColdReclaim,
            EvictionReason reason) {
        return evictSlotInternal(primarySlot, measuredPool, immediateColdReclaim, reason, null);
    }

    int evictSlotInternal(
            int primarySlot,
            EvictionPoolKind measuredPool,
            boolean immediateColdReclaim,
            EvictionReason reason,
            QuarantineMetaBatchSorter metaBatch) {
        if (!tracker.isActive(primarySlot)) {
            return -1;
        }
        long evictedNodeKey = tracker.nodeKeyAtSlot(primarySlot);
        int evictedLod = tracker.sectionLod(primarySlot);
        int sx = tracker.sectionX(primarySlot);
        int sy = tracker.sectionY(primarySlot);
        int sz = tracker.sectionZ(primarySlot);
        int voxelOffset = tracker.voxelOffsetAt(primarySlot);
        int voxelCount = tracker.voxelCountAt(primarySlot);
        int generalOffset = tracker.generalOffsetAt(primarySlot);
        int generalCount = tracker.generalCountAt(primarySlot);
        SectionMetaLayout.SectionMeta existingMeta = tracker.metaAtSlot(primarySlot);
        int lightGridSlot =
                existingMeta != null ? existingMeta.lightGridSlot() : NO_LIGHT_GRID_SLOT;
        int biomePaletteSlot =
                existingMeta != null
                        ? SectionMetaLayout.unpackBiomePaletteSlot(
                                existingMeta.uniformLightAndReserved())
                        : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
        int[] contSlots = tracker.continuationSlots(primarySlot);
        if (!tracker.removePrimarySlot(primarySlot)) {
            return -1;
        }
        stream1Audit.removeSection(primarySlot);
        logicalVoxelQuads -= voxelCount;
        logicalGeneralQuads -= generalCount;

        int retireBiomeSlot =
                (biomePaletteSlot != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE
                                && biomePaletteDedup.releaseSlot(biomePaletteSlot))
                        ? biomePaletteSlot
                        : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
        int measured = 0;
        if (immediateColdReclaim) {
            int voxelMerged = voxelQuadAllocator.freeAndMergedLength(voxelOffset, voxelCount);
            int generalMerged =
                    generalQuadAllocator.freeAndMergedLength(generalOffset, generalCount);
            int lightMerged =
                    lightGridSlot != NO_LIGHT_GRID_SLOT
                            ? lightGridSlotAllocator.freeOne(lightGridSlot)
                            : 0;
            int biomeMerged =
                    retireBiomeSlot != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE
                            ? biomePaletteSlotAllocator.freeOne(retireBiomeSlot)
                            : 0;
            int slotMerged = sectionSlotAllocator.freeOne(primarySlot);
            for (int cs : contSlots) {
                slotMerged = Math.max(slotMerged, sectionSlotAllocator.freeOne(cs));
            }
            if (metaBatch != null) {
                metaBatch.addAll(primarySlot, contSlots);
            } else if (contSlots.length == 0) {
                poolWriter.zeroSectionMetaSlot(primarySlot);
            } else {
                QuarantineMetaBatchSorter immediateBatch = governor.immediateEvictMetaBatch();
                immediateBatch.clear();
                immediateBatch.addAll(primarySlot, contSlots);
                immediateBatch.flushZeroedSectionMeta(poolWriter);
            }
            governor.updateAdmissionPressureState();
            if (measuredPool != null) {
                measured =
                        switch (measuredPool) {
                            case SECTION_SLOT -> slotMerged;
                            case VOXEL_QUADS -> voxelMerged;
                            case GENERAL_QUADS -> generalMerged;
                            case LIGHT_GRID_SLOT -> lightMerged;
                            case BIOME_PALETTE_SLOT -> biomeMerged;
                        };
            }
        } else {
            deferredFreeRing.enqueue(
                    primarySlot,
                    contSlots,
                    voxelOffset,
                    voxelCount,
                    generalOffset,
                    generalCount,
                    lightGridSlot,
                    retireBiomeSlot,
                    currentFrameIndex);
        }
        if (PackedNodeKey.nodeShift(evictedNodeKey) > 0) {
            superNodeEvictionVersion++;
        }
        if (ArenaTierKeys.isL0Live(evictedNodeKey)) {
            Consumer<SectionKey> listener = evictionListener;
            if (listener != null) {
                listener.accept(new SectionKey(sx, sy, sz));
            }
            DetailedEvictionListener detailed = detailedEvictionListener;
            if (detailed != null) {
                detailed.onSectionEvicted(sx, sy, sz, evictedLod, reason);
            }
        }
        return measured;
    }

    public void setEvictionListener(Consumer<SectionKey> listener) {
        this.evictionListener = listener;
    }

    /** Registers a typed zero-allocation listener for {@code nodeShift == 0} arena evictions. */
    public void setDetailedEvictionListener(DetailedEvictionListener listener) {
        this.detailedEvictionListener = listener;
    }

    public void touchSectionSlots(int[] slots, int count, long frameIndex) {
        tracker.touchSectionSlots(slots, count, frameIndex);
    }

    public void touchSectionSlotsStrided(
            int[] slots, int count, long frameIndex, int stride, int phase) {
        tracker.touchSectionSlotsStrided(slots, count, frameIndex, stride, phase);
    }

    public long slotLastUsedFrame(int slot) {
        return tracker.slotLastUsedFrame(slot);
    }

    public long mutationVersion() {
        return tracker.mutationVersion();
    }

    /** Monotonic counter incremented ONLY when a {@code nodeShift > 0} super-node is evicted. */
    public long superNodeEvictionVersion() {
        return superNodeEvictionVersion;
    }

    public boolean applyMutationDeltasToWindow(
            long fromVersionExclusive,
            int winMinX,
            int winMinY,
            int winMinZ,
            int dimXz,
            int dimY,
            int[] slotWindow) {
        return tracker.applyMutationDeltasToWindow(
                fromVersionExclusive, winMinX, winMinY, winMinZ, dimXz, dimY, slotWindow);
    }

    public int evictOutOfRetentionWithGrace(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn) {
        return evictOutOfRetentionWithGrace(
                maxFrustumDist,
                outOfFrustumRetentionDist,
                minRetentionFloorDist,
                maxFrustumDist,
                currentFrame,
                outOfFrustumGraceFrames,
                inFrustumFn,
                chebyshevDistFn);
    }

    public int evictOutOfRetentionWithGrace(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            int maxLod0Dist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn) {
        return evictCollectedSlots(
                tracker.collectOutOfRetentionWithGraceSlots(
                        maxFrustumDist,
                        outOfFrustumRetentionDist,
                        minRetentionFloorDist,
                        maxLod0Dist,
                        currentFrame,
                        outOfFrustumGraceFrames,
                        inFrustumFn,
                        chebyshevDistFn),
                EvictionReason.RETENTION_SWEEP);
    }

    /** Zero-allocation node-aware retention eviction sweep testing full super-node AABBs. */
    public int evictOutOfRetentionWithGraceByNode(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            int maxLod0Dist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            LongPredicate inFrustumNodeFn,
            SectionCoordToInt chebyshevDistFn) {
        return evictCollectedSlots(
                tracker.collectOutOfRetentionWithGraceSlots(
                        maxFrustumDist,
                        outOfFrustumRetentionDist,
                        minRetentionFloorDist,
                        maxLod0Dist,
                        currentFrame,
                        outOfFrustumGraceFrames,
                        inFrustumNodeFn,
                        chebyshevDistFn,
                        false),
                EvictionReason.RETENTION_SWEEP);
    }

    /** Zero-allocation retention eviction sweep restricted strictly to {@code L0_LIVE} sections. */
    public int evictLod0OutOfRetentionWithGraceByNode(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            int maxLod0Dist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            LongPredicate inFrustumNodeFn,
            SectionCoordToInt chebyshevDistFn) {
        return evictCollectedSlots(
                tracker.collectOutOfRetentionWithGraceSlots(
                        maxFrustumDist,
                        outOfFrustumRetentionDist,
                        minRetentionFloorDist,
                        maxLod0Dist,
                        currentFrame,
                        outOfFrustumGraceFrames,
                        inFrustumNodeFn,
                        chebyshevDistFn,
                        true),
                EvictionReason.RETENTION_SWEEP);
    }

    /**
     * Zero-allocation primitive retention eviction sweep (avoids per-section {@link SectionKey}
     * boxing).
     */
    public int evictOutOfRetentionWithGrace(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            int maxLod0Dist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            SectionCoordPredicate inFrustumFn,
            SectionCoordToInt chebyshevDistFn) {
        return evictCollectedSlots(
                tracker.collectOutOfRetentionWithGraceSlots(
                        maxFrustumDist,
                        outOfFrustumRetentionDist,
                        minRetentionFloorDist,
                        maxLod0Dist,
                        currentFrame,
                        outOfFrustumGraceFrames,
                        inFrustumFn,
                        chebyshevDistFn),
                EvictionReason.RETENTION_SWEEP);
    }

    /**
     * Collects zero-allocation Stream-1 {@code lodClass x {<109m, >=109m}} counts relative to
     * camera.
     */
    public void collectStream1Audit(
            double camX, double camY, double camZ, int[] outNear16, int[] outFar16) {
        stream1Audit.collect(tracker, camX, camY, camZ, outNear16, outFar16);
    }

    /**
     * Returns an immutable {@link Stream1LodClassAudit.Snapshot} split at {@code 109 m} from
     * camera.
     */
    public Stream1LodClassAudit.Snapshot snapshotStream1Audit(
            double camX, double camY, double camZ) {
        return stream1Audit.snapshot(tracker, camX, camY, camZ);
    }

    public int activeSectionSlotBound() {
        return sectionSlotAllocator.activeBound();
    }

    /**
     * @return number of compacted active primary sections in {@link #activePrimarySlotsArray()}.
     */
    public int activePrimaryCount() {
        return tracker.size();
    }

    /**
     * @return dense array of active primary {@code ownerSlot}s in indices {@code [0 ..
     *     activePrimaryCount() - 1]}.
     */
    public int[] activePrimarySlotsArray() {
        return tracker.activeSlotsArray();
    }

    /**
     * @return dense array of packed {@code (sx, sy, sz, lod)} words aligned 1:1 with {@link
     *     #activePrimarySlotsArray()}.
     */
    public long[] activePrimaryPackedPosLodArray() {
        return tracker.activePackedPosLodArray();
    }

    /**
     * @return dense array of packed {@link PackedNodeKey} words aligned 1:1 with {@link
     *     #activePrimarySlotsArray()}.
     */
    public long[] activePrimaryNodeKeysArray() {
        return tracker.activeNodeKeysArray();
    }

    public static int unpackPackedX(long packedPosLod) {
        return ArenaResidentTracker.unpackX(packedPosLod);
    }

    public static int unpackPackedY(long packedPosLod) {
        return ArenaResidentTracker.unpackY(packedPosLod);
    }

    public static int unpackPackedZ(long packedPosLod) {
        return ArenaResidentTracker.unpackZ(packedPosLod);
    }

    public static int unpackPackedLod(long packedPosLod) {
        return ArenaResidentTracker.unpackLod(packedPosLod);
    }

    public boolean containsSection(int sx, int sy, int sz) {
        return tracker.containsSection(sx, sy, sz);
    }

    public int findSectionSlot(int sx, int sy, int sz) {
        return tracker.findSectionSlot(sx, sy, sz);
    }

    public int findNodeSlot(long nodeKey) {
        return tracker.findNodeSlot(nodeKey);
    }

    public ResidentSection residentAtSlot(int ownerSlot) {
        return tracker.residentAtSlot(ownerSlot);
    }

    public int sectionLodAtSlot(int ownerSlot) {
        return tracker.sectionLod(ownerSlot);
    }

    public int allocatedVoxelQuadSlots() {
        return logicalVoxelQuads;
    }

    public int allocatedGeneralQuadSlots() {
        return logicalGeneralQuads;
    }

    public int voxelQuadCapacity() {
        return voxelQuadAllocator.capacity();
    }

    public int voxelQuadUsedSlots() {
        return voxelQuadAllocator.usedSlots();
    }

    public int generalQuadCapacity() {
        return generalQuadAllocator.capacity();
    }

    public int generalQuadUsedSlots() {
        return generalQuadAllocator.usedSlots();
    }

    public int sectionSlotsUsed() {
        return sectionSlotAllocator.capacity() - sectionSlotAllocator.freeSlots();
    }

    public int lightGridCapacity() {
        return lightGridSlotAllocator.capacity();
    }

    public int lightGridUsedSlots() {
        return lightGridSlotAllocator.capacity() - lightGridSlotAllocator.freeSlots();
    }

    public int biomePaletteCapacity() {
        return biomePaletteSlotAllocator.capacity();
    }

    public int biomePaletteUsedSlots() {
        return biomePaletteSlotAllocator.capacity() - biomePaletteSlotAllocator.freeSlots();
    }

    public int quarantinePendingSlots() {
        return (int)
                deferredFreeRing.pendingPoolUnits(
                        EvictionPoolKind.SECTION_SLOT,
                        voxelQuadAllocator,
                        generalQuadAllocator,
                        NO_LIGHT_GRID_SLOT,
                        SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);
    }

    public boolean hasActiveStaticGeneralQuads() {
        return logicalGeneralQuads > 0;
    }

    public short visibilityMask(int slot) {
        return tracker.visibilityMask(slot);
    }

    public short[] visibilityMasksArray() {
        return tracker.visibilityMasksArray();
    }

    public int regionBucketCount() {
        return tracker.regionBucketCount();
    }

    public ArenaRegionBuckets.RegionBucket[] regionBucketsArray() {
        return tracker.regionBucketsArray();
    }

    public int minResidentY() {
        return tracker.minResidentY();
    }

    public int maxResidentY() {
        return tracker.maxResidentY();
    }

    public int residentCount() {
        return tracker.size();
    }

    public int residentFine1mSlots() {
        return tracker.residentFine1mSlots();
    }

    public int sectionLodAndFlagsAtSlot(int slot) {
        SectionMetaLayout.SectionMeta m = tracker.metaAtSlot(slot);
        return m != null ? m.lodAndFlags() : 0;
    }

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

    public int sectionLod(int slot) {
        return tracker.sectionLod(slot);
    }

    /** Evicts all resident sections belonging to chunk column {@code (chunkX, chunkZ)}. */
    public int evictChunkColumn(int chunkX, int chunkZ) {
        int count = tracker.collectChunkColumnSlots(chunkX, chunkZ);
        return evictCollectedSlots(count, EvictionReason.CHUNK_UNLOAD);
    }

    private int evictCollectedSlots(int count, EvictionReason reason) {
        int[] slots = tracker.evictionSlotScratch();
        int evicted = 0;
        for (int i = 0; i < count; i++) {
            if (evictSlotInternal(slots[i], null, false, reason) >= 0) {
                evicted++;
            }
        }
        return evicted;
    }

    /**
     * Clears all resident state, drains deferred frees, zeroes active GPU SectionMeta entries, and
     * resets allocators.
     */
    public void reset() {
        resetInternal(true);
    }

    private void resetInternal(boolean zeroGpuSectionMeta) {
        int[] maxSlotHolder = {-1};
        deferredFreeRing.drainAll(b -> {
            if (b.voxelCount() > 0) {
                voxelQuadAllocator.free(b.voxelOffset(), b.voxelCount());
            }
            if (b.generalCount() > 0) {
                generalQuadAllocator.free(b.generalOffset(), b.generalCount());
            }
            releaseAllocatedAux(b.lightGridSlot(), b.biomePaletteSlot());
            if (b.primarySlot() >= 0) {
                sectionSlotAllocator.freeOne(b.primarySlot());
                if (b.primarySlot() > maxSlotHolder[0]) {
                    maxSlotHolder[0] = b.primarySlot();
                }
            }
            for (int cs : b.continuationSlots()) {
                if (cs >= 0) {
                    sectionSlotAllocator.freeOne(cs);
                    if (cs > maxSlotHolder[0]) {
                        maxSlotHolder[0] = cs;
                    }
                }
            }
        });
        int activeCount = tracker.size();
        int[] active = tracker.activeSlotsArray();
        int maxSlot = maxSlotHolder[0];
        for (int i = 0; i < activeCount; i++) {
            int primarySlot = active[i];
            if (primarySlot > maxSlot) {
                maxSlot = primarySlot;
            }
            for (int cs : tracker.continuationSlots(primarySlot)) {
                if (cs > maxSlot) {
                    maxSlot = cs;
                }
            }
        }
        if (zeroGpuSectionMeta && maxSlot >= 0) {
            poolWriter.zeroSectionMetaRange(0, maxSlot + 1);
        }
        tracker.clear();
        stream1Audit.clear();
        sectionSlotAllocator.reset();
        voxelQuadAllocator.reset();
        generalQuadAllocator.reset();
        lightGridSlotAllocator.reset();
        biomePaletteSlotAllocator.reset();
        biomePaletteDedup.reset();
        logicalVoxelQuads = 0;
        logicalGeneralQuads = 0;
        governor.reset();
        superNodeEvictionVersion = 0L;
    }

    @Override
    public void close() {
        resetInternal(false);
        backend.destroyAll();
    }
}
