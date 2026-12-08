package dev.voxelc.adapter.world;

import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import java.util.Objects;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Authoritative main-thread COW section streaming driver connecting {@link WorldStreamingScheduler}
 * to {@link TerrainCoordinator} via microsecond {@link CowSectionSnapshot} pushes ({@code FR-4}).
 *
 * <p>Holds zero {@code RenderSectionRegion} references and drives meshing strictly from
 * {@code ClientLevel} / {@code ClientChunkCache} dirty events + initial loaded-chunk discovery.
 */
public final class CowSectionStreamDriver {

    /** Maximum COW snapshots captured on the main client thread per frame. */
    public static final int DEFAULT_MAX_SNAPSHOTS_PER_FRAME = 12;

    private final WorldStreamingScheduler scheduler;
    private final long[] batchKeys = new long[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final byte[] batchLods = new byte[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final int[] batchFlags = new int[WorldStreamingScheduler.MAX_POLL_BATCH];
    private final long[] batchGens = new long[WorldStreamingScheduler.MAX_POLL_BATCH];

    private int minSecY = -4;
    private int maxSecY = 20;
    private boolean initialWorldSeeded;

    public CowSectionStreamDriver() {
        this(new WorldStreamingScheduler());
    }

    public CowSectionStreamDriver(WorldStreamingScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    public WorldStreamingScheduler scheduler() {
        return scheduler;
    }

    /** Marks all non-air sections of a newly loaded chunk column dirty. */
    public void onChunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null) {
            scheduler.onChunkColumnLoaded(chunkX, chunkZ, minSecY, maxSecY);
            return;
        }
        updateVerticalBounds(level);
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int levelMinSecY = level.getMinSectionY();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection sec = sections[i];
            if (sec != null && !sec.hasOnlyAir()) {
                scheduler.onSectionDirty(chunkX, levelMinSecY + i, chunkZ, ChunkResidencyTable.DIRTY_GEO);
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
        int flags = ChunkResidencyTable.DIRTY_GEO | ChunkResidencyTable.DIRTY_HIGH_PRIORITY;
        scheduler.onSectionRangeDirty(
                sx + dxMin, sy + dyMin, sz + dzMin,
                sx + dxMax, sy + dyMax, sz + dzMax,
                flags);
    }

    /** Marks a section and its 26 neighbors dirty with high priority. */
    public void onSectionDirtyWithNeighbors(int sx, int sy, int sz) {
        int flags = ChunkResidencyTable.DIRTY_GEO | ChunkResidencyTable.DIRTY_HIGH_PRIORITY;
        scheduler.onSectionRangeDirty(sx - 1, sy - 1, sz - 1, sx + 1, sy + 1, sz + 1, flags);
    }

    /** Marks an inclusive 3D section range dirty. */
    public void onSectionRangeDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        scheduler.onSectionRangeDirty(minX, minY, minZ, maxX, maxY, maxZ, ChunkResidencyTable.DIRTY_GEO);
    }

    /** Marks a section dirty due to sky/block lighting propagation. */
    public void onLightUpdate(int sx, int sy, int sz) {
        scheduler.onSectionDirty(sx, sy, sz, ChunkResidencyTable.DIRTY_LIGHT);
    }

    /** Resets scheduler state and initial seeding flag on world/dimension switch. */
    public void onWorldReset() {
        initialWorldSeeded = false;
        scheduler.onWorldReset();
    }

    /**
     * Advances velocity prediction, seeds already-loaded spawn chunks once on world entry, polls a
     * bounded batch of dirty coordinates, captures microsecond COW {@link CowSectionSnapshot}s on
     * the main thread, and submits them to {@link TerrainCoordinator}.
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
            seedLoadedChunksOnce(level, camX, camZ, Math.clamp(seedRadiusChunks, 4, 32));
            initialWorldSeeded = true;
        }
        scheduler.updateCamera(camX, camY, camZ, dtSeconds, clipmapRingRadiiBlocks);

        int budget = Math.clamp(maxSnapshotsPerFrame, 1, WorldStreamingScheduler.MAX_POLL_BATCH);
        int polled = scheduler.pollNextBatch(budget, batchKeys, batchLods, batchFlags, batchGens);
        if (polled == 0) {
            return 0;
        }

        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        long epoch = scheduler.worldEpoch();
        long compileStartNanos = Util.getNanos();
        int dispatched = 0;

        for (int i = 0; i < polled; i++) {
            long key = batchKeys[i];
            int sx = ChunkResidencyTable.unpackX(key);
            int sy = ChunkResidencyTable.unpackY(key);
            int sz = ChunkResidencyTable.unpackZ(key);
            byte targetLod = batchLods[i];
            int flags = batchFlags[i];
            long gen = batchGens[i];

            CowSectionSnapshot snapshot = CowSectionSnapshot.capture(level, sx, sy, sz, epoch, gen);
            if (snapshot == null) {
                scheduler.residency().removeSection(key);
                continue;
            }
            if (snapshot.centerOnlyAir() && (flags & ChunkResidencyTable.DIRTY_HIGH_PRIORITY) == 0) {
                scheduler.onSectionCompleted(key, epoch, gen, targetLod, true);
                continue;
            }

            SectionPos sectionPos = snapshot.sectionPos();
            java.util.function.Supplier<SubchunkExtractor.ExtractedSection> extractor = () -> {
                BlockModelLighter.enableCaching();
                try {
                    MinecraftSubchunkSource source = new MinecraftSubchunkSource(
                            sectionPos, snapshot, assetContext, cutoutAlphaMaskRegistry);
                    SubchunkExtractor.ExtractedSection extracted =
                            SubchunkExtractor.extract(source, source.biomePalette());
                    boolean empty = extracted.snapshot().solidVoxelCount() == 0 && extracted.stream1().isEmpty();
                    scheduler.onSectionCompleted(key, epoch, gen, targetLod, empty);
                    return extracted;
                } finally {
                    BlockModelLighter.clearCache();
                }
            };

            int chebCam = Math.max(Math.abs(sx - camSecX),
                    Math.max(Math.abs(sy - camSecY), Math.abs(sz - camSecZ)));
            boolean highPrio = (flags & ChunkResidencyTable.DIRTY_HIGH_PRIORITY) != 0;
            if (highPrio && chebCam <= WorldStreamingScheduler.IMMEDIATE_EDIT_RADIUS_SECTIONS) {
                coordinator.enqueueSectionSync(sx, sy, sz, compileStartNanos, extractor);
            } else {
                coordinator.enqueueSection(
                        sx, sy, sz,
                        highPrio || chebCam <= WorldStreamingScheduler.IMMEDIATE_EDIT_RADIUS_SECTIONS,
                        compileStartNanos,
                        extractor);
            }
            dispatched++;
        }
        return dispatched;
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
                for (int i = 0; i < sections.length; i++) {
                    LevelChunkSection sec = sections[i];
                    if (sec != null && !sec.hasOnlyAir()) {
                        scheduler.onSectionDirty(cx, levelMinSecY + i, cz, ChunkResidencyTable.DIRTY_GEO);
                    }
                }
            }
        }
    }

    private void updateVerticalBounds(ClientLevel level) {
        this.minSecY = Math.min(this.minSecY, level.getMinSectionY());
        this.maxSecY = Math.max(this.maxSecY, level.getMaxSectionY());
    }
}
