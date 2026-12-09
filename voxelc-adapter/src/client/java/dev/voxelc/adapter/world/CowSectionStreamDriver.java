package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import java.util.Objects;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Authoritative main-thread COW section streaming driver connecting {@link WorldStreamingScheduler}
 * to {@link TerrainCoordinator} via microsecond {@link CowSectionSnapshot} pushes ({@code FR-4}).
 *
 * <p>Holds zero {@code RenderSectionRegion} references and closes the full residency loop:
 * <ul>
 *   <li>Gates main-thread snapshot polling by {@link TerrainCoordinator} queue headroom;</li>
 *   <li>Re-dirties already-tracked horizontal neighbors on chunk load / biome update and
 *       face-adjacent neighbors on light updates;</li>
 *   <li>Evicts old GPU slots cleanly whenever a previously resident section becomes all-air;</li>
 *   <li>Commits residency solely from real GPU upload outcomes and restores dropped, slab-rejected,
 *       or retention-evicted still-loaded sections back to {@code STATE_DIRTY}.</li>
 * </ul>
 */
public final class CowSectionStreamDriver {

    /** Maximum COW snapshots captured on the main client thread per frame. */
    public static final int DEFAULT_MAX_SNAPSHOTS_PER_FRAME = 32;
    /** Minimum COW snapshots guaranteed per frame before enforcing the main-thread capture time budget. */
    private static final int MIN_SNAPSHOTS_PER_FRAME = 4;
    /** Soft main-thread COW snapshot capture time budget ({@code 1.25 ms}) preventing 10+ ms spikes. */
    private static final long MAX_SNAPSHOT_CAPTURE_BUDGET_NANOS = 1_250_000L;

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
                    dev.voxelc.core.lod.Stream1QuadList.EMPTY,
                    0,
                    0);

    private final WorldStreamingScheduler scheduler;
    private final long[] batchKeys = new long[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final byte[] batchLods = new byte[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final int[] batchFlags = new int[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final long[] batchGens = new long[WorldStreamingScheduler.MAX_POLL_BATCH];

    private int minSecY = -4;
    private int maxSecY = 20;
    private boolean initialWorldSeeded;
    private volatile VclodRegionDiskCache vclodDiskCache;

    public CowSectionStreamDriver() {
        this(new WorldStreamingScheduler());
    }

    public CowSectionStreamDriver(WorldStreamingScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /** Attaches the {@code .vclod} LZ4 region disk cache for warm {@code LOD >= 1} hits and write-behind persistence. */
    public void setVclodDiskCache(VclodRegionDiskCache cache) {
        this.vclodDiskCache = cache;
    }

    public WorldStreamingScheduler scheduler() {
        return scheduler;
    }

    /**
     * Marks all non-air sections (and any air sections replacing a previously resident GPU slot)
     * of a newly loaded chunk column dirty, and re-dirties already-tracked sections in the 8
     * adjacent horizontal chunk columns so chunk-border faces, AO, fluids, and 18^3 CTM halos heal.
     */
    public void onChunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null) {
            scheduler.onChunkColumnLoaded(chunkX, chunkZ, minSecY, maxSecY);
            dirtyTrackedHorizontalNeighbors(chunkX, chunkZ, minSecY, maxSecY, ChunkResidencyTable.DIRTY_GEO);
            return;
        }
        updateVerticalBounds(level);
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        int levelMaxSecY = levelMinSecY + sections.length - 1;
        int topNonAirSy = ChunkResidencyTable.UNKNOWN_TOP_SECTION_Y;
        // Top-down iteration ensures surface & canopy sections enter residency first and records topNonAirSy.
        for (int i = sections.length - 1; i >= 0; i--) {
            int sy = levelMinSecY + i;
            LevelChunkSection sec = sections[i];
            boolean onlyAir = (sec == null || sec.hasOnlyAir());
            if (!onlyAir) {
                if (topNonAirSy == ChunkResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                    topNonAirSy = sy;
                }
                scheduler.onSectionDirty(chunkX, sy, chunkZ, ChunkResidencyTable.DIRTY_GEO);
            } else {
                // If a chunk packet replaced a previously resident section with all-air, re-dirty to evict ghost GPU geometry.
                long key = ChunkResidencyTable.packSectionPos(chunkX, sy, chunkZ);
                if (scheduler.residency().hasGpuSlot(key)
                        || scheduler.residency().stateOf(key) == ChunkResidencyTable.STATE_IN_FLIGHT) {
                    scheduler.onSectionDirty(chunkX, sy, chunkZ, ChunkResidencyTable.DIRTY_GEO);
                }
            }
        }
        scheduler.setColumnTopSectionY(chunkX, chunkZ, topNonAirSy);
        dirtyNeighborsWithSharedBoundaryDelta(level, chunkX, chunkZ, sections, levelMinSecY);
    }

    /** Marks the {@code 3×3} chunk neighborhood biome-dirty upon {@code ClientChunkCache.replaceBiomes}. */
    public void onBiomesReplaced(int chunkX, int chunkZ) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int sy = minSecY; sy <= maxSecY; sy++) {
                    scheduler.onTrackedSectionDirty(chunkX + dx, sy, chunkZ + dz, ChunkResidencyTable.DIRTY_BIOME);
                }
            }
        }
    }

    /** Evicts an unloaded chunk column from the authoritative residency table. */
    public void onChunkUnload(int chunkX, int chunkZ) {
        scheduler.onChunkColumnUnloaded(chunkX, chunkZ, minSecY, maxSecY);
    }

    /**
     * Marks the containing section (and any {@code ±1} face/edge/corner neighbor sections when the
     * edited block lies on a {@code 0} or {@code 15} section boundary) as high-priority dirty so
     * {@code 18×18×18} halo AO, face culling, and future CTM stay exact on the same frame.
     */
    public void onBlockDirty(BlockPos pos) {
        if (pos == null) {
            return;
        }
        int bx = pos.getX();
        int by = pos.getY();
        int bz = pos.getZ();
        int sx = SectionPos.blockToSectionCoord(bx);
        int sy = SectionPos.blockToSectionCoord(by);
        int sz = SectionPos.blockToSectionCoord(bz);
        int lx = bx & 15;
        int ly = by & 15;
        int lz = bz & 15;
        int dxMin = lx == 0 ? -1 : 0;
        int dxMax = lx == 15 ? 1 : 0;
        int dyMin = ly == 0 ? -1 : 0;
        int dyMax = ly == 15 ? 1 : 0;
        int dzMin = lz == 0 ? -1 : 0;
        int dzMax = lz == 15 ? 1 : 0;
        int neighborFlags = ChunkResidencyTable.DIRTY_GEO | ChunkResidencyTable.DIRTY_HIGH_PRIORITY;
        int syncFlags = neighborFlags | ChunkResidencyTable.DIRTY_SYNC_EDIT;
        for (int nsy = sy + dyMin; nsy <= sy + dyMax; nsy++) {
            for (int nsz = sz + dzMin; nsz <= sz + dzMax; nsz++) {
                for (int nsx = sx + dxMin; nsx <= sx + dxMax; nsx++) {
                    boolean isCenter = (nsx == sx && nsy == sy && nsz == sz);
                    scheduler.onSectionDirty(nsx, nsy, nsz, isCenter ? syncFlags : neighborFlags);
                }
            }
        }
    }

    /** Marks the edited section for immediate sync and its 26 neighbors for high-priority worker meshing. */
    public void onSectionDirtyWithNeighbors(int sx, int sy, int sz) {
        int neighborFlags = ChunkResidencyTable.DIRTY_GEO | ChunkResidencyTable.DIRTY_HIGH_PRIORITY;
        scheduler.onSectionRangeDirty(sx - 1, sy - 1, sz - 1, sx + 1, sy + 1, sz + 1, neighborFlags);
        scheduler.onSectionDirty(sx, sy, sz, neighborFlags | ChunkResidencyTable.DIRTY_SYNC_EDIT);
    }

    /** Marks an inclusive 3D section range dirty. */
    public void onSectionRangeDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        scheduler.onSectionRangeDirty(minX, minY, minZ, maxX, maxY, maxZ, ChunkResidencyTable.DIRTY_GEO);
    }

    /**
     * Marks {@code (sx, sy, sz)} light-dirty AND re-dirties any already-tracked face-adjacent
     * neighbor so light changes in air sections (e.g. roof overhang above ground) update the
     * neighbor's {@code ±1} smooth-light halo.
     */
    public void onLightUpdate(int sx, int sy, int sz) {
        scheduler.onSectionDirty(sx, sy, sz, ChunkResidencyTable.DIRTY_LIGHT);
        for (int d = 0; d < 6; d++) {
            scheduler.onTrackedSectionDirty(
                    sx + FACE_DX[d], sy + FACE_DY[d], sz + FACE_DZ[d], ChunkResidencyTable.DIRTY_LIGHT);
        }
    }

    /** Requests a full re-seed of currently loaded client chunks on the next frame (used by {@code forceRebuildSections}). */
    public void requestFullReseed() {
        initialWorldSeeded = false;
    }

    /** Resets scheduler state and initial seeding flag on world/dimension switch. */
    public void onWorldReset() {
        initialWorldSeeded = false;
        scheduler.onWorldReset();
    }

    /** Callback from {@link TerrainCoordinator} whenever an in-flight/queued section is dropped or pruned. */
    public void onSectionDropped(int sx, int sy, int sz) {
        scheduler.onSectionDropped(sx, sy, sz);
    }

    /** Callback from {@code SectionUploadController} reflecting the real GPU upload/eviction outcome. */
    public void onSectionUploadOutcome(int sx, int sy, int sz, byte lodLevel, boolean uploaded, boolean empty) {
        scheduler.onSectionUploadOutcome(sx, sy, sz, lodLevel, uploaded, empty);
    }

    /** Convenience overload for legacy {@code LOD 0} callers/tests. */
    public void onSectionUploadOutcome(int sx, int sy, int sz, boolean uploaded, boolean empty) {
        scheduler.onSectionUploadOutcome(sx, sy, sz, (byte) 0, uploaded, empty);
    }

    /** Callback from {@code VmaRegionArena} whenever a resident section is evicted (retention or slab pressure). */
    public void onArenaSectionEvicted(int sx, int sy, int sz) {
        scheduler.onArenaSectionEvicted(sx, sy, sz);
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
            int maxSnapshotsPerFrame
    ) {
        if (level == null || coordinator == null || assetContext == null) {
            return 0;
        }
        updateVerticalBounds(level);
        if (!initialWorldSeeded) {
            seedLoadedChunksOnce(level, camX, camZ, Math.clamp(seedRadiusChunks, 4, 64));
            initialWorldSeeded = true;
        }
        scheduler.setMaxStreamingDistanceSections(Math.max(4, seedRadiusChunks) + 1);
        scheduler.updateCamera(camX, camY, camZ, dtSeconds, clipmapRingRadiiBlocks);

        // Gate polling by TerrainCoordinator headroom so sections are never trimmed/dropped on ingress.
        int queueHeadroom = Math.max(0, coordinator.maxQueuedSections() - coordinator.queuedCount());
        int pendingHeadroom = Math.max(0, TerrainCoordinator.MAX_PENDING_UPLOADS - coordinator.pendingUploadCount());
        int cappedBudget = Math.min(Math.min(maxSnapshotsPerFrame, WorldStreamingScheduler.MAX_POLL_BATCH),
                Math.min(queueHeadroom, pendingHeadroom));
        if (cappedBudget <= 0) {
            return 0;
        }

        int polled = scheduler.pollNextBatch(cappedBudget, batchKeys, batchLods, batchFlags, batchGens);
        if (polled == 0) {
            return 0;
        }

        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        int levelMinSecY = level.getMinSectionY();
        int levelMaxSecY = level.getMaxSectionY();
        long epoch = scheduler.worldEpoch();
        long compileStartNanos = Util.getNanos();
        VclodRegionDiskCache diskCache = this.vclodDiskCache;
        int dispatched = 0;

        for (int i = 0; i < polled; i++) {
            int flags = batchFlags[i];
            boolean highPrio = (flags & ChunkResidencyTable.DIRTY_HIGH_PRIORITY) != 0;
            if (!highPrio && dispatched >= MIN_SNAPSHOTS_PER_FRAME
                    && (Util.getNanos() - compileStartNanos) >= MAX_SNAPSHOT_CAPTURE_BUDGET_NANOS) {
                for (int j = i; j < polled; j++) {
                    scheduler.onSectionCancelled(batchKeys[j], epoch, batchGens[j], batchFlags[j]);
                }
                break;
            }

            long key = batchKeys[i];
            int sx = ChunkResidencyTable.unpackX(key);
            int sy = ChunkResidencyTable.unpackY(key);
            int sz = ChunkResidencyTable.unpackZ(key);
            byte targetLod = batchLods[i];
            long gen = batchGens[i];

            LevelChunk centerChunk = level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
            if (centerChunk == null || sy < levelMinSecY || sy > levelMaxSecY) {
                scheduler.residency().removeSection(key);
                continue;
            }
            LevelChunkSection[] chunkSections = centerChunk.getSections();
            int secIdx = level.getSectionIndexFromSectionY(sy);
            LevelChunkSection centerSec = (secIdx >= 0 && secIdx < chunkSections.length) ? chunkSections[secIdx] : null;
            if (centerSec == null || centerSec.hasOnlyAir()) {
                if (!scheduler.residency().hasGpuSlot(key)) {
                    scheduler.onSectionCompleted(key, epoch, gen, targetLod, true);
                    continue;
                }
                coordinator.enqueueSection(sx, sy, sz, true, compileStartNanos, () -> EMPTY_AIR_SECTION);
                dispatched++;
                continue;
            }

            // Fast-path DIRTY_LIGHT: update LightGrid & SectionMeta in place with 0 geometry/GreedyMesher work!
            boolean lightOnlyDirty = targetLod == 0
                    && (flags & ChunkResidencyTable.DIRTY_LIGHT) != 0
                    && (flags & (ChunkResidencyTable.DIRTY_GEO
                            | ChunkResidencyTable.DIRTY_BIOME
                            | ChunkResidencyTable.DIRTY_HIGH_PRIORITY)) == 0
                    && scheduler.residency().hasGpuSlot(key)
                    && scheduler.residency().residentLodOf(key) == 0;
            if (lightOnlyDirty) {
                CowSectionSnapshot lightSnap = CowSectionSnapshot.captureLightOnly(level, sx, sy, sz, epoch, gen);
                if (lightSnap != null) {
                    coordinator.enqueuePackedSection(
                            sx, sy, sz, false, compileStartNanos,
                            () -> BackgroundSectionPacker.packLightOnly(lightSnap.packLightGrid(), 0));
                    dispatched++;
                    continue;
                }
            }

            boolean bypassDiskCache = (flags & (ChunkResidencyTable.DIRTY_HIGH_PRIORITY
                    | ChunkResidencyTable.DIRTY_LIGHT
                    | ChunkResidencyTable.DIRTY_BIOME)) != 0;
            if (targetLod > 0 && !bypassDiskCache && diskCache != null) {
                VclodCodec.RegionEntry ramHit = diskCache.findSectionInRam(key, targetLod);
                if (ramHit != null) {
                    coordinator.enqueuePackedSection(
                            sx, sy, sz, false, compileStartNanos,
                            () -> BackgroundSectionPacker.packVclodEntry(ramHit));
                    dispatched++;
                    continue;
                }
                int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
                int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
                if (diskCache.hasRegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                    diskCache.requestAsyncRegionLoad(rx, rz);
                }
            }

            CowSectionSnapshot snapshot = CowSectionSnapshot.captureForLod(
                    level, centerChunk, sx, sy, sz, targetLod, epoch, gen);
            if (snapshot == null) {
                scheduler.residency().removeSection(key);
                continue;
            }

            if (targetLod > 0) {
                dispatchMacroLodSection(
                        key, sx, sy, sz, targetLod, highPrio, bypassDiskCache, compileStartNanos,
                        snapshot, coordinator, assetContext);
                dispatched++;
                continue;
            }

            int chebCam = Math.max(Math.abs(sx - camSecX),
                    Math.max(Math.abs(sy - camSecY), Math.abs(sz - camSecZ)));
            SectionPos sectionPos = snapshot.sectionPos();
            if (highPrio) {
                java.util.function.Supplier<SubchunkExtractor.ExtractedSection> extractor =
                        () -> extractFullLod0Section(sectionPos, snapshot, assetContext, cutoutAlphaMaskRegistry);
                boolean syncEdit = (flags & ChunkResidencyTable.DIRTY_SYNC_EDIT) != 0;
                if (syncEdit && chebCam <= WorldStreamingScheduler.IMMEDIATE_EDIT_RADIUS_SECTIONS) {
                    coordinator.enqueueSectionSync(sx, sy, sz, compileStartNanos, extractor);
                } else {
                    coordinator.enqueueSection(sx, sy, sz, true, compileStartNanos, extractor);
                }
            } else {
                // Route background LOD 0 streaming through CameraSectionPriorityQueue (zero FIFO trail backlog!)
                // and short-circuit to macro LOD 1..3 if the player already flew past R_0 + 32m while queued.
                coordinator.enqueuePackedSection(sx, sy, sz, false, compileStartNanos, () -> {
                    byte liveLod = scheduler.currentTargetLodForSection(sx, sy, sz, 0);
                    if (liveLod > 0) {
                        if (!bypassDiskCache && diskCache != null) {
                            VclodCodec.RegionEntry cached = diskCache.findSection(key, liveLod);
                            if (cached != null) {
                                return BackgroundSectionPacker.packVclodEntry(cached);
                            }
                        }
                        return buildAndCacheMacroPayload(key, liveLod, snapshot, assetContext, diskCache);
                    }
                    BackgroundSectionPacker.PackedSectionPayload lod0Packed = BackgroundSectionPacker.pack(
                            extractFullLod0Section(sectionPos, snapshot, assetContext, cutoutAlphaMaskRegistry));
                    int colTopSy = scheduler.residency().columnTopSectionY(sx, sz);
                    if (diskCache != null
                            && colTopSy != ChunkResidencyTable.UNKNOWN_TOP_SECTION_Y
                            && sy >= colTopSy - 1
                            && diskCache.findSectionInRam(key, (byte) 2) == null) {
                        buildAndCacheMacroPayload(key, 2, snapshot, assetContext, diskCache);
                    }
                    return lod0Packed;
                });
            }
            dispatched++;
        }
        return dispatched;
    }

    private static SubchunkExtractor.ExtractedSection extractFullLod0Section(
            SectionPos sectionPos,
            CowSectionSnapshot snapshot,
            ResourcePackAssetContext assetContext,
            MacroMaskRegistry cutoutAlphaMaskRegistry
    ) {
        BlockModelLighter.enableCaching();
        try {
            MinecraftSubchunkSource source = new MinecraftSubchunkSource(
                    sectionPos, snapshot, assetContext, cutoutAlphaMaskRegistry);
            return SubchunkExtractor.extract(source, source.biomePalette());
        } finally {
            BlockModelLighter.clearCache();
        }
    }

    private void dispatchMacroLodSection(
            long sectionKey,
            int sx,
            int sy,
            int sz,
            byte targetLod,
            boolean highPrio,
            boolean bypassDiskCache,
            long compileStartNanos,
            CowSectionSnapshot snapshot,
            TerrainCoordinator coordinator,
            ResourcePackAssetContext assetContext
    ) {
        VclodRegionDiskCache diskCache = this.vclodDiskCache;
        coordinator.enqueuePackedSection(
                sx, sy, sz, highPrio, compileStartNanos,
                () -> {
                    if (!bypassDiskCache && diskCache != null) {
                        VclodCodec.RegionEntry cached = diskCache.findSection(sectionKey, targetLod);
                        if (cached != null) {
                            return BackgroundSectionPacker.packVclodEntry(cached);
                        }
                    }
                    return buildAndCacheMacroPayload(sectionKey, targetLod, snapshot, assetContext, diskCache);
                });
    }

    static BackgroundSectionPacker.PackedSectionPayload buildAndCacheMacroPayload(
            long sectionKey,
            int targetLod,
            CowSectionSnapshot snapshot,
            ResourcePackAssetContext assetContext,
            VclodRegionDiskCache diskCache
    ) {
        var centerPos = snapshot.sectionPos().origin().offset(8, 8, 8);
        int grassTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.GRASS_COLOR_RESOLVER) & 0xFFFFFF);
        int foliageTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.FOLIAGE_COLOR_RESOLVER) & 0xFFFFFF);
        int waterTintArgb = 0xFF000000
                | (snapshot.getBlockTint(centerPos, BiomeColors.WATER_COLOR_RESOLVER) & 0xFFFFFF);
        MacroVoxelDownsampler.MaterialUvLookup uvLookup = (matId, outUv4) ->
                resolveMaterialAtlasUv(assetContext.blockMaterials(), matId, outUv4);
        var coreSnapshot = snapshot.toCoreSnapshotForMacro();
        if (targetLod == 1) {
            boolean needLod2Archive = diskCache != null && diskCache.findSectionInRam(sectionKey, (byte) 2) == null;
            MacroVoxelDownsampler.Lod1WithLod2Fold folded = MacroVoxelDownsampler.downsampleLod1WithLod2Fold(
                    coreSnapshot, assetContext.blockStateDescriptors(),
                    grassTintArgb, foliageTintArgb, waterTintArgb, uvLookup, needLod2Archive);
            MacroVoxelDownsampler.DownsampledSection lod1 = folded.lod1();
            if (diskCache != null) {
                long now = System.nanoTime();
                if (lod1.generalQuads().isEmpty()) {
                    diskCache.putDownsampledSection(sectionKey, lod1, lod1.visibilityMask(), lod1.uniformLight(), now);
                }
                MacroVoxelDownsampler.DownsampledSection lod2 = folded.lod2();
                if (lod2 != null && lod2.generalQuads().isEmpty()) {
                    diskCache.putDownsampledSection(sectionKey, lod2, lod2.visibilityMask(), lod2.uniformLight(), now);
                }
            }
            return BackgroundSectionPacker.packMacroSection(lod1, lod1.visibilityMask(), lod1.uniformLight());
        }
        MacroVoxelDownsampler.DownsampledSection downsampled =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        coreSnapshot, targetLod, assetContext.blockStateDescriptors(),
                        grassTintArgb, foliageTintArgb, waterTintArgb, uvLookup);
        byte uniformLight = downsampled.uniformLight();
        short visMask = downsampled.visibilityMask();
        if (diskCache != null && downsampled.generalQuads().isEmpty()) {
            diskCache.putDownsampledSection(sectionKey, downsampled, visMask, uniformLight, System.nanoTime());
        }
        return BackgroundSectionPacker.packMacroSection(downsampled, visMask, uniformLight);
    }

    private static boolean resolveMaterialAtlasUv(BlockMaterialRegistry materials, int materialId, float[] outUv4) {
        if (materials == null || materialId <= 0) {
            return false;
        }
        var entry = materials.entry(materialId);
        if (entry == null || entry.variantCount() <= 0) {
            return false;
        }
        var variant = materials.variant(entry.variantOffset());
        if (variant == null) {
            return false;
        }
        outUv4[0] = variant.uvMinU();
        outUv4[1] = variant.uvMinV();
        outUv4[2] = variant.uvMaxU();
        outUv4[3] = variant.uvMaxV();
        return true;
    }

    private void dirtyNeighborsWithSharedBoundaryDelta(
            ClientLevel level, int chunkX, int chunkZ, LevelChunkSection[] loadedSections, int levelMinSecY) {
        ChunkResidencyTable residency = scheduler.residency();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int ncx = chunkX + dx;
                int ncz = chunkZ + dz;
                LevelChunk neighborChunk = level.getChunkSource().getChunk(ncx, ncz, ChunkStatus.FULL, false);
                if (neighborChunk == null) {
                    continue;
                }
                LevelChunkSection[] neighborSections = neighborChunk.getSections();
                int count = Math.min(loadedSections.length, neighborSections.length);
                for (int i = 0; i < count; i++) {
                    LevelChunkSection loaded = loadedSections[i];
                    LevelChunkSection neighbor = neighborSections[i];
                    if (loaded == null || loaded.hasOnlyAir() || neighbor == null || neighbor.hasOnlyAir()) {
                        continue;
                    }
                    int sy = levelMinSecY + i;
                    long nKey = ChunkResidencyTable.packSectionPos(ncx, sy, ncz);
                    byte nState = residency.stateOf(nKey);
                    if (nState != ChunkResidencyTable.STATE_RESIDENT
                            && nState != ChunkResidencyTable.STATE_IN_FLIGHT
                            && !residency.hasGpuSlot(nKey)) {
                        continue;
                    }
                    if (hasSharedBoundaryFaceChange(loaded.getStates(), neighbor.getStates(), dx, dz)) {
                        scheduler.onTrackedSectionDirty(ncx, sy, ncz, ChunkResidencyTable.DIRTY_GEO);
                    }
                }
            }
        }
    }

    /**
     * Returns {@code true} iff the touching boundary face (or vertical corner edge for diagonal
     * neighbors {@code dx != 0 && dz != 0}) between {@code loadedStates} and {@code neighborStates}
     * at offset {@code (dx, dz)} has at least one touching pair of non-air blocks.
     */
    public static boolean hasSharedBoundaryFaceChange(
            PalettedContainer<BlockState> loadedStates,
            PalettedContainer<BlockState> neighborStates,
            int dx,
            int dz
    ) {
        if (loadedStates == null || neighborStates == null || (dx == 0 && dz == 0)) {
            return false;
        }
        if (dx != 0 && dz != 0) {
            int lx = dx > 0 ? 15 : 0;
            int lz = dz > 0 ? 15 : 0;
            int nx = dx > 0 ? 0 : 15;
            int nz = dz > 0 ? 0 : 15;
            for (int y = 0; y < 16; y++) {
                if (!loadedStates.get(lx, y, lz).isAir() && !neighborStates.get(nx, y, nz).isAir()) {
                    return true;
                }
            }
            return false;
        }
        if (dx != 0) {
            int lx = dx > 0 ? 15 : 0;
            int nx = dx > 0 ? 0 : 15;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    if (!loadedStates.get(lx, y, z).isAir() && !neighborStates.get(nx, y, z).isAir()) {
                        return true;
                    }
                }
            }
            return false;
        }
        int lz = dz > 0 ? 15 : 0;
        int nz = dz > 0 ? 0 : 15;
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                if (!loadedStates.get(x, y, lz).isAir() && !neighborStates.get(x, y, nz).isAir()) {
                    return true;
                }
            }
        }
        return false;
    }

    private void dirtyTrackedHorizontalNeighbors(int chunkX, int chunkZ, int minY, int maxY, int flags) {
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

    private void seedLoadedChunksOnce(ClientLevel level, double camX, double camZ, int radiusChunks) {
        int camCx = Math.floorDiv((int) Math.floor(camX), 16);
        int camCz = Math.floorDiv((int) Math.floor(camZ), 16);
        int levelMinSecY = level.getMinSectionY();
        for (int dz = -radiusChunks; dz <= radiusChunks; dz++) {
            for (int dx = -radiusChunks; dx <= radiusChunks; dx++) {
                int cx = camCx + dx;
                int cz = camCz + dz;
                LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) {
                    continue;
                }
                LevelChunkSection[] sections = chunk.getSections();
                int topNonAirSy = ChunkResidencyTable.UNKNOWN_TOP_SECTION_Y;
                for (int i = sections.length - 1; i >= 0; i--) {
                    LevelChunkSection sec = sections[i];
                    if (sec != null && !sec.hasOnlyAir()) {
                        int sy = levelMinSecY + i;
                        if (topNonAirSy == ChunkResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                            topNonAirSy = sy;
                        }
                        scheduler.onSectionDirty(cx, sy, cz, ChunkResidencyTable.DIRTY_GEO);
                    }
                }
                scheduler.setColumnTopSectionY(cx, cz, topNonAirSy);
            }
        }
    }

    private void updateVerticalBounds(ClientLevel level) {
        this.minSecY = Math.min(this.minSecY, level.getMinSectionY());
        this.maxSecY = Math.max(this.maxSecY, level.getMaxSectionY());
    }
}
