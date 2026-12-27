package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.streaming.SectionSourceKind;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.lod.CanonicalColumnSectionCarrier;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.ColumnEmptyMaskView;
import dev.voxelc.lod.ir.SectionVisualIR;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Authoritative main-thread COW section streaming driver connecting {@link WorldStreamingScheduler}
 * to {@link TerrainCoordinator} via microsecond {@link CowSectionSnapshot} pushes ({@code FR-4}).
 *
 * <p>Holds zero {@code RenderSectionRegion} references and closes the full residency loop:
 *
 * <ul>
 *   <li>Gates main-thread snapshot polling by {@link TerrainCoordinator} queue headroom;
 *   <li>Re-dirties already-tracked horizontal neighbors on chunk load / biome update and
 *       face-adjacent neighbors on light updates;
 *   <li>Evicts old GPU slots cleanly whenever a previously resident section becomes all-air;
 *   <li>Commits residency solely from real GPU upload outcomes and restores dropped, slab-rejected,
 *       or retention-evicted still-loaded sections back to {@code STATE_DIRTY}.
 * </ul>
 */
public final class CowSectionStreamDriver {

    /** Maximum COW snapshots captured on the main client thread per frame. */
    public static final int DEFAULT_MAX_SNAPSHOTS_PER_FRAME = 48;

    /**
     * Minimum COW snapshots guaranteed per frame before enforcing the main-thread capture time
     * budget.
     */
    private static final int MIN_SNAPSHOTS_PER_FRAME = 1;

    /** Minimum COW snapshots guaranteed per frame during heavy live LOD 0 backlog bursts. */
    private static final int MIN_BURST_SNAPSHOTS_PER_FRAME = 2;

    /** Soft steady-state main-thread COW snapshot capture time budget ({@code 0.35 ms}). */
    private static final long MAX_SNAPSHOT_CAPTURE_BUDGET_NANOS = 350_000L;

    /**
     * Moderate-burst COW snapshot capture budget ({@code 0.40 ms}) when live dirty backlog is in
     * {@code [49, 511]}.
     */
    private static final long MODERATE_BURST_SNAPSHOT_CAPTURE_BUDGET_NANOS = 400_000L;

    /**
     * Heavy-burst COW snapshot capture budget ({@code 0.65 ms}) when live dirty backlog reaches
     * {@code >= 512} sections.
     */
    private static final long BURST_SNAPSHOT_CAPTURE_BUDGET_NANOS = 650_000L;

    /**
     * Warm moving-frame round-1 cutoff ({@code 160 us}): avoids entering a 2nd radial dirty poll
     * when already near cap.
     */
    private static final long WARM_ROUND1_BREAK_BUDGET_NANOS = 160_000L;

    /**
     * Bounded radial poll batch cap on warm moving frames (avoids scoring/cancelling excess slots
     * when 4-8 fit in the 220 us warm snapshot budget).
     */
    private static final int WARM_STEADY_POLL_BATCH_CAP = 8;

    /**
     * Extra poll rounds permitted while {@code dispatched < minSnapshots} to drain skipped
     * air/unlit/outer-LOD batches.
     */
    private static final int MAX_EMPTY_DRAIN_POLL_ROUNDS = 6;

    /**
     * Max non-sync-edit high-priority snapshots allowed past {@code captureBudgetNanos} on warm
     * frames.
     */
    private static final int WARM_MAX_HIGH_PRIO_OVER_BUDGET = 1;

    /**
     * Tighter unlit column drain cap on warm moving frames (bounded by {@link
     * #WARM_UNLIT_DRAIN_BUDGET_NANOS}).
     */
    private static final int WARM_MOVING_UNLIT_COLUMNS_PER_FRAME = 8;

    /**
     * Warm moving-frame time cap ({@code 80 us}) on unlit loaded-column draining after at least 1
     * column drains.
     */
    private static final long WARM_UNLIT_DRAIN_BUDGET_NANOS = 80_000L;

    /**
     * Strict Render-Thread time budget ({@code 0.32 ms}) for proactive in-RD L1 pre-baking on cold
     * chunks.
     */
    private static final long PROACTIVE_LOD1_CAPTURE_BUDGET_NANOS = 320_000L;

    /**
     * Minimum remaining snapshot budget ({@code 60 us}) required before attempting proactive
     * outer-ring L1 pre-bake.
     */
    private static final long MIN_SPARE_NANOS_FOR_PROACTIVE_LOD1 = 60_000L;

    /**
     * Visible unrendered surface threshold below which calm interior radial archival backfills the
     * player's disc.
     */
    private static final int CALM_INTERIOR_BACKFILL_SURFACE_THRESHOLD = 64;

    /**
     * Cap on unlit loaded columns drained per frame during flight (prevents chunk-arrival spikes).
     */
    private static final int MAX_UNLIT_COLUMNS_PER_FRAME = 16;

    /**
     * Expanded unlit drain cap when stationary/settling so post-teleport frontier rings drain
     * cleanly.
     */
    private static final int MAX_STATIONARY_UNLIT_COLUMNS_PER_FRAME = 64;

    /**
     * Horizontal speed threshold (blocks/sec) separating stationary unlit settle from flight
     * throttling.
     */
    private static final double STATIONARY_UNLIT_DRAIN_SPEED_THRESHOLD = 4.0;

    /**
     * Max frames a freshly-arrived in-range unlit column holds settle pending (prevents infinite
     * wait).
     */
    private static final long UNLIT_PENDING_MAX_WAIT_STEPS = 120L;

    /** Live in-range dirty backlog threshold activating moderate-burst COW snapshot capture. */
    private static final int BURST_DIRTY_BACKLOG_THRESHOLD = 48;

    /**
     * Heavy cold-burst dirty backlog threshold activating full {@code 0.65 ms} COW snapshot budget.
     */
    private static final int HEAVY_BURST_DIRTY_BACKLOG_THRESHOLD = 512;

    private static final int[] FACE_DX = {1, -1, 0, 0, 0, 0};
    private static final int[] FACE_DY = {0, 0, 1, -1, 0, 0};
    private static final int[] FACE_DZ = {0, 0, 0, 0, 1, -1};

    private static final SubchunkExtractor.ExtractedSection EMPTY_AIR_SECTION =
            new SubchunkExtractor.ExtractedSection(
                    new SectionSnapshot(
                            new boolean[18 * 18 * 18],
                            new boolean[18 * 18 * 18],
                            new boolean[18 * 18 * 18],
                            new byte[18 * 18 * 18],
                            new int[256],
                            0,
                            (_, _, _, _) -> new SectionSnapshot.FaceMaterial(0, 0, false)),
                    new long[64],
                    Stream1QuadList.EMPTY,
                    0,
                    0);

    private final WorldStreamingScheduler scheduler;
    private final long[] batchKeys = new long[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final byte[] batchLods = new byte[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final int[] batchFlags = new int[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final long[] batchGens = new long[WorldStreamingScheduler.MAX_POLL_BATCH];

    /**
     * Low archiver queue threshold allowing proactive in-RD L1 baking even for inner live chunks.
     */
    private static final int PROACTIVE_LOD1_LOW_QUEUE_THRESHOLD = 128;

    /**
     * Cap on proactive in-RD column-atomic L1 archive captures per frame (guards Stage-1 RT CPU).
     */
    private static final int MAX_PROACTIVE_LOD1_COLUMNS_PER_FRAME = 4;

    /**
     * Outer-ring columns scanned per frame for proactive L1 pre-baking when archiver queue is low.
     */
    private static final int PROACTIVE_OUTER_RING_PROBES_PER_FRAME = 24;

    private int minSecY = -4;
    private int maxSecY = 20;
    private boolean initialWorldSeeded;
    private final ProactiveColumnArchivePlanner proactiveArchivePlanner =
            new ProactiveColumnArchivePlanner();

    /**
     * Zero-allocation predicate querying whether {@code (sx, sy, sz)} already owns a GPU section
     * slot.
     */
    @FunctionalInterface
    public interface ResidentSectionPredicate {
        boolean isResident(int sx, int sy, int sz);
    }

    private volatile VclodRegionDiskCache vclodDiskCache;
    private volatile ResidentSectionPredicate residentSectionPredicate;
    private final LongOpenHashSet unlitLoadedColumns = new LongOpenHashSet(64);
    private final Long2LongOpenHashMap unlitColumnFirstSeenStep = new Long2LongOpenHashMap(64);
    private final Set<Long> inFlightArchiveColumns = ConcurrentHashMap.newKeySet();
    private final LongOpenHashSet knownLightReadyColumns = new LongOpenHashSet(256);
    private final ColumnEmptyMaskTable l0EmptyMaskTable = new ColumnEmptyMaskTable();
    private long unlitDrainStepCounter;
    private volatile boolean unlitDrainBacklogPending;
    private static final ThreadLocal<SectionVisualIR> ARCHIVE_IR_SCRATCH =
            ThreadLocal.withInitial(SectionVisualIR::new);

    public CowSectionStreamDriver() {
        this(new WorldStreamingScheduler());
    }

    public CowSectionStreamDriver(WorldStreamingScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.unlitColumnFirstSeenStep.defaultReturnValue(Long.MIN_VALUE);
    }

    /**
     * Attaches the {@code .vclod} LZ4 region disk cache for warm {@code LOD >= 1} hits and
     * write-behind persistence.
     */
    public void setVclodDiskCache(VclodRegionDiskCache cache) {
        this.vclodDiskCache = cache;
    }

    /**
     * Attaches a GPU-residency predicate so air sections can evict prior {@code .vclod} proxy
     * slots.
     */
    public void setResidentSectionPredicate(ResidentSectionPredicate predicate) {
        this.residentSectionPredicate = predicate;
    }

    public WorldStreamingScheduler scheduler() {
        return scheduler;
    }

    /**
     * Returns the read-only {@code 64b+} per-column {@code l0Known}/{@code l0CpuEmptyMask} view.
     */
    public ColumnEmptyMaskView l0EmptyMaskView() {
        return l0EmptyMaskTable;
    }

    /**
     * Prunes stale live {@code L0} column masks outside {@code maxCheb} chunks of {@code (camCx,
     * camCz)}.
     */
    public int pruneL0EmptyMaskOutsideRadius(int camCx, int camCz, int maxCheb) {
        return l0EmptyMaskTable.pruneOutsideChebyshev(camCx, camCz, maxCheb);
    }

    /**
     * Returns the mutable {@code 64b+} per-column {@code l0CpuEmptyMask} table (Render Thread /
     * tests).
     */
    public ColumnEmptyMaskTable l0EmptyMaskTable() {
        return l0EmptyMaskTable;
    }

    /**
     * Seeds the {@code 64b+} per-column {@code l0CpuEmptyMask} anchored at {@code levelMinSecY}
     * once a live chunk column is {@code lightReady}. Handles tall/modded worlds with {@code > 64}
     * vertical sections seamlessly: all-air sections are marked {@code (known=true, empty=true)}
     * immediately while non-air sections preserve any already-uploaded {@code L0} occupancy state.
     */
    public void seedColumnEmptyMaskOnLightReady(
            int chunkX, int chunkZ, int levelMinSecY, boolean[] sectionOnlyAir) {
        if (sectionOnlyAir == null || sectionOnlyAir.length == 0) {
            return;
        }
        int wordCount = (sectionOnlyAir.length + 63) >>> 6;
        long[] knownWords = new long[wordCount];
        long[] emptyWords = new long[wordCount];
        for (int i = 0; i < sectionOnlyAir.length; i++) {
            int sy = levelMinSecY + i;
            int wordIdx = i >>> 6;
            long bit = 1L << (i & 63);
            if (sectionOnlyAir[i]) {
                knownWords[wordIdx] |= bit;
                emptyWords[wordIdx] |= bit;
            } else if (l0EmptyMaskTable.isL0Occupied(chunkX, sy, chunkZ)) {
                knownWords[wordIdx] |= bit;
            }
        }
        l0EmptyMaskTable.setColumnMasks(chunkX, chunkZ, levelMinSecY, knownWords, emptyWords);
    }

    private static long packColumnCoord(int cx, int cz) {
        return (cx & 0xFFFF_FFFFL) | (((long) cz) << 32);
    }

    private boolean isColumnLightReadyCached(ClientLevel level, int cx, int cz) {
        if (level == null) {
            return true;
        }
        long key = packColumnCoord(cx, cz);
        if (knownLightReadyColumns.contains(key)) {
            return true;
        }
        boolean ready = isColumnLightReady(level, cx, cz);
        if (ready) {
            knownLightReadyColumns.add(key);
        }
        return ready;
    }

    /**
     * Authoritative MC 26.3 light-readiness check: {@code
     * ClientPacketListener.handleLevelChunkWithLight} installs {@code LevelChunk} into {@code
     * ClientChunkCache} before {@code ClientLevel.pollLightUpdates()} executes {@code
     * applyLightData} + {@code setLightEnabled(pos, true)} + {@code enableChunkLight}.
     */
    static boolean isColumnLightReady(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null) {
            return true;
        }
        int cached = FrameLightLayerCache.getCachedColumnLightReady(chunkX, chunkZ);
        if (cached >= 0) {
            return cached == 1;
        }
        var lightEngine = level.getLightEngine();
        if (lightEngine == null
                || !lightEngine.lightOnInColumn(SectionPos.getZeroNode(chunkX, chunkZ))) {
            FrameLightLayerCache.putCachedColumnLightReady(chunkX, chunkZ, false);
            return false;
        }
        if (!level.dimensionType().hasSkyLight()) {
            FrameLightLayerCache.putCachedColumnLightReady(chunkX, chunkZ, true);
            return true;
        }
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) {
            // Detached chunk (already removed from ClientChunkCache storage): ScalableLux
            // getAnyChunkNow() returns null -> getDataLayerData() returns null for all sections.
            // Reject so unload-time archiving never poisons subterranean sections with sky=15.
            FrameLightLayerCache.putCachedColumnLightReady(chunkX, chunkZ, false);
            return false;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int minSectionY = level.getMinSectionY();
        int maxSectionY = level.getMaxSectionY();
        int topNonAirSy = resolveTopNonAirSy(sections, minSectionY);
        var skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        boolean ready =
                CowSectionLightHaloPacker.isColumnLightReady(
                        true,
                        true,
                        minSectionY,
                        maxSectionY,
                        topNonAirSy,
                        hasAnyOccludingSection(sections),
                        skyListener != null
                                ? sy ->
                                        FrameLightLayerCache.getSkyLayer(
                                                skyListener, chunkX, sy, chunkZ)
                                : null);
        FrameLightLayerCache.putCachedColumnLightReady(chunkX, chunkZ, ready);
        return ready;
    }

    private static boolean hasAnyOccludingSection(LevelChunkSection[] sections) {
        if (sections == null) {
            return false;
        }
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection sec = sections[i];
            if (sec != null && !sec.hasOnlyAir() && sec.maybeHas(BlockState::canOcclude)) {
                return true;
            }
        }
        return false;
    }

    static int resolveTopNonAirSy(LevelChunkSection[] sections, int levelMinSecY) {
        if (sections == null) {
            return WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
        }
        for (int i = sections.length - 1; i >= 0; i--) {
            LevelChunkSection sec = sections[i];
            if (sec != null && !sec.hasOnlyAir()) {
                return levelMinSecY + i;
            }
        }
        return WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
    }

    /**
     * Marks all non-air sections (and any air sections replacing a previously resident GPU slot) of
     * a newly loaded chunk column dirty, and re-dirties already-tracked sections in the 8 adjacent
     * horizontal chunk columns so chunk-border faces, AO, fluids, and 18^3 CTM halos heal.
     */
    public void onChunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null) {
            scheduler.onChunkColumnLoaded(chunkX, chunkZ, minSecY, maxSecY);
            dirtyTrackedHorizontalNeighbors(
                    chunkX, chunkZ, minSecY, maxSecY, WorldSectionResidencyTable.DIRTY_GEO);
            return;
        }
        updateVerticalBounds(level);
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        int topNonAirSy = WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
        boolean lightReady = isColumnLightReady(level, chunkX, chunkZ);
        // Top-down iteration records topNonAirSy on the first non-air section so dual-tier radial
        // classification immediately separates visible surface sections from deep caves on
        // insertion.
        for (int i = sections.length - 1; i >= 0; i--) {
            int sy = levelMinSecY + i;
            LevelChunkSection sec = sections[i];
            boolean onlyAir = (sec == null || sec.hasOnlyAir());
            if (!onlyAir) {
                if (topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                    topNonAirSy = sy;
                    scheduler.setColumnTopSectionY(chunkX, chunkZ, topNonAirSy);
                }
                if (lightReady) {
                    scheduler.onSectionDirty(
                            chunkX, sy, chunkZ, WorldSectionResidencyTable.DIRTY_GEO);
                }
            } else if (lightReady) {
                // If a chunk packet (or prior .vclod proxy) left a GPU slot for an now-air section,
                // re-dirty to evict ghost geometry.
                long key = PackedNodeKey.packLod0(chunkX, sy, chunkZ);
                var gpuPred = this.residentSectionPredicate;
                if (scheduler.residency().hasGpuSlot(key)
                        || scheduler.residency().stateOf(key)
                                == WorldSectionResidencyTable.STATE_IN_FLIGHT
                        || (gpuPred != null && gpuPred.isResident(chunkX, sy, chunkZ))) {
                    scheduler.onSectionDirty(
                            chunkX, sy, chunkZ, WorldSectionResidencyTable.DIRTY_GEO);
                }
            }
        }
        if (topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
            scheduler.setColumnTopSectionY(chunkX, chunkZ, topNonAirSy);
        }
        long colPacked = PackedNodeKey.packLod0(chunkX, 0, chunkZ);
        if (lightReady) {
            knownLightReadyColumns.add(packColumnCoord(chunkX, chunkZ));
            unlitLoadedColumns.remove(colPacked);
            unlitColumnFirstSeenStep.remove(colPacked);
            seedColumnEmptyMaskFromSections(chunkX, chunkZ, levelMinSecY, sections);
            dirtyNeighborsWithSharedBoundaryDelta(level, chunkX, chunkZ, sections, levelMinSecY);
        } else {
            knownLightReadyColumns.remove(packColumnCoord(chunkX, chunkZ));
            if (unlitLoadedColumns.add(colPacked)) {
                unlitColumnFirstSeenStep.putIfAbsent(colPacked, unlitDrainStepCounter);
            }
            unlitDrainBacklogPending = true;
        }
    }

    private void seedColumnEmptyMaskFromSections(
            int chunkX, int chunkZ, int levelMinSecY, LevelChunkSection[] sections) {
        if (sections == null || sections.length == 0) {
            return;
        }
        boolean[] airFlags = new boolean[sections.length];
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection sec = sections[i];
            airFlags[i] = (sec == null || sec.hasOnlyAir());
        }
        seedColumnEmptyMaskOnLightReady(chunkX, chunkZ, levelMinSecY, airFlags);
    }

    /**
     * Marks the {@code 3×3} chunk neighborhood biome-dirty upon {@code
     * ClientChunkCache.replaceBiomes}.
     */
    public void onBiomesReplaced(int chunkX, int chunkZ) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int sy = minSecY; sy <= maxSecY; sy++) {
                    scheduler.onTrackedSectionDirty(
                            chunkX + dx, sy, chunkZ + dz, WorldSectionResidencyTable.DIRTY_BIOME);
                }
            }
        }
    }

    /**
     * Evicts an unloaded chunk column from the authoritative residency table and {@code
     * l0CpuEmptyMask}.
     */
    public void onChunkUnload(int chunkX, int chunkZ) {
        long colPacked = PackedNodeKey.packLod0(chunkX, 0, chunkZ);
        knownLightReadyColumns.remove(packColumnCoord(chunkX, chunkZ));
        unlitLoadedColumns.remove(colPacked);
        unlitColumnFirstSeenStep.remove(colPacked);
        l0EmptyMaskTable.removeColumn(chunkX, chunkZ);
        scheduler.onChunkColumnUnloaded(chunkX, chunkZ, minSecY, maxSecY);
    }

    /**
     * Unloads a live chunk column from streaming scheduler &amp; light tracking while preserving
     * its {@code l0CpuEmptyMask} so retained {@code L0_LIVE} VRAM geometry keeps suppressing
     * overlapping horizon geometry until the atomic {@code L0 -> L1} handoff completes.
     */
    public void onChunkUnloadRetainingL0Mask(int chunkX, int chunkZ) {
        long colPacked = PackedNodeKey.packLod0(chunkX, 0, chunkZ);
        knownLightReadyColumns.remove(packColumnCoord(chunkX, chunkZ));
        unlitLoadedColumns.remove(colPacked);
        unlitColumnFirstSeenStep.remove(colPacked);
        scheduler.onChunkColumnUnloaded(chunkX, chunkZ, minSecY, maxSecY);
    }

    /**
     * Returns {@code true} while a column-atomic {@code L1} archive job is still queued/running for
     * {@code (cx, cz)}.
     */
    public boolean isColumnArchiveInFlight(int chunkX, int chunkZ) {
        return inFlightArchiveColumns.contains(PackedNodeKey.columnKey(0, chunkX, chunkZ));
    }

    /**
     * Returns the number of live chunk columns currently queued/running for column-atomic {@code
     * L1} archiving.
     */
    public int inFlightArchiveCount() {
        return inFlightArchiveColumns.size();
    }

    /**
     * Marks the containing section (and any {@code ±1} face/edge/corner neighbor sections when the
     * edited block lies on a {@code 0} or {@code 15} section boundary) as high-priority dirty so
     * {@code 18×18×18} halo AO, face culling, and future CTM stay exact on the same frame.
     */
    public void onBlockDirty(BlockPos pos) {
        if (pos == null) return;
        int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
        int sx = SectionPos.blockToSectionCoord(bx),
                sy = SectionPos.blockToSectionCoord(by),
                sz = SectionPos.blockToSectionCoord(bz);
        if (sy < minSecY || sy > maxSecY) return;
        boolean nearEdit = scheduler.isWithinImmediateEditRadius(sx, sy, sz);
        if (!nearEdit
                && (!scheduler.isWithinStreamingRangeXz(sx, sz)
                        || isColumnWaitingForLight(sx, sz))) {
            return;
        }
        int lx = bx & 15, ly = by & 15, lz = bz & 15;
        int neighborFlags =
                nearEdit
                        ? (WorldSectionResidencyTable.DIRTY_GEO
                                | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY)
                        : WorldSectionResidencyTable.DIRTY_GEO;
        int centerFlags =
                nearEdit
                        ? (neighborFlags | WorldSectionResidencyTable.DIRTY_SYNC_EDIT)
                        : WorldSectionResidencyTable.DIRTY_GEO;
        int minNsy = Math.max(minSecY, sy + (ly == 0 ? -1 : 0));
        int maxNsy = Math.min(maxSecY, sy + (ly == 15 ? 1 : 0));
        for (int nsy = minNsy; nsy <= maxNsy; nsy++) {
            for (int nsz = sz + (lz == 0 ? -1 : 0); nsz <= sz + (lz == 15 ? 1 : 0); nsz++) {
                for (int nsx = sx + (lx == 0 ? -1 : 0); nsx <= sx + (lx == 15 ? 1 : 0); nsx++) {
                    if (nsx == sx && nsy == sy && nsz == sz) {
                        scheduler.onSectionDirty(nsx, nsy, nsz, centerFlags);
                    } else if (nearEdit) {
                        scheduler.onSectionDirty(nsx, nsy, nsz, neighborFlags);
                    } else {
                        scheduler.onTrackedSectionDirty(nsx, nsy, nsz, neighborFlags);
                    }
                }
            }
        }
    }

    public void onSectionDirtyWithNeighbors(int sx, int sy, int sz) {
        if (sy < minSecY || sy > maxSecY) return;
        boolean nearEdit = scheduler.isWithinImmediateEditRadius(sx, sy, sz);
        int minNsy = Math.max(minSecY, sy - 1);
        int maxNsy = Math.min(maxSecY, sy + 1);
        if (nearEdit) {
            int neighborFlags =
                    WorldSectionResidencyTable.DIRTY_GEO
                            | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY;
            scheduler.onSectionRangeDirty(
                    sx - 1, minNsy, sz - 1, sx + 1, maxNsy, sz + 1, neighborFlags);
            scheduler.onSectionDirty(
                    sx, sy, sz, neighborFlags | WorldSectionResidencyTable.DIRTY_SYNC_EDIT);
            return;
        }
        if (!scheduler.isWithinStreamingRangeXz(sx, sz) || isColumnWaitingForLight(sx, sz)) {
            return;
        }
        // Distant ClientLevel.setSectionDirtyWithNeighbors also fires for light/chunk rebuilds
        // across all 24
        // sections (including 14+ all-air sky sections): update only already-tracked sections at
        // normal DIRTY_GEO.
        for (int nsy = minNsy; nsy <= maxNsy; nsy++) {
            for (int nsz = sz - 1; nsz <= sz + 1; nsz++) {
                for (int nsx = sx - 1; nsx <= sx + 1; nsx++) {
                    scheduler.onTrackedSectionDirty(
                            nsx, nsy, nsz, WorldSectionResidencyTable.DIRTY_GEO);
                }
            }
        }
    }

    public void onSectionRangeDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        int clampedMinY = Math.max(minSecY, minY);
        int clampedMaxY = Math.min(maxSecY, maxY);
        if (clampedMinY > clampedMaxY) {
            return;
        }
        if (!scheduler.hasCameraPosition()) {
            scheduler.onSectionRangeDirty(
                    minX,
                    clampedMinY,
                    minZ,
                    maxX,
                    clampedMaxY,
                    maxZ,
                    WorldSectionResidencyTable.DIRTY_GEO);
            return;
        }
        for (int sy = clampedMinY; sy <= clampedMaxY; sy++) {
            for (int sz = minZ; sz <= maxZ; sz++) {
                for (int sx = minX; sx <= maxX; sx++) {
                    if (scheduler.isWithinStreamingRangeXz(sx, sz)
                            && !isColumnWaitingForLight(sx, sz)) {
                        scheduler.onTrackedSectionDirty(
                                sx, sy, sz, WorldSectionResidencyTable.DIRTY_GEO);
                    }
                }
            }
        }
    }

    public int unlitLoadedColumnCount() {
        return unlitLoadedColumns.size();
    }

    /**
     * Returns {@code true} while freshly-loaded in-range columns are awaiting skylight readiness or
     * queued behind the per-frame unlit drain cap (bounded to {@link #UNLIT_PENDING_MAX_WAIT_STEPS}
     * steps so permanently unlit boundary chunks never stall settle waits).
     */
    public boolean hasUnlitColumnDrainBacklog() {
        return unlitDrainBacklogPending && !unlitLoadedColumns.isEmpty();
    }

    public boolean isColumnWaitingForLight(int cx, int cz) {
        return !unlitLoadedColumns.isEmpty()
                && unlitLoadedColumns.contains(PackedNodeKey.packLod0(cx, 0, cz));
    }

    public static boolean isColumnSkyAboveZero(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null || !level.dimensionType().hasSkyLight()) return false;
        var lightEngine = level.getLightEngine();
        if (lightEngine == null) return false;
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) return false;
        int minSectionY = level.getMinSectionY();
        int topNonAirSy = resolveTopNonAirSy(chunk.getSections(), minSectionY);
        int probeSy =
                topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                        ? minSectionY
                        : (topNonAirSy + 1);
        if (probeSy > level.getMaxSectionY()) return false;
        var skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        DataLayer skyAbove =
                skyListener != null
                        ? skyListener.getDataLayerData(SectionPos.of(chunkX, probeSy, chunkZ))
                        : null;
        return skyAbove != null && skyAbove.isDefinitelyFilledWith(0);
    }

    public void onLightUpdate(int sx, int sy, int sz) {
        // Only dirty sections already tracked in residency; vanilla/ScalableLux light packets fire
        // for
        // all 24 vertical sections including 14+ all-air sky sections that must not flood
        // dirtyCount.
        scheduler.onTrackedSectionDirty(sx, sy, sz, WorldSectionResidencyTable.DIRTY_LIGHT);
        for (int d = 0; d < 6; d++) {
            scheduler.onTrackedSectionDirty(
                    sx + FACE_DX[d],
                    sy + FACE_DY[d],
                    sz + FACE_DZ[d],
                    WorldSectionResidencyTable.DIRTY_LIGHT);
        }
    }

    public void requestFullReseed() {
        initialWorldSeeded = false;
    }

    public void onWorldReset() {
        initialWorldSeeded = false;
        proactiveArchivePlanner.reset();
        knownLightReadyColumns.clear();
        unlitLoadedColumns.clear();
        unlitColumnFirstSeenStep.clear();
        unlitDrainStepCounter = 0L;
        unlitDrainBacklogPending = false;
        inFlightArchiveColumns.clear();
        l0EmptyMaskTable.clear();
        scheduler.onWorldReset();
    }

    public void onSectionDropped(int sx, int sy, int sz) {
        scheduler.onSectionDropped(sx, sy, sz);
    }

    public void onSectionUploadOutcome(
            int sx, int sy, int sz, byte lodLevel, boolean uploaded, boolean empty) {
        if (lodLevel == 0) {
            if (empty) {
                // Covers BOTH ALL_VISIBLE (demolished to air) and NONE_VISIBLE (buried 0-quad)
                // empty sections.
                if (!l0EmptyMaskTable.isL0Empty(sx, sy, sz)) {
                    l0EmptyMaskTable.setSectionState(sx, sy, sz, true, true);
                }
            } else if (uploaded && !l0EmptyMaskTable.isL0Occupied(sx, sy, sz)) {
                l0EmptyMaskTable.setSectionState(sx, sy, sz, true, false);
            }
        }
        scheduler.onSectionUploadOutcome(sx, sy, sz, lodLevel, uploaded, empty);
    }

    public void onSectionUploadOutcome(int sx, int sy, int sz, boolean uploaded, boolean empty) {
        onSectionUploadOutcome(sx, sy, sz, (byte) 0, uploaded, empty);
    }

    public void onArenaSectionEvicted(int sx, int sy, int sz) {
        if (l0EmptyMaskTable.isL0Known(sx, sy, sz)) {
            l0EmptyMaskTable.setSectionState(sx, sy, sz, false, false);
        }
        scheduler.onArenaSectionEvicted(sx, sy, sz, true);
    }

    public void onArenaSectionEvicted(
            int sx, int sy, int sz, VmaRegionArena.EvictionReason reason) {
        if (l0EmptyMaskTable.isL0Known(sx, sy, sz)) {
            l0EmptyMaskTable.setSectionState(sx, sy, sz, false, false);
        }
        scheduler.onArenaSectionEvicted(
                sx, sy, sz, reason == VmaRegionArena.EvictionReason.PRESSURE);
    }

    /**
     * Advances velocity prediction, seeds already-loaded spawn chunks once on world entry, polls a
     * bounded batch of dirty coordinates (gated by {@link TerrainCoordinator} queue headroom),
     * captures microsecond COW {@link CowSectionSnapshot}s on the main thread, and submits them to
     * {@link TerrainCoordinator}.
     *
     * @return number of COW snapshots dispatched this frame
     */
    public int pumpMainThreadSnapshots(
            ClientLevel level,
            double camX,
            double camY,
            double camZ,
            double dtSeconds,
            int seedRadiusChunks,
            float[] clipmapRingRadiiBlocks,
            TerrainCoordinator coordinator,
            MacroMaskRegistry cutoutAlphaMaskRegistry,
            ResourcePackAssetContext assetContext,
            int maxSnapshotsPerFrame) {
        return pumpMainThreadSnapshots(
                level,
                camX,
                camY,
                camZ,
                dtSeconds,
                seedRadiusChunks,
                clipmapRingRadiiBlocks,
                coordinator,
                cutoutAlphaMaskRegistry,
                assetContext,
                maxSnapshotsPerFrame,
                -1L);
    }

    /**
     * Adaptive-budget overload accepting an explicit closed-loop main-thread COW snapshot capture
     * time budget ({@code <= 0} falls back to the built-in steady/burst budget).
     */
    public int pumpMainThreadSnapshots(
            ClientLevel level,
            double camX,
            double camY,
            double camZ,
            double dtSeconds,
            int seedRadiusChunks,
            float[] clipmapRingRadiiBlocks,
            TerrainCoordinator coordinator,
            MacroMaskRegistry cutoutAlphaMaskRegistry,
            ResourcePackAssetContext assetContext,
            int maxSnapshotsPerFrame,
            long captureBudgetNanosOverride) {
        boolean burstMode =
                captureBudgetNanosOverride <= 0L
                        || captureBudgetNanosOverride > MAX_SNAPSHOT_CAPTURE_BUDGET_NANOS;
        return pumpMainThreadSnapshots(
                level,
                camX,
                camY,
                camZ,
                dtSeconds,
                seedRadiusChunks,
                clipmapRingRadiiBlocks,
                coordinator,
                cutoutAlphaMaskRegistry,
                assetContext,
                maxSnapshotsPerFrame,
                captureBudgetNanosOverride,
                burstMode);
    }

    public int pumpMainThreadSnapshots(
            ClientLevel level,
            double camX,
            double camY,
            double camZ,
            double dtSeconds,
            int seedRadiusChunks,
            float[] clipmapRingRadiiBlocks,
            TerrainCoordinator coordinator,
            MacroMaskRegistry cutoutAlphaMaskRegistry,
            ResourcePackAssetContext assetContext,
            int maxSnapshotsPerFrame,
            long captureBudgetNanosOverride,
            boolean burstMode) {
        if (level == null || coordinator == null || assetContext == null) {
            return 0;
        }
        long compileStartNanos = Util.getNanos();
        updateVerticalBounds(level);
        if (!initialWorldSeeded) {
            seedLoadedChunksOnce(level, camX, camZ, Math.clamp(seedRadiusChunks, 4, 64));
            initialWorldSeeded = true;
        }
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        int liveRd = Math.max(4, seedRadiusChunks);
        scheduler.setMaxStreamingDistanceSections(liveRd + 1);
        scheduler.updateCamera(camX, camY, camZ, dtSeconds, clipmapRingRadiiBlocks);
        boolean warmBudgetCapped = !burstMode;
        long unlitDrainBudgetNanos =
                warmBudgetCapped
                        ? WARM_UNLIT_DRAIN_BUDGET_NANOS
                        : (captureBudgetNanosOverride > 0L
                                ? Math.min(captureBudgetNanosOverride / 3L, 350_000L)
                                : 0L);
        drainUnlitLoadedColumns(
                level,
                camSecX,
                camSecZ,
                liveRd,
                resolveUnlitDrainCap(warmBudgetCapped),
                compileStartNanos,
                unlitDrainBudgetNanos);

        // Keep worker pool saturated during live LOD 0 streaming while bounding main-thread queue
        // depth.
        int workerPacedCap =
                Math.min(
                        coordinator.maxQueuedSections(),
                        Math.max(64, coordinator.totalWorkerThreadCount() * 16));
        int queued = coordinator.queuedCount();
        if (!scheduler.residency().hasHighPriorityDirty() && queued > (workerPacedCap * 3) / 4) {
            return 0;
        }
        boolean burstBacklog = scheduler.hasInRangeDirtyAtLeast(BURST_DIRTY_BACKLOG_THRESHOLD + 1);
        int minSnapshots =
                (!warmBudgetCapped && burstBacklog)
                        ? MIN_BURST_SNAPSHOTS_PER_FRAME
                        : MIN_SNAPSHOTS_PER_FRAME;
        long captureBudgetNanos =
                resolveCaptureBudgetNanos(captureBudgetNanosOverride, burstBacklog);
        long round1BreakNanos =
                warmBudgetCapped
                        ? Math.min(WARM_ROUND1_BREAK_BUDGET_NANOS, captureBudgetNanos)
                        : captureBudgetNanos;
        int maxPollPerRound =
                warmBudgetCapped
                        ? Math.min(
                                WARM_STEADY_POLL_BATCH_CAP, WorldStreamingScheduler.MAX_POLL_BATCH)
                        : WorldStreamingScheduler.MAX_POLL_BATCH;
        int queueHeadroom = Math.max(0, workerPacedCap - queued);
        int pendingHeadroom =
                Math.max(
                        0,
                        TerrainCoordinator.MAX_PENDING_UPLOADS - coordinator.pendingUploadCount());
        int cappedBudget =
                Math.min(
                        Math.min(maxSnapshotsPerFrame, maxPollPerRound),
                        Math.min(queueHeadroom, pendingHeadroom));
        if (cappedBudget <= 0) {
            return 0;
        }

        int levelMinSecY = level.getMinSectionY();
        int levelMaxSecY = level.getMaxSectionY();
        long epoch = scheduler.worldEpoch();
        VclodRegionDiskCache diskCache = this.vclodDiskCache;
        int outerRingMinCheb = Math.max(2, liveRd - 4);
        int dispatched = 0;

        long pollPacingHint = warmBudgetCapped ? 1L : 0L;
        FrameLightLayerCache.beginFrame();
        try {
            for (int pollRound = 0;
                    pollRound < MAX_EMPTY_DRAIN_POLL_ROUNDS && dispatched < maxSnapshotsPerFrame;
                    pollRound++) {
                long elapsedNanos = Util.getNanos() - compileStartNanos;
                if (pollRound >= 2 && dispatched >= minSnapshots) {
                    break;
                }
                if (pollRound > 0
                        && ((dispatched >= minSnapshots && elapsedNanos >= round1BreakNanos)
                                || elapsedNanos >= captureBudgetNanos)) {
                    break;
                }
                int remQueue = Math.max(0, workerPacedCap - coordinator.queuedCount());
                int remPending =
                        Math.max(
                                0,
                                TerrainCoordinator.MAX_PENDING_UPLOADS
                                        - coordinator.pendingUploadCount());
                int roundBudget =
                        Math.min(
                                Math.min(maxSnapshotsPerFrame - dispatched, maxPollPerRound),
                                Math.min(remQueue, remPending));
                if (roundBudget <= 0) {
                    break;
                }
                int polled =
                        scheduler.pollNextBatch(
                                roundBudget,
                                batchKeys,
                                batchLods,
                                batchFlags,
                                batchGens,
                                pollPacingHint);
                if (polled == 0) {
                    break;
                }
                boolean hitBudgetLimit = false;
                int nonSyncHighPrioOverBudget = 0;
                for (int i = 0; i < polled; i++) {
                    int flags = batchFlags[i];
                    boolean syncEditFlag =
                            (flags & WorldSectionResidencyTable.DIRTY_SYNC_EDIT) != 0;
                    boolean highPrio =
                            (flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0;
                    if (!syncEditFlag
                            && dispatched >= minSnapshots
                            && (Util.getNanos() - compileStartNanos) >= captureBudgetNanos) {
                        if (!highPrio
                                || (warmBudgetCapped
                                        && nonSyncHighPrioOverBudget
                                                >= WARM_MAX_HIGH_PRIO_OVER_BUDGET)) {
                            for (int j = i; j < polled; j++) {
                                scheduler.onSectionCancelled(
                                        batchKeys[j], epoch, batchGens[j], batchFlags[j]);
                            }
                            hitBudgetLimit = true;
                            break;
                        }
                        nonSyncHighPrioOverBudget++;
                    }

                    long key = batchKeys[i];
                    int sx = PackedNodeKey.originSectionX(key);
                    int sy = PackedNodeKey.originSectionY(key);
                    int sz = PackedNodeKey.originSectionZ(key);
                    long vclodKey = PackedNodeKey.packLod0(sx, sy, sz);
                    byte targetLod = batchLods[i];
                    long gen = batchGens[i];

                    LevelChunk centerChunk =
                            level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
                    if (centerChunk == null || sy < levelMinSecY || sy > levelMaxSecY) {
                        scheduler.residency().removeSection(key);
                        continue;
                    }
                    if (!isColumnLightReadyCached(level, sx, sz)) {
                        // Never bounce unlit sections back to STATE_DIRTY (prevents infinite
                        // terrainPendingCount > 0!).
                        // Existing GPU slots remain settled until enableChunkLight re-dirties; new
                        // sections await unlitLoadedColumns.
                        if (scheduler.residency().hasGpuSlot(key)) {
                            scheduler.onSectionCompleted(
                                    key,
                                    epoch,
                                    gen,
                                    scheduler.residency().residentLodOf(key),
                                    false);
                        } else {
                            long colPacked = PackedNodeKey.packLod0(sx, 0, sz);
                            if (unlitLoadedColumns.add(colPacked)) {
                                unlitColumnFirstSeenStep.putIfAbsent(
                                        colPacked, unlitDrainStepCounter);
                            }
                            unlitDrainBacklogPending = true;
                            scheduler.residency().removeSection(key);
                        }
                        continue;
                    }
                    LevelChunkSection[] chunkSections = centerChunk.getSections();
                    int secIdx = level.getSectionIndexFromSectionY(sy);
                    LevelChunkSection centerSec =
                            (secIdx >= 0 && secIdx < chunkSections.length)
                                    ? chunkSections[secIdx]
                                    : null;
                    if (centerSec == null || centerSec.hasOnlyAir()) {
                        if (!l0EmptyMaskTable.isL0Empty(sx, sy, sz)) {
                            l0EmptyMaskTable.setSectionState(sx, sy, sz, true, true);
                        }
                        boolean syncEdit =
                                (flags & WorldSectionResidencyTable.DIRTY_SYNC_EDIT) != 0;
                        if (syncEdit) {
                            scheduler
                                    .residency()
                                    .publishOctantFullOpaque8(key, epoch, gen, (byte) 0);
                        }
                        if (diskCache != null
                                && syncEdit
                                && diskCache.hasLoadedColumnLod1Data(sx, sz)) {
                            int chebAir =
                                    Math.max(
                                            Math.abs(sx - camSecX),
                                            Math.max(
                                                    Math.abs(sy - camSecY),
                                                    Math.abs(sz - camSecZ)));
                            archiveAirTombstone(
                                    vclodKey,
                                    sy,
                                    diskCache,
                                    chebAir
                                            <= WorldStreamingScheduler
                                                    .IMMEDIATE_EDIT_RADIUS_SECTIONS);
                        }
                        var gpuPred = this.residentSectionPredicate;
                        boolean hasGpuSlot =
                                scheduler.residency().hasGpuSlot(key)
                                        || (gpuPred != null && gpuPred.isResident(sx, sy, sz));
                        if (!hasGpuSlot) {
                            scheduler.onSectionCompleted(key, epoch, gen, targetLod, true);
                            continue;
                        }
                        coordinator.enqueueSection(
                                sx, sy, sz, true, compileStartNanos, () -> EMPTY_AIR_SECTION);
                        dispatched++;
                        continue;
                    }

                    // Fast-path DIRTY_LIGHT: update LightGrid & SectionMeta in place with 0
                    // geometry/GreedyMesher work!
                    if (isLightOnlyDirtyEligible(key, vclodKey, targetLod, flags, diskCache)) {
                        CowSectionSnapshot lightSnap =
                                CowSectionSnapshot.captureLightOnly(level, sx, sy, sz, epoch, gen);
                        if (lightSnap != null) {
                            coordinator.enqueuePackedSection(
                                    sx,
                                    sy,
                                    sz,
                                    false,
                                    compileStartNanos,
                                    SectionSourceKind.LIVE_WORLD,
                                    CowSectionSnapshot.wrapReleaseTask(
                                            lightSnap,
                                            s ->
                                                    SectionPayloadPacker.packLightOnly(
                                                            s.packLightGrid(), 0)));
                            dispatched++;
                            continue;
                        }
                    }

                    boolean syncEdit = (flags & WorldSectionResidencyTable.DIRTY_SYNC_EDIT) != 0;
                    boolean editOrBiome =
                            syncEdit
                                    || (flags
                                                    & (WorldSectionResidencyTable
                                                                    .DIRTY_HIGH_PRIORITY
                                                            | WorldSectionResidencyTable
                                                                    .DIRTY_BIOME))
                                            != 0;
                    int chebCam =
                            Math.max(
                                    Math.abs(sx - camSecX),
                                    Math.max(Math.abs(sy - camSecY), Math.abs(sz - camSecZ)));
                    boolean diskSyncEdit =
                            syncEdit
                                    && chebCam
                                            <= WorldStreamingScheduler
                                                    .IMMEDIATE_EDIT_RADIUS_SECTIONS;
                    if (targetLod > 0) {
                        if (diskCache != null) {
                            int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
                            int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
                            if (shouldLoadPersistedRegionInsteadOfRebake(
                                    diskCache, rx, rz, editOrBiome)) {
                                diskCache.requestAsyncLod1RegionLoad(rx, rz);
                            } else if (editOrBiome
                                    && diskCache.hasLoadedColumnLod1Data(sx, sz)
                                    && needsLod1DiskRefresh(diskCache, vclodKey, true)) {
                                CowSectionSnapshot snapLod1 =
                                        CowSectionSnapshot.captureForLod(
                                                level,
                                                centerChunk,
                                                sx,
                                                sy,
                                                sz,
                                                (byte) 1,
                                                epoch,
                                                gen,
                                                true);
                                if (snapLod1 != null) {
                                    if (!snapLod1.centerOnlyAir() || syncEdit) {
                                        scheduleLiveLod1Archive(
                                                coordinator,
                                                epoch,
                                                vclodKey,
                                                true,
                                                syncEdit,
                                                diskSyncEdit,
                                                snapLod1,
                                                assetContext.blockStateDescriptors(),
                                                diskCache);
                                    }
                                    snapLod1.release();
                                    dispatched++;
                                }
                            }
                        }
                        // Single GPU writer invariant: never upload LOD >= 1 from live stream
                        // (NestedMonotoneResidencyController
                        // owns 100% of LOD 1..4 GPU residency); settle as non-GPU EMPTY at
                        // targetLod so moving closer still re-dirties.
                        scheduler.onSectionCompleted(key, epoch, gen, targetLod, true);
                        continue;
                    }

                    CowSectionSnapshot snapshot =
                            CowSectionSnapshot.captureForLod(
                                    level,
                                    centerChunk,
                                    sx,
                                    sy,
                                    sz,
                                    targetLod,
                                    epoch,
                                    gen,
                                    editOrBiome);
                    if (snapshot == null) {
                        scheduler.residency().removeSection(key);
                        continue;
                    }
                    populateNeighborOctants(snapshot, scheduler.residency(), sx, sy, sz);
                    if (snapshot.centerOnlyAir() && !syncEdit) {
                        snapshot.release();
                        PackedSectionPayload emptyPayload =
                                SectionPayloadPacker.emptyAirPayload(targetLod);
                        coordinator.enqueuePackedSection(
                                sx,
                                sy,
                                sz,
                                highPrio,
                                compileStartNanos,
                                SectionSourceKind.EMPTY_TOMBSTONE,
                                () -> emptyPayload);
                        dispatched++;
                        continue;
                    }

                    SectionPos sectionPos = snapshot.sectionPos();
                    if (highPrio) {
                        // Fuse extract + GreedyMesher pack inside wrapReleaseTask so
                        // CowSectionSnapshot.biomeGrid
                        // remains alive during Stream 0 resolveSolidFaceMaterial (prevents gray
                        // grass on high-prio updates).
                        Supplier<PackedSectionPayload> packer =
                                CowSectionSnapshot.wrapReleaseTask(
                                        snapshot,
                                        s -> {
                                            PackedSectionPayload lod0Packed =
                                                    extractAndPackFullLod0Section(
                                                            sectionPos,
                                                            s,
                                                            assetContext,
                                                            cutoutAlphaMaskRegistry);
                                            scheduler
                                                    .residency()
                                                    .publishOctantFullOpaque8(
                                                            key,
                                                            s.worldEpoch(),
                                                            s.generation(),
                                                            s.computedOctantFullOpaque8());
                                            if (diskCache != null
                                                    && editOrBiome
                                                    && diskCache.hasLoadedColumnLod1Data(sx, sz)
                                                    && (!s.centerOnlyAir() || syncEdit)) {
                                                archiveOrLoadPersistedLod1(
                                                        coordinator,
                                                        coordinator.worldEpoch(),
                                                        diskCache,
                                                        vclodKey,
                                                        sx,
                                                        sz,
                                                        true,
                                                        syncEdit,
                                                        diskSyncEdit,
                                                        true,
                                                        s,
                                                        assetContext.blockStateDescriptors());
                                            }
                                            return lod0Packed;
                                        });
                        if (diskSyncEdit) {
                            coordinator.enqueuePackedSectionSync(
                                    sx, sy, sz, compileStartNanos, packer);
                        } else {
                            coordinator.enqueuePackedSection(
                                    sx, sy, sz, true, compileStartNanos, packer);
                        }
                    } else {
                        // Route background LOD 0 streaming through CameraSectionPriorityQueue (zero
                        // FIFO trail backlog!):
                        // if the player flew past R_0 + 32 m while queued, skip GPU upload
                        // (column-atomic archiving runs on unload).
                        coordinator.enqueuePackedSection(
                                sx,
                                sy,
                                sz,
                                false,
                                compileStartNanos,
                                CowSectionSnapshot.wrapReleaseTask(
                                        snapshot,
                                        s -> {
                                            byte liveLod =
                                                    scheduler.currentTargetLodForSection(
                                                            sx, sy, sz, 0);
                                            if (liveLod > 0) {
                                                if (diskCache != null
                                                        && editOrBiome
                                                        && diskCache.hasLoadedColumnLod1Data(sx, sz)
                                                        && (!s.centerOnlyAir() || syncEdit)) {
                                                    archiveOrLoadPersistedLod1(
                                                            coordinator,
                                                            coordinator.worldEpoch(),
                                                            diskCache,
                                                            vclodKey,
                                                            sx,
                                                            sz,
                                                            true,
                                                            syncEdit,
                                                            diskSyncEdit,
                                                            false,
                                                            s,
                                                            assetContext.blockStateDescriptors());
                                                }
                                                return SectionPayloadPacker.emptyAirPayload(
                                                        liveLod);
                                            }
                                            PackedSectionPayload lod0Packed =
                                                    extractAndPackFullLod0Section(
                                                            sectionPos,
                                                            s,
                                                            assetContext,
                                                            cutoutAlphaMaskRegistry);
                                            scheduler
                                                    .residency()
                                                    .publishOctantFullOpaque8(
                                                            key,
                                                            s.worldEpoch(),
                                                            s.generation(),
                                                            s.computedOctantFullOpaque8());
                                            if (diskCache != null
                                                    && editOrBiome
                                                    && diskCache.hasLoadedColumnLod1Data(sx, sz)
                                                    && (!s.centerOnlyAir() || syncEdit)) {
                                                archiveOrLoadPersistedLod1(
                                                        coordinator,
                                                        coordinator.worldEpoch(),
                                                        diskCache,
                                                        vclodKey,
                                                        sx,
                                                        sz,
                                                        true,
                                                        syncEdit,
                                                        diskSyncEdit,
                                                        true,
                                                        s,
                                                        assetContext.blockStateDescriptors());
                                            }
                                            return lod0Packed;
                                        }));
                    }
                    dispatched++;
                }
                if (hitBudgetLimit
                        || polled < roundBudget
                        || dispatched >= maxSnapshotsPerFrame
                        || (warmBudgetCapped && dispatched >= minSnapshots)) {
                    break;
                }
            }
            maybeRunProactiveOuterRingArchive(
                    level,
                    camSecX,
                    camSecZ,
                    outerRingMinCheb,
                    liveRd,
                    burstMode,
                    coordinator,
                    assetContext,
                    diskCache,
                    compileStartNanos,
                    captureBudgetNanos);
        } finally {
            FrameLightLayerCache.endFrame();
        }
        return dispatched;
    }

    private int resolveUnlitDrainCap(boolean warmBudgetCapped) {
        if (scheduler.velocityPredictor().speedBlocksPerSec()
                < STATIONARY_UNLIT_DRAIN_SPEED_THRESHOLD) {
            return MAX_STATIONARY_UNLIT_COLUMNS_PER_FRAME;
        }
        return warmBudgetCapped ? WARM_MOVING_UNLIT_COLUMNS_PER_FRAME : MAX_UNLIT_COLUMNS_PER_FRAME;
    }

    private long resolveCaptureBudgetNanos(long overrideNanos, boolean burstBacklog) {
        if (overrideNanos > 0L) {
            return overrideNanos;
        }
        if (burstBacklog && scheduler.hasInRangeDirtyAtLeast(HEAVY_BURST_DIRTY_BACKLOG_THRESHOLD)) {
            return BURST_SNAPSHOT_CAPTURE_BUDGET_NANOS;
        }
        return burstBacklog
                ? MODERATE_BURST_SNAPSHOT_CAPTURE_BUDGET_NANOS
                : MAX_SNAPSHOT_CAPTURE_BUDGET_NANOS;
    }

    private boolean isLightOnlyDirtyEligible(
            long key, long vclodKey, byte targetLod, int flags, VclodRegionDiskCache diskCache) {
        if (targetLod != 0
                || (flags & WorldSectionResidencyTable.DIRTY_LIGHT) == 0
                || (flags
                                & (WorldSectionResidencyTable.DIRTY_GEO
                                        | WorldSectionResidencyTable.DIRTY_BIOME
                                        | WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY))
                        != 0
                || !scheduler.residency().hasGpuSlot(key)
                || scheduler.residency().residentLodOf(key) != 0) {
            return false;
        }
        if (diskCache == null) {
            return true;
        }
        VclodCodec.RegionEntry l1 = diskCache.findSectionInRam(vclodKey, (byte) 1);
        if (l1 != null && l1.uniformLight() == 0 && !isBuriedOpaqueStub(l1)) {
            return false;
        }
        VclodCodec.RegionEntry l2 = diskCache.findSectionInRam(vclodKey, (byte) 2);
        return l2 == null || l2.uniformLight() != 0 || isBuriedOpaqueStub(l2);
    }

    private void maybeRunProactiveOuterRingArchive(
            ClientLevel level,
            int camSecX,
            int camSecZ,
            int outerRingMinCheb,
            int liveRd,
            boolean burstMode,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache,
            long compileStartNanos,
            long budgetCeilingNanos) {
        if (diskCache == null
                || coordinator.queuedCodecTaskCount() >= PROACTIVE_LOD1_LOW_QUEUE_THRESHOLD) {
            return;
        }
        long spareAfterPoll = budgetCeilingNanos - (Util.getNanos() - compileStartNanos);
        long minSpare = burstMode ? MIN_SPARE_NANOS_FOR_PROACTIVE_LOD1 : 140_000L;
        if (spareAfterPoll < minSpare) {
            return;
        }
        long proactiveBudgetNanos = Math.min(PROACTIVE_LOD1_CAPTURE_BUDGET_NANOS, spareAfterPoll);
        int maxSubmissions = burstMode ? MAX_PROACTIVE_LOD1_COLUMNS_PER_FRAME : 1;
        boolean calmInteriorBackfill =
                scheduler.unrenderedSurfaceDirtyCount() < CALM_INTERIOR_BACKFILL_SURFACE_THRESHOLD;
        proactiveArchivePlanner.runProactiveSweep(
                camSecX,
                camSecZ,
                outerRingMinCheb,
                Math.max(outerRingMinCheb, liveRd - 1),
                calmInteriorBackfill,
                PROACTIVE_OUTER_RING_PROBES_PER_FRAME,
                maxSubmissions,
                2,
                Util::getNanos,
                Util.getNanos(),
                proactiveBudgetNanos,
                (cx, cz, allowWarm) ->
                        probeAndArchiveProactiveColumn(
                                level, cx, cz, allowWarm, coordinator, assetContext, diskCache));
    }

    @FunctionalInterface
    interface ColumnLightReadyPredicate {
        boolean isReady(int cx, int cz);
    }

    @FunctionalInterface
    private interface ReadyColumnConsumer {
        void onReady(int cx, int cz);
    }

    private void drainUnlitLoadedColumns(
            ClientLevel level,
            int camSecX,
            int camSecZ,
            int liveRdChunks,
            int maxColumns,
            long startNanos,
            long budgetNanos) {
        drainUnlitLoadedColumnsInternal(
                camSecX,
                camSecZ,
                liveRdChunks,
                maxColumns,
                startNanos,
                budgetNanos,
                (cx, cz) -> isColumnLightReady(level, cx, cz),
                (cx, cz) -> onChunkLoaded(level, cx, cz));
    }

    /**
     * Test seam evaluating bounded in-range unlit backlog without requiring a live {@link
     * ClientLevel}.
     */
    boolean evaluateUnlitBacklogForTest(
            int camSecX,
            int camSecZ,
            int liveRdChunks,
            int maxColumns,
            ColumnLightReadyPredicate lightReadyPredicate) {
        return drainUnlitLoadedColumnsInternal(
                camSecX,
                camSecZ,
                liveRdChunks,
                maxColumns,
                0L,
                0L,
                lightReadyPredicate,
                (_, _) -> {});
    }

    private boolean drainUnlitLoadedColumnsInternal(
            int camSecX,
            int camSecZ,
            int liveRdChunks,
            int maxColumns,
            long startNanos,
            long budgetNanos,
            ColumnLightReadyPredicate lightReadyPredicate,
            ReadyColumnConsumer onReady) {
        if (unlitLoadedColumns.isEmpty()) {
            if (!unlitColumnFirstSeenStep.isEmpty()) {
                unlitColumnFirstSeenStep.clear();
            }
            unlitDrainBacklogPending = false;
            return false;
        }
        long step = ++unlitDrainStepCounter;
        int drained = 0;
        boolean hitCapWithMore = false;
        boolean anyFreshInRangeUnlit = false;
        LongIterator it = unlitLoadedColumns.iterator();
        while (it.hasNext()) {
            if (drained >= maxColumns
                    || (drained >= 1
                            && budgetNanos > 0L
                            && (Util.getNanos() - startNanos) >= budgetNanos)) {
                hitCapWithMore = true;
                break;
            }
            long packed = it.nextLong();
            int cx = PackedNodeKey.originSectionX(packed);
            int cz = PackedNodeKey.originSectionZ(packed);
            if (!lightReadyPredicate.isReady(cx, cz)) {
                long firstStep = unlitColumnFirstSeenStep.get(packed);
                if (firstStep == Long.MIN_VALUE) {
                    unlitColumnFirstSeenStep.put(packed, step);
                    firstStep = step;
                }
                int cheb = Math.max(Math.abs(cx - camSecX), Math.abs(cz - camSecZ));
                if (cheb <= liveRdChunks && (step - firstStep) < UNLIT_PENDING_MAX_WAIT_STEPS) {
                    anyFreshInRangeUnlit = true;
                }
                continue;
            }
            it.remove();
            unlitColumnFirstSeenStep.remove(packed);
            onReady.onReady(cx, cz);
            drained++;
        }
        unlitDrainBacklogPending = hitCapWithMore || anyFreshInRangeUnlit;
        return unlitDrainBacklogPending;
    }

    /** Test seam enqueuing an unlit loaded column without requiring a live {@link ClientLevel}. */
    void enqueueUnlitColumnForTest(int cx, int cz) {
        long colPacked = PackedNodeKey.packLod0(cx, 0, cz);
        if (unlitLoadedColumns.add(colPacked)) {
            unlitColumnFirstSeenStep.putIfAbsent(colPacked, unlitDrainStepCounter);
        }
        unlitDrainBacklogPending = true;
    }

    private static void populateNeighborOctants(
            CowSectionSnapshot snapshot,
            WorldSectionResidencyTable residency,
            int sx,
            int sy,
            int sz) {
        for (int d = 0; d < 6; d++) {
            snapshot.setNeighborOctantMask(
                    d,
                    readNeighborOctantMask(
                            residency, sx + FACE_DX[d], sy + FACE_DY[d], sz + FACE_DZ[d]));
        }
    }

    static int readNeighborOctantMask(
            WorldSectionResidencyTable residency, int nx, int ny, int nz) {
        if (nx < PackedNodeKey.MIN_NXZ
                || nx > PackedNodeKey.MAX_NXZ
                || nz < PackedNodeKey.MIN_NXZ
                || nz > PackedNodeKey.MAX_NXZ) {
            return 0;
        }
        int mask =
                (ny >= PackedNodeKey.MIN_NY && ny <= PackedNodeKey.MAX_NY)
                        ? (residency.readNeighborOctantFullOpaque8(
                                        PackedNodeKey.packLod0(nx, ny, nz))
                                & 0xFF)
                        : 0;
        if (mask == 0) {
            int pny = ny >> 1;
            if (pny >= PackedNodeKey.MIN_NY && pny <= PackedNodeKey.MAX_NY) {
                mask =
                        residency.readNeighborOctantFullOpaque8(
                                        PackedNodeKey.fromSection(1, nx, ny, nz))
                                & 0xFF;
            }
        }
        return mask;
    }

    private static PackedSectionPayload extractAndPackFullLod0Section(
            SectionPos sectionPos,
            CowSectionSnapshot snapshot,
            ResourcePackAssetContext assetContext,
            MacroMaskRegistry cutoutAlphaMaskRegistry) {
        BlockModelLighter.enableCaching();
        MinecraftSubchunkSource source =
                MinecraftSubchunkSource.acquirePooled(
                        sectionPos, snapshot, assetContext, cutoutAlphaMaskRegistry);
        try {
            return SubchunkExtractor.extractAndPack(source, source.biomePalette());
        } finally {
            source.releasePooled();
            BlockModelLighter.clearCache();
        }
    }

    private static boolean shouldLoadPersistedRegionInsteadOfRebake(
            VclodRegionDiskCache diskCache, int rx, int rz, boolean editOrBiome) {
        return !editOrBiome && !diskCache.isLod1RegionLoadedInRam(rx, rz);
    }

    private static boolean isBuriedOpaqueStub(VclodCodec.RegionEntry entry) {
        return entry != null
                && (entry.octantFullOpaque8() & 0xFF) == 0xFF
                && entry.packedVoxelQuads().length == 0
                && entry.macroCards16().length == 0;
    }

    private static boolean needsLod1DiskRefresh(
            VclodRegionDiskCache diskCache, long vclodKey, boolean editOrBiome) {
        if (editOrBiome) {
            return true;
        }
        VclodCodec.RegionEntry existing = diskCache.findSectionInRam(vclodKey, (byte) 1);
        return existing == null || (existing.uniformLight() == 0 && !isBuriedOpaqueStub(existing));
    }

    private static void archiveOrLoadPersistedLod1(
            TerrainCoordinator coordinator,
            long coordinatorEpoch,
            VclodRegionDiskCache diskCache,
            long vclodKey,
            int sx,
            int sz,
            boolean editOrBiome,
            boolean allowTombstoneOnAir,
            boolean diskSyncEdit,
            boolean asyncSchedule,
            CowSectionSnapshot snapshot,
            BlockStateDescriptorTable descriptors) {
        int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
        if (shouldLoadPersistedRegionInsteadOfRebake(diskCache, rx, rz, editOrBiome)) {
            diskCache.requestAsyncLod1RegionLoad(rx, rz);
            return;
        }
        if (!needsLod1DiskRefresh(diskCache, vclodKey, editOrBiome)) {
            return;
        }
        if (asyncSchedule) {
            scheduleLiveLod1Archive(
                    coordinator,
                    coordinatorEpoch,
                    vclodKey,
                    true,
                    allowTombstoneOnAir,
                    diskSyncEdit,
                    snapshot,
                    descriptors,
                    diskCache);
        } else {
            archiveLod1Section(
                    vclodKey,
                    true,
                    allowTombstoneOnAir,
                    diskSyncEdit,
                    snapshot,
                    descriptors,
                    diskCache,
                    null);
        }
    }

    static void scheduleLiveLod1Archive(
            TerrainCoordinator coordinator,
            long coordinatorEpoch,
            long sectionKey,
            boolean forceRefreshCache,
            boolean allowTombstoneOnAir,
            boolean diskSyncEdit,
            CowSectionSnapshot snapshot,
            BlockStateDescriptorTable descriptors,
            VclodRegionDiskCache diskCache) {
        if (coordinator == null || snapshot == null || descriptors == null || diskCache == null) {
            return;
        }
        if (!snapshot.tryRetain()) {
            return;
        }
        coordinator.trySubmitCodecTask(
                coordinatorEpoch,
                () -> {
                    try {
                        archiveLod1Section(
                                sectionKey,
                                forceRefreshCache,
                                allowTombstoneOnAir,
                                diskSyncEdit,
                                snapshot,
                                descriptors,
                                diskCache,
                                null);
                    } finally {
                        snapshot.release();
                    }
                },
                snapshot::release);
    }

    /**
     * Deduplicated column-atomic {@code LOD 1} archive entrypoint shared across unload,
     * pre-teleport view-center shift, and retention eviction.
     *
     * @param requireAllFourNeighbors when {@code true} (pre-teleport / retention paths), requires
     *     all 4 cardinal neighbor chunks to be loaded so outer-rim cliff faces are never culled to
     *     0 quads (preventing {@code VERTICAL_STRATA_BREAK})
     * @return {@code true} if a new column-atomic archive job was scheduled
     */
    public boolean archiveColumnAtomicIfMissing(
            ClientLevel level,
            LevelChunk chunk,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache,
            boolean requireAllFourNeighbors) {
        return archiveColumnAtomicInternal(
                level,
                chunk,
                coordinator,
                assetContext,
                diskCache,
                inFlightArchiveColumns,
                requireAllFourNeighbors);
    }

    /**
     * Archives an unloading live chunk column atomically via {@link
     * VclodRegionDiskCache#putColumnAtomic} (replacing legacy {@code LiveChunkUnloadRescuer} with
     * column-atomic tombstones that guarantee zero {@code verticalStrataBreak}).
     */
    public static void archiveUnloadingColumnAtomic(
            ClientLevel level,
            LevelChunk chunk,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache) {
        archiveColumnAtomicInternal(
                level, chunk, coordinator, assetContext, diskCache, null, false);
    }

    private static boolean hasAllFourCardinalNeighborsLoaded(ClientLevel level, int cx, int cz) {
        var source = level.getChunkSource();
        return source.getChunk(cx + 1, cz, ChunkStatus.FULL, false) != null
                && source.getChunk(cx - 1, cz, ChunkStatus.FULL, false) != null
                && source.getChunk(cx, cz + 1, ChunkStatus.FULL, false) != null
                && source.getChunk(cx, cz - 1, ChunkStatus.FULL, false) != null;
    }

    private static boolean archiveColumnAtomicInternal(
            ClientLevel level,
            LevelChunk chunk,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache,
            Set<Long> inFlightColumns,
            boolean requireAllFourNeighbors) {
        if (level == null
                || chunk == null
                || coordinator == null
                || assetContext == null
                || diskCache == null) {
            return false;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        if (diskCache.isColumnKnownBackedByLod1(cx, cz)) {
            return false;
        }
        if (requireAllFourNeighbors && !hasAllFourCardinalNeighborsLoaded(level, cx, cz)) {
            return false;
        }
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        if (!diskCache.isLod1RegionLoadedInRam(rx, rz)
                && !diskCache.isColumnKnownMissingLod1(cx, cz)) {
            diskCache.requestAsyncLod1RegionLoad(rx, rz);
            if (requireAllFourNeighbors) {
                return false;
            }
        }
        if (!isColumnLightReady(level, cx, cz)) {
            return false;
        }
        BlockStateDescriptorTable descriptors = assetContext.blockStateDescriptors();
        if (descriptors == null || !coordinator.hasCodecQueueHeadroom(!requireAllFourNeighbors)) {
            return false;
        }
        long colKey = PackedNodeKey.columnKey(0, cx, cz);
        if (inFlightColumns != null && !inFlightColumns.add(colKey)) {
            return false;
        }
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        int levelMaxSecY = levelMinSecY + Math.max(0, sections.length - 1);
        long epoch = coordinator.worldEpoch();
        List<CowSectionSnapshot> retainedSnaps = new ArrayList<>();
        int[] snapSys = new int[sections.length];
        int snapCount = 0;
        FrameLightLayerCache.beginFrame();
        try {
            for (int i = 0; i < sections.length; i++) {
                LevelChunkSection sec = sections[i];
                if (sec == null || sec.hasOnlyAir()) {
                    continue;
                }
                int sy = levelMinSecY + i;
                CowSectionSnapshot snap =
                        CowSectionSnapshot.captureForLod(
                                level, chunk, cx, sy, cz, (byte) 1, epoch, 0L, false);
                if (snap != null) {
                    if (!snap.centerOnlyAir()) {
                        retainedSnaps.add(snap);
                        snapSys[snapCount++] = sy;
                    } else {
                        snap.release();
                    }
                }
            }
        } finally {
            FrameLightLayerCache.endFrame();
        }
        final int finalSnapCount = snapCount;
        Runnable releaseAll =
                () -> {
                    if (inFlightColumns != null) {
                        inFlightColumns.remove(colKey);
                    }
                    for (int i = 0; i < retainedSnaps.size(); i++) {
                        retainedSnaps.get(i).release();
                    }
                };
        if (finalSnapCount == 0) {
            releaseAll.run();
            return false;
        }
        return coordinator.trySubmitCodecTask(
                epoch,
                !requireAllFourNeighbors,
                () -> {
                    try {
                        List<VclodCodec.RegionEntry> occupied = new ArrayList<>(finalSnapCount);
                        CanonicalColumnSectionCarrier.ColumnOpticalState opticalState =
                                new CanonicalColumnSectionCarrier.ColumnOpticalState();
                        SectionVisualIR ir = ARCHIVE_IR_SCRATCH.get();
                        for (int i = 0; i < finalSnapCount; i++) {
                            CowSectionSnapshot snap = retainedSnaps.get(i);
                            int sy = snapSys[i];
                            long sectionKey = PackedNodeKey.packLod0(cx, sy, cz);
                            var centerPos = snap.sectionPos().origin().offset(8, 8, 8);
                            int grassTint =
                                    0xFF000000
                                            | (snap.getBlockTint(
                                                            centerPos,
                                                            BiomeColors.GRASS_COLOR_RESOLVER)
                                                    & 0xFFFFFF);
                            int foliageTint =
                                    0xFF000000
                                            | (snap.getBlockTint(
                                                            centerPos,
                                                            BiomeColors.FOLIAGE_COLOR_RESOLVER)
                                                    & 0xFFFFFF);
                            int waterTint =
                                    0xFF000000
                                            | (snap.getBlockTint(
                                                            centerPos,
                                                            BiomeColors.WATER_COLOR_RESOLVER)
                                                    & 0xFFFFFF);
                            snap.populateSectionVisualIR(
                                    ir, sectionKey, grassTint, foliageTint, waterTint);
                            CanonicalColumnSectionCarrier.ExtractedSection extracted =
                                    CanonicalColumnSectionCarrier.extractLod1Section(
                                            ir, descriptors, opticalState, false, true);
                            if (extracted != null) {
                                occupied.add(extracted.regionEntry());
                                diskCache.updateSectionBeacons(sectionKey, extracted.beacons());
                            }
                        }
                        if (occupied.isEmpty()
                                || (hasSkyLight
                                        && (hasZeroTopSurfaceSkyLight(occupied)
                                                || CowSectionLightHaloPacker
                                                        .hasUnlitSubterraneanFullSky(
                                                                occupied, levelMinSecY)))) {
                            return;
                        }
                        diskCache.putColumnAtomic(
                                cx,
                                cz,
                                levelMinSecY,
                                levelMaxSecY,
                                occupied,
                                System.nanoTime(),
                                false);
                    } finally {
                        releaseAll.run();
                    }
                },
                releaseAll);
    }

    private static boolean hasZeroTopSurfaceSkyLight(
            List<VclodCodec.RegionEntry> occupiedBottomUp) {
        for (int i = occupiedBottomUp.size() - 1; i >= 0; i--) {
            VclodCodec.RegionEntry e = occupiedBottomUp.get(i);
            if (e.packedVoxelQuads().length > 0 || e.macroCards16().length > 0) {
                return (e.uniformLight() & 0xF0) == 0;
            }
        }
        return false;
    }

    /**
     * Archives canonical {@code LOD 1} geometry, real {@code octantFullOpaque8}, bottom-up {@link
     * CanonicalColumnSectionCarrier.ColumnOpticalState}, and mandatory {@code TOMBSTONE} updates
     * directly into {@link VclodRegionDiskCache} via unified {@link SectionVisualIR}.
     */
    static void archiveLod1Section(
            long sectionKey,
            boolean forceRefreshCache,
            CowSectionSnapshot snapshot,
            BlockStateDescriptorTable descriptors,
            VclodRegionDiskCache diskCache) {
        archiveLod1Section(
                sectionKey, forceRefreshCache, false, snapshot, descriptors, diskCache, null);
    }

    static void archiveLod1Section(
            long sectionKey,
            boolean forceRefreshCache,
            boolean allowTombstoneOnAir,
            CowSectionSnapshot snapshot,
            BlockStateDescriptorTable descriptors,
            VclodRegionDiskCache diskCache,
            CanonicalColumnSectionCarrier.ColumnOpticalState prebuiltOpticalState) {
        archiveLod1Section(
                sectionKey,
                forceRefreshCache,
                allowTombstoneOnAir,
                allowTombstoneOnAir,
                snapshot,
                descriptors,
                diskCache,
                prebuiltOpticalState);
    }

    static void archiveLod1Section(
            long sectionKey,
            boolean forceRefreshCache,
            boolean allowTombstoneOnAir,
            boolean diskSyncEdit,
            CowSectionSnapshot snapshot,
            BlockStateDescriptorTable descriptors,
            VclodRegionDiskCache diskCache,
            CanonicalColumnSectionCarrier.ColumnOpticalState prebuiltOpticalState) {
        if (snapshot == null || descriptors == null || diskCache == null) {
            return;
        }
        int sy = PackedNodeKey.ny(sectionKey);
        if (snapshot.centerOnlyAir()) {
            if (allowTombstoneOnAir || diskCache.findSectionInRam(sectionKey, (byte) 1) != null) {
                archiveAirTombstone(sectionKey, sy, diskCache, diskSyncEdit);
            }
            return;
        }
        if (!forceRefreshCache && diskCache.findSectionInRam(sectionKey, (byte) 1) != null) {
            return;
        }
        var centerPos = snapshot.sectionPos().origin().offset(8, 8, 8);
        int grassTintArgb =
                0xFF000000
                        | (snapshot.getBlockTint(centerPos, BiomeColors.GRASS_COLOR_RESOLVER)
                                & 0xFFFFFF);
        int foliageTintArgb =
                0xFF000000
                        | (snapshot.getBlockTint(centerPos, BiomeColors.FOLIAGE_COLOR_RESOLVER)
                                & 0xFFFFFF);
        int waterTintArgb =
                0xFF000000
                        | (snapshot.getBlockTint(centerPos, BiomeColors.WATER_COLOR_RESOLVER)
                                & 0xFFFFFF);

        CanonicalColumnSectionCarrier.ColumnOpticalState opticalState =
                prebuiltOpticalState != null
                        ? prebuiltOpticalState
                        : buildOpticalStateFromSnapshot(snapshot, sy, descriptors);
        SectionVisualIR ir = ARCHIVE_IR_SCRATCH.get();
        snapshot.populateSectionVisualIR(
                ir, sectionKey, grassTintArgb, foliageTintArgb, waterTintArgb);
        CanonicalColumnSectionCarrier.ExtractedSection extracted =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        ir, descriptors, opticalState, allowTombstoneOnAir, true);
        if (extracted != null) {
            VclodCodec.RegionEntry nextEntry = extracted.regionEntry();
            VclodCodec.RegionEntry existing = diskCache.findSectionInRam(sectionKey, (byte) 1);
            if (existing == null
                    || !VclodRegionDiskCache.entriesSemanticallyEqual(existing, nextEntry)) {
                diskCache.putEntry(nextEntry, System.nanoTime(), diskSyncEdit);
            }
            diskCache.updateSectionBeacons(sectionKey, extracted.beacons());
        }
    }

    private static CanonicalColumnSectionCarrier.ColumnOpticalState buildOpticalStateFromSnapshot(
            CowSectionSnapshot snapshot, int sy, BlockStateDescriptorTable descriptors) {
        CanonicalColumnSectionCarrier.ColumnOpticalState opticalState =
                new CanonicalColumnSectionCarrier.ColumnOpticalState();
        VoxelSectionView b2 = snapshot.belowOpticalSectionView(2);
        VoxelSectionView b1 = snapshot.belowOpticalSectionView(1);
        if (b1 != null) {
            if (b2 != null) {
                opticalState.advanceSectionBottomUp(b2, sy - 2, descriptors);
            }
            opticalState.advanceSectionBottomUp(b1, sy - 1, descriptors);
        }
        return opticalState;
    }

    private static void archiveAirTombstone(
            long sectionKey, int sy, VclodRegionDiskCache diskCache, boolean diskSyncEdit) {
        CanonicalColumnSectionCarrier.ExtractedSection tombstone =
                CanonicalColumnSectionCarrier.extractLod1Section(
                        sectionKey,
                        sy,
                        null,
                        BlockStateDescriptorTable.EMPTY,
                        0,
                        0,
                        0,
                        null,
                        -1,
                        null,
                        true);
        if (tombstone != null) {
            VclodCodec.RegionEntry existing = diskCache.findSectionInRam(sectionKey, (byte) 1);
            if (existing == null || !existing.contentEquals(tombstone.regionEntry())) {
                diskCache.putEntry(tombstone.regionEntry(), System.nanoTime(), diskSyncEdit);
            }
            diskCache.updateSectionBeacons(sectionKey, List.of());
        }
    }

    public static boolean resolveMaterialAtlasUv(
            BlockMaterialRegistry materials, int materialId, float[] outUv4) {
        if (materials == null || materialId <= 0) {
            return false;
        }
        return materials.resolveFirstVariantAtlasUv(materialId, outUv4);
    }

    private void dirtyNeighborsWithSharedBoundaryDelta(
            ClientLevel level,
            int chunkX,
            int chunkZ,
            LevelChunkSection[] loadedSections,
            int levelMinSecY) {
        WorldSectionResidencyTable residency = scheduler.residency();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                int ncx = chunkX + dx, ncz = chunkZ + dz;
                LevelChunk neighborChunk =
                        level.getChunkSource().getChunk(ncx, ncz, ChunkStatus.FULL, false);
                if (neighborChunk == null) continue;
                LevelChunkSection[] neighborSections = neighborChunk.getSections();
                int count = Math.min(loadedSections.length, neighborSections.length);
                for (int i = 0; i < count; i++) {
                    LevelChunkSection loaded = loadedSections[i], neighbor = neighborSections[i];
                    if (loaded == null
                            || loaded.hasOnlyAir()
                            || neighbor == null
                            || neighbor.hasOnlyAir()) continue;
                    int sy = levelMinSecY + i;
                    long nKey = PackedNodeKey.packLod0(ncx, sy, ncz);
                    byte nState = residency.stateOf(nKey);
                    if ((nState == WorldSectionResidencyTable.STATE_RESIDENT
                                    || nState == WorldSectionResidencyTable.STATE_IN_FLIGHT
                                    || residency.hasGpuSlot(nKey))
                            && hasSharedBoundaryFaceChange(
                                    loaded.getStates(), neighbor.getStates(), dx, dz)) {
                        scheduler.onTrackedSectionDirty(
                                ncx, sy, ncz, WorldSectionResidencyTable.DIRTY_GEO);
                    }
                }
            }
        }
    }

    public static boolean hasSharedBoundaryFaceChange(
            PalettedContainer<BlockState> loadedStates,
            PalettedContainer<BlockState> neighborStates,
            int dx,
            int dz) {
        if (loadedStates == null || neighborStates == null || (dx == 0 && dz == 0)) return false;
        int lx0 = dx > 0 ? 15 : 0, lx1 = dx == 0 ? 15 : lx0;
        int lz0 = dz > 0 ? 15 : 0, lz1 = dz == 0 ? 15 : lz0;
        int nxOff = dx > 0 ? -15 : (dx < 0 ? 15 : 0);
        int nzOff = dz > 0 ? -15 : (dz < 0 ? 15 : 0);
        for (int y = 0; y < 16; y++) {
            for (int z = lz0; z <= lz1; z++) {
                for (int x = lx0; x <= lx1; x++) {
                    if (!loadedStates.get(x, y, z).isAir()
                            && !neighborStates.get(x + nxOff, y, z + nzOff).isAir()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void dirtyTrackedHorizontalNeighbors(
            int chunkX, int chunkZ, int minY, int maxY, int flags) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                for (int sy = minY; sy <= maxY; sy++) {
                    scheduler.onTrackedSectionDirty(chunkX + dx, sy, chunkZ + dz, flags);
                }
            }
        }
    }

    /**
     * Wait-free O(1) guard skipping proactive in-RD L1 capture on warm/persisted/in-flight columns
     * so warm worlds pay strictly zero proactive snapshot capture cost.
     */
    boolean isColumnLod1AlreadyBackedOrPending(VclodRegionDiskCache diskCache, int cx, int cz) {
        if (diskCache == null) {
            return true;
        }
        if (diskCache.isColumnKnownBackedByLod1(cx, cz)
                || inFlightArchiveColumns.contains(PackedNodeKey.columnKey(0, cx, cz))) {
            return true;
        }
        if (diskCache.isColumnKnownMissingLod1(cx, cz)) {
            return false;
        }
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        return !diskCache.isLod1RegionLoadedInRam(rx, rz);
    }

    private ProactiveColumnArchivePlanner.ProbeOutcome probeAndArchiveProactiveColumn(
            ClientLevel level,
            int cx,
            int cz,
            boolean allowRegionWarm,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache) {
        if (diskCache.isColumnKnownBackedByLod1(cx, cz)
                || inFlightArchiveColumns.contains(PackedNodeKey.columnKey(0, cx, cz))) {
            return ProactiveColumnArchivePlanner.ProbeOutcome.ALREADY_BACKED;
        }
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        if (!diskCache.isLod1RegionLoadedInRam(rx, rz)
                && !diskCache.isColumnKnownMissingLod1(cx, cz)) {
            if (allowRegionWarm) {
                diskCache.requestAsyncLod1RegionLoad(rx, rz);
                return ProactiveColumnArchivePlanner.ProbeOutcome.UNLOADED_REGION_WARMED;
            }
            return ProactiveColumnArchivePlanner.ProbeOutcome.ALREADY_BACKED;
        }
        int topSy = scheduler.residency().columnTopSectionY(cx, cz);
        if (topSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                && scheduler.residency().isColumnSurfaceCapPending(cx, cz, topSy)) {
            return ProactiveColumnArchivePlanner.ProbeOutcome.SKIPPED_NOT_READY;
        }
        LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
        if (chunk != null
                && archiveColumnAtomicIfMissing(
                        level, chunk, coordinator, assetContext, diskCache, true)) {
            return ProactiveColumnArchivePlanner.ProbeOutcome.SUBMITTED;
        }
        return ProactiveColumnArchivePlanner.ProbeOutcome.SKIPPED_NOT_READY;
    }

    static long[] buildRadialOffsets(int radiusChunks) {
        return ProactiveColumnArchivePlanner.buildRadialOffsets(radiusChunks);
    }

    static int unpackRadialDx(long packed, int radiusChunks) {
        return ProactiveColumnArchivePlanner.unpackRadialDx(packed, radiusChunks);
    }

    static int unpackRadialDz(long packed, int radiusChunks) {
        return ProactiveColumnArchivePlanner.unpackRadialDz(packed, radiusChunks);
    }

    private void seedLoadedChunksOnce(
            ClientLevel level, double camX, double camZ, int radiusChunks) {
        int camCx = Math.floorDiv((int) Math.floor(camX), 16);
        int camCz = Math.floorDiv((int) Math.floor(camZ), 16);
        int levelMinSecY = level.getMinSectionY();
        long[] radialOffsets = buildRadialOffsets(radiusChunks);
        for (long packed : radialOffsets) {
            int dx = unpackRadialDx(packed, radiusChunks);
            int dz = unpackRadialDz(packed, radiusChunks);
            int cx = camCx + dx;
            int cz = camCz + dz;
            LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
            if (chunk == null) {
                continue;
            }
            LevelChunkSection[] sections = chunk.getSections();
            boolean lightReady = isColumnLightReady(level, cx, cz);
            int topNonAirSy = WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
            for (int i = sections.length - 1; i >= 0; i--) {
                LevelChunkSection sec = sections[i];
                if (sec != null && !sec.hasOnlyAir()) {
                    int sy = levelMinSecY + i;
                    if (topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                        topNonAirSy = sy;
                        scheduler.setColumnTopSectionY(cx, cz, topNonAirSy);
                    }
                    if (lightReady) {
                        scheduler.onSectionDirty(cx, sy, cz, WorldSectionResidencyTable.DIRTY_GEO);
                    }
                }
            }
            if (topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                scheduler.setColumnTopSectionY(cx, cz, topNonAirSy);
            }
            if (lightReady) {
                seedColumnEmptyMaskFromSections(cx, cz, levelMinSecY, sections);
            } else {
                long colPacked = PackedNodeKey.packLod0(cx, 0, cz);
                if (unlitLoadedColumns.add(colPacked)) {
                    unlitColumnFirstSeenStep.putIfAbsent(colPacked, unlitDrainStepCounter);
                }
                unlitDrainBacklogPending = true;
            }
        }
    }

    private void updateVerticalBounds(ClientLevel level) {
        this.minSecY = Math.min(this.minSecY, level.getMinSectionY());
        this.maxSecY = Math.max(this.maxSecY, level.getMaxSectionY());
    }
}
