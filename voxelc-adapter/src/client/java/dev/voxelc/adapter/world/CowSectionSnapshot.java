package dev.voxelc.adapter.world;

import dev.voxelc.lod.ir.SectionVisualIR;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

/**
 * Immutable main-thread COW snapshot of a {@code 16×16×16} section plus its complete {@code 3×3×3}
 * neighborhood ({@code [-1..16]^3} {@code 18×18×18} halo covering all 6 face slabs, 12 edges, and
 * 8 diagonal corners, biomes, and sky/block light) backed purely by {@link PalettedContainer#copy()},
 * {@link PalettedContainerRO#copy()}, and {@link DataLayer#copy()} ({@code FR-4}, {@code [DEC-20261208-02]}).
 *
 * <p>Resolves Minecraft's implicit open-sky and upward-inherited null sky-light {@link DataLayer}s
 * accurately on capture, performs Vanilla {@code biomeBlendRadius} box averaging in
 * {@link #getBlockTint(BlockPos, ColorResolver)}, and retains zero {@link ClientLevel},
 * {@link LevelChunk}, or {@code RenderSectionRegion} references.
 */
public final class CowSectionSnapshot implements BlockAndTintGetter, VoxelSectionView {

    private static final BlockState AIR_STATE = Blocks.AIR.defaultBlockState();
    private static final DataLayer FULL_SKY_LIGHT = new DataLayer(15);
    private static final byte[] EMPTY_LIGHT_HALO = new byte[VoxelSectionSnapshot.HALO_VOLUME];
    private static final int BORDER_HALO_VOLUME = 1736; // 18^3 - 16^3
    private static final int CENTER_VOLUME = 4096; // 16^3
    private static final int BIOME_GRID_6_VOLUME = 6 * 6 * 6;
    private static final int CARDINAL_HORIZONTAL_COLUMNS_MASK = (1 << 1) | (1 << 3) | (1 << 5) | (1 << 7);
    private static final int ALL_HORIZONTAL_COLUMNS_MASK = 0x1EF;
    private static final int DEFAULT_BIOME_BLEND_RADIUS = 2;
    private static final int MAX_POOLED_BUFFERS = 512;

    private static final ConcurrentLinkedDeque<byte[]> LIGHT_HALO_POOL = new ConcurrentLinkedDeque<>();
    private static final AtomicInteger LIGHT_HALO_POOL_SIZE = new AtomicInteger();
    private static final ConcurrentLinkedDeque<BlockState[]> BORDER_POOL = new ConcurrentLinkedDeque<>();
    private static final AtomicInteger BORDER_POOL_SIZE = new AtomicInteger();
    private static final ConcurrentLinkedDeque<BlockState[]> CENTER_POOL = new ConcurrentLinkedDeque<>();
    private static final AtomicInteger CENTER_POOL_SIZE = new AtomicInteger();
    private static final ConcurrentLinkedDeque<Holder<Biome>[]> BIOME_GRID_6_POOL = new ConcurrentLinkedDeque<>();
    private static final AtomicInteger BIOME_GRID_6_POOL_SIZE = new AtomicInteger();

    /** Drop-safe wrapper releasing {@link CowSectionSnapshot} on worker completion OR queue cancellation. */
    private static final class ReleasableSnapshotSupplier<R> implements Supplier<R>, AutoCloseable {
        private final CowSectionSnapshot snapshot;
        private final Function<CowSectionSnapshot, R> work;
        private final AtomicBoolean released = new AtomicBoolean(false);

        ReleasableSnapshotSupplier(CowSectionSnapshot snapshot, Function<CowSectionSnapshot, R> work) {
            this.snapshot = snapshot;
            this.work = work;
        }

        @Override
        public R get() {
            if (snapshot == null) {
                return work.apply(null);
            }
            // Acquire an execution ref so concurrent task cancellation/close() on the main thread
            // cannot return pooled halo/border buffers or break retain() while the worker is running.
            if (!snapshot.tryRetain()) {
                return null;
            }
            try {
                return work.apply(snapshot);
            } finally {
                snapshot.release();
                close();
            }
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true) && snapshot != null) {
                snapshot.release();
            }
        }
    }

    /** Wraps {@code work} over {@code snapshot} so both worker execution and task cancellation release pooled buffers. */
    public static <R> Supplier<R> wrapReleaseTask(
            CowSectionSnapshot snapshot, Function<CowSectionSnapshot, R> work) {
        Objects.requireNonNull(work, "work");
        return snapshot == null ? () -> work.apply(null) : new ReleasableSnapshotSupplier<>(snapshot, work);
    }

    /** Idempotently triggers release hook on cancelled/pruned {@code AutoCloseable} task suppliers. */
    public static void releaseIfAutoCloseable(Object candidate) {
        if (candidate instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception _) {
                // Best-effort drop release
            }
        }
    }

    private static byte[] acquirePooledLightHalo() {
        byte[] buf = LIGHT_HALO_POOL.pollFirst();
        if (buf != null) {
            LIGHT_HALO_POOL_SIZE.decrementAndGet();
            return buf;
        }
        return new byte[VoxelSectionSnapshot.HALO_VOLUME];
    }

    private static void returnPooledLightHalo(byte[] buf) {
        if (buf == null || buf == EMPTY_LIGHT_HALO || buf.length != VoxelSectionSnapshot.HALO_VOLUME) {
            return;
        }
        if (LIGHT_HALO_POOL_SIZE.get() >= MAX_POOLED_BUFFERS) {
            return;
        }
        Arrays.fill(buf, (byte) 0);
        if (LIGHT_HALO_POOL_SIZE.incrementAndGet() <= MAX_POOLED_BUFFERS) {
            LIGHT_HALO_POOL.offerFirst(buf);
        } else {
            LIGHT_HALO_POOL_SIZE.decrementAndGet();
        }
    }

    private static BlockState[] acquirePooledBorderArray() {
        BlockState[] buf = BORDER_POOL.pollFirst();
        if (buf != null) {
            BORDER_POOL_SIZE.decrementAndGet();
            return buf;
        }
        return new BlockState[BORDER_HALO_VOLUME];
    }

    private static void returnPooledBorderArray(BlockState[] buf) {
        if (buf == null || buf.length != BORDER_HALO_VOLUME) {
            return;
        }
        Arrays.fill(buf, null);
        if (BORDER_POOL_SIZE.get() >= MAX_POOLED_BUFFERS) {
            return;
        }
        if (BORDER_POOL_SIZE.incrementAndGet() <= MAX_POOLED_BUFFERS) {
            BORDER_POOL.offerFirst(buf);
        } else {
            BORDER_POOL_SIZE.decrementAndGet();
        }
    }

    private static BlockState[] acquirePooledCenterArray() {
        BlockState[] buf = CENTER_POOL.pollFirst();
        if (buf != null) {
            CENTER_POOL_SIZE.decrementAndGet();
            return buf;
        }
        return new BlockState[CENTER_VOLUME];
    }

    private static void returnPooledCenterArray(BlockState[] buf) {
        if (buf == null || buf.length != CENTER_VOLUME) {
            return;
        }
        Arrays.fill(buf, null);
        if (CENTER_POOL_SIZE.get() >= MAX_POOLED_BUFFERS) {
            return;
        }
        if (CENTER_POOL_SIZE.incrementAndGet() <= MAX_POOLED_BUFFERS) {
            CENTER_POOL.offerFirst(buf);
        } else {
            CENTER_POOL_SIZE.decrementAndGet();
        }
    }

    @SuppressWarnings("unchecked")
    private static Holder<Biome>[] acquirePooledBiomeGrid6() {
        Holder<Biome>[] buf = BIOME_GRID_6_POOL.pollFirst();
        if (buf != null) {
            BIOME_GRID_6_POOL_SIZE.decrementAndGet();
            return buf;
        }
        return new Holder[BIOME_GRID_6_VOLUME];
    }

    private static void returnPooledBiomeGrid6(Holder<Biome>[] buf) {
        if (buf == null || buf.length != BIOME_GRID_6_VOLUME) {
            return;
        }
        Arrays.fill(buf, null);
        if (BIOME_GRID_6_POOL_SIZE.get() >= MAX_POOLED_BUFFERS) {
            return;
        }
        if (BIOME_GRID_6_POOL_SIZE.incrementAndGet() <= MAX_POOLED_BUFFERS) {
            BIOME_GRID_6_POOL.offerFirst(buf);
        } else {
            BIOME_GRID_6_POOL_SIZE.decrementAndGet();
        }
    }

    static int pooledLightHaloCount() {
        return LIGHT_HALO_POOL.size();
    }

    static int pooledBorderArrayCount() {
        return BORDER_POOL.size();
    }

    static int pooledCenterArrayCount() {
        return CENTER_POOL.size();
    }

    static void clearHaloPoolForTest() {
        LIGHT_HALO_POOL.clear();
        LIGHT_HALO_POOL_SIZE.set(0);
        BORDER_POOL.clear();
        BORDER_POOL_SIZE.set(0);
        CENTER_POOL.clear();
        CENTER_POOL_SIZE.set(0);
        BIOME_GRID_6_POOL.clear();
        BIOME_GRID_6_POOL_SIZE.set(0);
        PalettedSectionFastReader.clearPoolsForTest();
    }

    private final int sectionX;
    private final int sectionY;
    private final int sectionZ;
    private final int minBlockX;
    private final int minBlockY;
    private final int minBlockZ;
    private final int minY;
    private final int height;
    private final long worldEpoch;
    private final long generation;
    private final boolean centerOnlyAir;
    private final int biomeBlendRadius;
    private final int residentCardinalMask;
    private final boolean dimensionHasSkyLight;
    private final CardinalLighting cardinalLighting;

    private final AtomicInteger refCount = new AtomicInteger(1);
    private final PalettedContainer<BlockState> centerStates;
    private final BlockState uniformCenterState;
    private BlockState[] centerFlatStates;
    private PalettedSectionFastReader.RawCenterSnapshot centerRawSnapshot;
    private BlockState[] borderStates;
    private Holder<Biome>[] biomeGrid;
    private final boolean pooledBiomeGridOwned;
    private final int biomeDimXz;
    private final int biomeOffXz;
    private byte[] packedLightHalo;
    private final boolean pooledLightOwned;
    private final int[] neighborOctantMasks = {-1, -1, -1, -1, -1, -1};
    private volatile byte computedOctantFullOpaque8;
    private volatile boolean hasComputedOctantFullOpaque8;
    private PalettedContainer<BlockState> below1FluidStates;
    private PalettedContainer<BlockState> below2FluidStates;

    CowSectionSnapshot(
            int sectionX, int sectionY, int sectionZ, int minY, int height,
            long worldEpoch, long generation, boolean centerOnlyAir, int biomeBlendRadius,
            CardinalLighting cardinalLighting,
            PalettedContainer<BlockState>[] blockStates, PalettedContainerRO<Holder<Biome>>[] biomes,
            DataLayer[] skyLight, DataLayer[] blockLight) {
        this(sectionX, sectionY, sectionZ, minY, height, worldEpoch, generation, centerOnlyAir,
                biomeBlendRadius, 0x3F, false, cardinalLighting,
                Objects.requireNonNull(blockStates, "blockStates")[neighborIndex(0, 0, 0)],
                extractBorderFromContainers(blockStates),
                extractBiomeGridFromContainers(Objects.requireNonNull(biomes, "biomes"), Math.clamp(biomeBlendRadius, 0, 7)),
                Math.clamp(biomeBlendRadius, 0, 7) > 4 ? 8 : 6,
                Math.clamp(biomeBlendRadius, 0, 7) > 4 ? 2 : 1,
                packFromDataLayers(Objects.requireNonNull(skyLight, "skyLight"),
                        Objects.requireNonNull(blockLight, "blockLight")));
    }

    CowSectionSnapshot(
            int sectionX, int sectionY, int sectionZ, int minY, int height,
            long worldEpoch, long generation, boolean centerOnlyAir, int biomeBlendRadius,
            int residentCardinalMask, boolean dimensionHasSkyLight, CardinalLighting cardinalLighting,
            PalettedContainer<BlockState> centerStates, BlockState[] borderStates,
            Holder<Biome>[] biomeGrid, int biomeDimXz, int biomeOffXz,
            byte[] packedLightHalo) {
        this(sectionX, sectionY, sectionZ, minY, height, worldEpoch, generation, centerOnlyAir,
                biomeBlendRadius, residentCardinalMask, dimensionHasSkyLight, cardinalLighting,
                centerStates, null, null, null, borderStates, biomeGrid, false, biomeDimXz, biomeOffXz, packedLightHalo);
    }

    CowSectionSnapshot(
            int sectionX, int sectionY, int sectionZ, int minY, int height,
            long worldEpoch, long generation, boolean centerOnlyAir, int biomeBlendRadius,
            int residentCardinalMask, boolean dimensionHasSkyLight, CardinalLighting cardinalLighting,
            PalettedContainer<BlockState> centerStates, BlockState uniformCenterState, BlockState[] centerFlatStates,
            PalettedSectionFastReader.RawCenterSnapshot centerRawSnapshot,
            BlockState[] borderStates, Holder<Biome>[] biomeGrid, boolean pooledBiomeGridOwned,
            int biomeDimXz, int biomeOffXz, byte[] packedLightHalo) {
        this.sectionX = sectionX;
        this.sectionY = sectionY;
        this.sectionZ = sectionZ;
        this.minBlockX = SectionPos.sectionToBlockCoord(sectionX);
        this.minBlockY = SectionPos.sectionToBlockCoord(sectionY);
        this.minBlockZ = SectionPos.sectionToBlockCoord(sectionZ);
        this.minY = minY;
        this.height = height;
        this.worldEpoch = worldEpoch;
        this.generation = generation;
        this.centerOnlyAir = centerOnlyAir;
        this.biomeBlendRadius = Math.clamp(biomeBlendRadius, 0, 7);
        this.residentCardinalMask = residentCardinalMask & 0x3F;
        this.dimensionHasSkyLight = dimensionHasSkyLight;
        this.cardinalLighting = cardinalLighting != null ? cardinalLighting : CardinalLighting.DEFAULT;
        this.centerStates = centerStates;
        this.uniformCenterState = uniformCenterState;
        this.centerFlatStates = centerFlatStates;
        this.centerRawSnapshot = centerRawSnapshot;
        this.borderStates = borderStates;
        this.biomeGrid = biomeGrid;
        this.pooledBiomeGridOwned = pooledBiomeGridOwned;
        this.biomeDimXz = biomeDimXz;
        this.biomeOffXz = biomeOffXz;
        this.packedLightHalo = Objects.requireNonNull(packedLightHalo, "packedLightHalo");
        this.pooledLightOwned = this.packedLightHalo != EMPTY_LIGHT_HALO;
    }

    /** Increments reference count so shared snapshot buffers remain valid across concurrent consumers. */
    public CowSectionSnapshot retain() {
        if (!tryRetain()) {
            throw new IllegalStateException("Cannot retain already-released CowSectionSnapshot");
        }
        return this;
    }

    /** Atomically increments reference count if still alive, returning {@code false} if already released. */
    public boolean tryRetain() {
        while (true) {
            int cur = refCount.get();
            if (cur <= 0) {
                return false;
            }
            if (refCount.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    /** Decrements reference count and returns owned halo/border buffers to the bounded pool at zero. */
    public void release() {
        while (true) {
            int cur = refCount.get();
            if (cur <= 0) {
                return;
            }
            if (refCount.compareAndSet(cur, cur - 1)) {
                if (cur == 1) {
                    BlockState[] center = this.centerFlatStates;
                    this.centerFlatStates = null;
                    returnPooledCenterArray(center);
                    PalettedSectionFastReader.RawCenterSnapshot rawSnap = this.centerRawSnapshot;
                    this.centerRawSnapshot = null;
                    if (rawSnap != null) {
                        rawSnap.release();
                    }
                    BlockState[] border = this.borderStates;
                    this.borderStates = null;
                    returnPooledBorderArray(border);
                    byte[] light = this.packedLightHalo;
                    this.packedLightHalo = EMPTY_LIGHT_HALO;
                    if (pooledLightOwned) {
                        returnPooledLightHalo(light);
                    }
                    Holder<Biome>[] bg = this.biomeGrid;
                    this.biomeGrid = null;
                    if (pooledBiomeGridOwned) {
                        returnPooledBiomeGrid6(bg);
                    }
                    this.below1FluidStates = null;
                    this.below2FluidStates = null;
                }
                return;
            }
        }
    }

    /** Returns {@code true} once the final reference has released this snapshot's pooled buffers. */
    public boolean isReleased() {
        return refCount.get() <= 0;
    }

    /**
     * Captures a microsecond COW snapshot of section {@code (sx, sy, sz)} and its {@code 3×3×3}
     * neighborhood on the main client thread. Returns {@code null} if the center chunk is unloaded.
     */
    public static CowSectionSnapshot capture(
            ClientLevel level,
            int sx,
            int sy,
            int sz,
            long worldEpoch,
            long generation
    ) {
        return captureWithCenterChunk(level, null, sx, sy, sz, worldEpoch, generation);
    }

    /**
     * Captures a microsecond COW snapshot using {@code centerChunkOverride} when invoked from
     * {@code ClientLevel.unload(LevelChunk)} after {@code ClientChunkCache} already detached the
     * unloading chunk from its live storage grid.
     */
    public static CowSectionSnapshot captureWithCenterChunk(
            ClientLevel level,
            LevelChunk centerChunkOverride,
            int sx,
            int sy,
            int sz,
            long worldEpoch,
            long generation
    ) {
        return captureForLod(level, centerChunkOverride, sx, sy, sz, (byte) 0, worldEpoch, generation);
    }

    /**
     * Captures a COW snapshot tailored to {@code targetLod}: full {@code 3×3×3} ({@code 27}-section)
     * halo for {@code LOD 0} smooth lighting/AO/CTM, or a lightweight {@code 7}-cardinal-neighbor
     * snapshot ({@code |dx| + |dy| + |dz| <= 1} block states + center biome + cardinal lights) for
     * {@code LOD >= 1} macro downsampling (cutting Render-Thread container & light copies by {@code ~5×}).
     */
    @SuppressWarnings("unchecked")
    public static CowSectionSnapshot captureForLod(
            ClientLevel level,
            LevelChunk centerChunkOverride,
            int sx,
            int sy,
            int sz,
            byte targetLod,
            long worldEpoch,
            long generation
    ) {
        return captureForLod(level, centerChunkOverride, sx, sy, sz, targetLod, worldEpoch, generation, false);
    }

    @SuppressWarnings("unchecked")
    public static CowSectionSnapshot captureForLod(
            ClientLevel level,
            LevelChunk centerChunkOverride,
            int sx,
            int sy,
            int sz,
            byte targetLod,
            long worldEpoch,
            long generation,
            boolean captureBelowOptical
    ) {
        if (level == null) {
            return null;
        }
        LevelChunk centerChunk = centerChunkOverride != null
                ? centerChunkOverride
                : level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
        if (centerChunk == null) {
            return null;
        }
        int minSectionY = level.getMinSectionY();
        int maxSectionY = level.getMaxSectionY();
        if (sy < minSectionY || sy > maxSectionY) {
            return null;
        }
        LevelChunkSection[] centerSections = centerChunk.getSections();
        int centerSecIdx = level.getSectionIndexFromSectionY(sy);
        LevelChunkSection centerSec = (centerSecIdx >= 0 && centerSecIdx < centerSections.length)
                ? centerSections[centerSecIdx] : null;
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        if (centerSec == null || centerSec.hasOnlyAir()) {
            return new CowSectionSnapshot(
                    sx, sy, sz, level.getMinY(), level.getHeight(), worldEpoch, generation, true,
                    0, 0x3F, hasSkyLight, level.cardinalLighting(),
                    null, null, null, 0, 0, EMPTY_LIGHT_HALO);
        }

        boolean macroFastPath = targetLod > 0;
        PalettedContainer<BlockState> srcCenter = centerSec.getStates();
        boolean hasFluidInCenter = (macroFastPath || captureBelowOptical)
                && srcCenter.maybeHas(st -> !st.getFluidState().isEmpty());
        boolean captureBiomeGrid = !macroFastPath || hasFluidInCenter;
        int blendRadius = captureBiomeGrid
                ? (macroFastPath ? Math.min(2, resolveClientBiomeBlendRadius()) : resolveClientBiomeBlendRadius())
                : 0;
        int bDimXz = captureBiomeGrid ? (blendRadius > 4 ? 8 : 6) : 1;
        int bOffXz = captureBiomeGrid ? (blendRadius > 4 ? 2 : 1) : 0;
        boolean pooledBiomeOwned = captureBiomeGrid && bDimXz == 6;
        Holder<Biome>[] biomeGrid = pooledBiomeOwned
                ? acquirePooledBiomeGrid6()
                : new Holder[captureBiomeGrid ? (6 * bDimXz * bDimXz) : 1];

        BlockState uniformCenter = null;
        BlockState[] flatCenter = null;
        PalettedSectionFastReader.RawCenterSnapshot rawCenter =
                PalettedSectionFastReader.tryCaptureCenter(srcCenter);
        if (rawCenter != null && rawCenter.isUniform()) {
            uniformCenter = rawCenter.uniformState;
            rawCenter = null;
        } else if (rawCenter == null) {
            BlockState firstCenter = srcCenter.get(0, 0, 0);
            if (!srcCenter.maybeHas(s -> s != firstCenter)) {
                uniformCenter = firstCenter;
            } else {
                flatCenter = copyCenterStatesFallback(srcCenter);
            }
        }
        BlockState[] borderStates = null;
        byte[] packedLightHalo = acquirePooledLightHalo();

        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener skyListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.SKY) : null;
        LayerLightEventListener blockListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.BLOCK) : null;
        FrameLightLayerCache lightCache = FrameLightLayerCache.currentActive();
        BlockPos.MutableBlockPos edgeLightPos = new BlockPos.MutableBlockPos();

        int residentMask = (1 << 2) | (1 << 3);
        int loadedColumnsMask = 1 << 4;
        for (int dx = -1; dx <= 1; dx++) {
            int ncx = sx + dx;
            for (int dz = -1; dz <= 1; dz++) {
                if (macroFastPath && dx != 0 && dz != 0) continue;
                int ncz = sz + dz;
                LevelChunk chunk = (dx == 0 && dz == 0)
                        ? centerChunk : level.getChunkSource().getChunk(ncx, ncz, ChunkStatus.FULL, false);
                if (chunk != null) {
                    loadedColumnsMask |= 1 << ((dz + 1) * 3 + (dx + 1));
                    if (dx == 1 && dz == 0) residentMask |= 1;
                    else if (dx == -1 && dz == 0) residentMask |= 2;
                    else if (dx == 0 && dz == 1) residentMask |= 16;
                    else if (dx == 0 && dz == -1) residentMask |= 32;
                }
                LevelChunkSection[] chunkSections = chunk != null ? chunk.getSections() : null;
                boolean skyAboveResolved = false;
                DataLayer carriedSkyDl = null;
                int carriedUniformSky = 15;
                for (int dy = 1; dy >= -1; dy--) {
                    int manhattan = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                    if (macroFastPath && manhattan > 1) continue;
                    int nsy = sy + dy;
                    if (chunkSections != null && nsy >= minSectionY && nsy <= maxSectionY) {
                        int secIdx = level.getSectionIndexFromSectionY(nsy);
                        if (secIdx >= 0 && secIdx < chunkSections.length) {
                            LevelChunkSection sec = chunkSections[secIdx];
                            if (sec != null) {
                                if (!(dx == 0 && dy == 0 && dz == 0) && !sec.hasOnlyAir()) {
                                    if (borderStates == null) borderStates = acquirePooledBorderArray();
                                    copyNeighborBorderStates(sec.getStates(), dx, dy, dz, borderStates);
                                }
                                PalettedContainerRO<Holder<Biome>> secBiomes = sec.getBiomes();
                                if (secBiomes != null) {
                                    if (!captureBiomeGrid) {
                                        if (dx == 0 && dy == 0 && dz == 0) biomeGrid[0] = secBiomes.get(2, 2, 2);
                                    } else {
                                        copyNeighborBiomesIntoGrid(secBiomes, dx, dy, dz, bDimXz, bOffXz, biomeGrid);
                                    }
                                }
                            }
                        }
                    }
                    if (chunk != null) {
                        if (manhattan >= 2) {
                            packEdgeOrCornerLightFromCache(
                                    lightCache, hasSkyLight, skyListener, blockListener,
                                    ncx, nsy, ncz, sx, sy, sz, dx, dy, dz, edgeLightPos, packedLightHalo);
                            continue;
                        }
                        DataLayer directSky = (hasSkyLight && skyListener != null)
                                ? getSkyLayerCached(lightCache, skyListener, ncx, nsy, ncz) : null;
                        DataLayer skyDl;
                        boolean extrudeSky = false;
                        int uniformSky = 0;
                        if (hasSkyLight && skyListener != null) {
                            if (directSky != null) {
                                skyDl = directSky;
                                carriedSkyDl = directSky;
                                skyAboveResolved = true;
                            } else {
                                if (!skyAboveResolved) {
                                    carriedSkyDl = findSkyLayerAbove(lightCache, skyListener, ncx, nsy, ncz, maxSectionY);
                                    carriedUniformSky = carriedSkyDl == null ? 15 : 0;
                                    skyAboveResolved = true;
                                }
                                skyDl = carriedSkyDl;
                                extrudeSky = skyDl != null;
                                uniformSky = carriedUniformSky;
                            }
                            if (skyDl != null) {
                                if (skyDl.isDefinitelyFilledWith(15)) { uniformSky = 15; skyDl = null; }
                                else if (skyDl.isDefinitelyFilledWith(0)) { uniformSky = 0; skyDl = null; }
                            }
                        } else {
                            skyDl = null;
                        }
                        packNeighborLightResolved(
                                lightCache, skyDl, extrudeSky, uniformSky, blockListener, ncx, nsy, ncz, dx, dy, dz, packedLightHalo);
                    }
                }
            }
        }
        fillUnloadedHorizontalLightHalo(packedLightHalo, loadedColumnsMask, !macroFastPath, hasSkyLight);

        CowSectionSnapshot snapshot = new CowSectionSnapshot(
                sx, sy, sz, level.getMinY(), level.getHeight(), worldEpoch, generation, false,
                blendRadius, residentMask, hasSkyLight, level.cardinalLighting(),
                null, uniformCenter, flatCenter, rawCenter, borderStates, biomeGrid, pooledBiomeOwned, bDimXz, bOffXz, packedLightHalo);
        if (captureBelowOptical && hasFluidInCenter) {
            captureBelowFluidContainers(level, centerSections, sy, minSectionY, maxSectionY, snapshot);
        }
        return snapshot;
    }

    private static void captureBelowFluidContainers(
            ClientLevel level,
            LevelChunkSection[] centerSections,
            int sy,
            int minSectionY,
            int maxSectionY,
            CowSectionSnapshot dst) {
        PalettedContainer<BlockState> b1 = copyNonAirContainerAt(level, centerSections, sy - 1, minSectionY, maxSectionY);
        if (b1 == null) {
            return;
        }
        PalettedContainer<BlockState> b2 = copyNonAirContainerAt(level, centerSections, sy - 2, minSectionY, maxSectionY);
        dst.attachBelowOpticalContainers(b1, b2);
    }

    private static PalettedContainer<BlockState> copyNonAirContainerAt(
            ClientLevel level,
            LevelChunkSection[] centerSections,
            int secY,
            int minSectionY,
            int maxSectionY) {
        if (secY < minSectionY || secY > maxSectionY) {
            return null;
        }
        int idx = level.getSectionIndexFromSectionY(secY);
        if (idx < 0 || idx >= centerSections.length) {
            return null;
        }
        LevelChunkSection sec = centerSections[idx];
        return (sec != null && !sec.hasOnlyAir()) ? sec.getStates().copy() : null;
    }

    /** Captures ONLY the {@code 18×18×18} sky/block light halo for {@code DIRTY_LIGHT} fast-path updates. */
    @SuppressWarnings("unchecked")
    public static CowSectionSnapshot captureLightOnly(
            ClientLevel level, int sx, int sy, int sz, long worldEpoch, long generation) {
        if (level == null) return null;
        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        LayerLightEventListener blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        int maxSectionY = level.getMaxSectionY();
        byte[] packedLightHalo = acquirePooledLightHalo();
        int residentMask = (1 << 2) | (1 << 3);
        int loadedColumnsMask = 0;
        FrameLightLayerCache lightCache = FrameLightLayerCache.currentActive();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (level.getChunkSource().getChunk(sx + dx, sz + dz, ChunkStatus.FULL, false) == null) continue;
                loadedColumnsMask |= 1 << ((dz + 1) * 3 + (dx + 1));
                if (dx == 1 && dz == 0) residentMask |= 1;
                else if (dx == -1 && dz == 0) residentMask |= 2;
                else if (dx == 0 && dz == 1) residentMask |= 16;
                else if (dx == 0 && dz == -1) residentMask |= 32;
                for (int dy = -1; dy <= 1; dy++) {
                    packNeighborLightIntoHalo(lightCache, skyListener, blockListener, hasSkyLight,
                            sx + dx, sy + dy, sz + dz, maxSectionY, dx, dy, dz, packedLightHalo);
                }
            }
        }
        if ((loadedColumnsMask & (1 << 4)) != 0) {
            fillUnloadedHorizontalLightHalo(packedLightHalo, loadedColumnsMask, true, hasSkyLight);
        }
        return new CowSectionSnapshot(
                sx, sy, sz, level.getMinY(), level.getHeight(), worldEpoch, generation, false,
                0, residentMask, hasSkyLight, level.cardinalLighting(),
                null, null, null, 0, 0, packedLightHalo);
    }

    static int borderIndex(int lx, int ly, int lz) {
        int dx = lx < 0 ? -1 : (lx >= 16 ? 1 : 0);
        int dy = ly < 0 ? -1 : (ly >= 16 ? 1 : 0);
        int dz = lz < 0 ? -1 : (lz >= 16 ? 1 : 0);
        int sum = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
        if (sum == 1) {
            if (dx != 0) return (dx < 0 ? 0 : 256) + ((ly << 4) | lz);
            if (dy != 0) return (dy < 0 ? 512 : 768) + ((lz << 4) | lx);
            return (dz < 0 ? 1024 : 1280) + ((ly << 4) | lx);
        }
        if (sum == 2) {
            if (dx == 0) return 1536 + (((dy < 0 ? 0 : 2) + (dz < 0 ? 0 : 1)) << 4) + lx;
            if (dy == 0) return 1536 + ((4 + (dx < 0 ? 0 : 2) + (dz < 0 ? 0 : 1)) << 4) + ly;
            return 1536 + ((8 + (dx < 0 ? 0 : 2) + (dy < 0 ? 0 : 1)) << 4) + lz;
        }
        return 1728 + ((dx > 0 ? 4 : 0) | (dy > 0 ? 2 : 0) | (dz > 0 ? 1 : 0));
    }

    private static void copyNeighborBorderStates(
            PalettedContainer<BlockState> src, int dx, int dy, int dz, BlockState[] dst) {
        if (PalettedSectionFastReader.tryCopyNeighborBorderStates(src, dx, dy, dz, dst)) {
            return;
        }
        int sum = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
        if (sum == 1) {
            BlockState first = src.get(0, 0, 0);
            if (!src.maybeHas(s -> s != first)) {
                int base = dx != 0 ? (dx < 0 ? 0 : 256)
                        : (dy != 0 ? (dy < 0 ? 512 : 768) : (dz < 0 ? 1024 : 1280));
                Arrays.fill(dst, base, base + 256, first);
                return;
            }
            if (dx != 0) {
                int base = dx < 0 ? 0 : 256;
                int sx = dx < 0 ? 15 : 0;
                for (int ly = 0; ly < 16; ly++) {
                    int row = base + (ly << 4);
                    for (int lz = 0; lz < 16; lz++) {
                        dst[row + lz] = src.get(sx, ly, lz);
                    }
                }
            } else if (dy != 0) {
                int base = dy < 0 ? 512 : 768;
                int sy = dy < 0 ? 15 : 0;
                for (int lz = 0; lz < 16; lz++) {
                    int row = base + (lz << 4);
                    for (int lx = 0; lx < 16; lx++) {
                        dst[row + lx] = src.get(lx, sy, lz);
                    }
                }
            } else {
                int base = dz < 0 ? 1024 : 1280;
                int sz = dz < 0 ? 15 : 0;
                for (int ly = 0; ly < 16; ly++) {
                    int row = base + (ly << 4);
                    for (int lx = 0; lx < 16; lx++) {
                        dst[row + lx] = src.get(lx, ly, sz);
                    }
                }
            }
            return;
        }
        int lx0 = dx < 0 ? -1 : (dx > 0 ? 16 : 0), lx1 = dx < 0 ? -1 : (dx > 0 ? 16 : 15);
        int ly0 = dy < 0 ? -1 : (dy > 0 ? 16 : 0), ly1 = dy < 0 ? -1 : (dy > 0 ? 16 : 15);
        int lz0 = dz < 0 ? -1 : (dz > 0 ? 16 : 0), lz1 = dz < 0 ? -1 : (dz > 0 ? 16 : 15);
        for (int ly = ly0; ly <= ly1; ly++) {
            for (int lz = lz0; lz <= lz1; lz++) {
                for (int lx = lx0; lx <= lx1; lx++) {
                    dst[borderIndex(lx, ly, lz)] = src.get(lx & 15, ly & 15, lz & 15);
                }
            }
        }
    }

    private static void copyNeighborBiomesIntoGrid(
            PalettedContainerRO<Holder<Biome>> src, int dx, int dy, int dz,
            int dimXz, int offXz, Holder<Biome>[] dst) {
        if (PalettedSectionFastReader.tryCopyNeighborBiomesUniform(src, dx, dy, dz, dimXz, offXz, dst)) {
            return;
        }
        int qx0 = dx < 0 ? -offXz : (dx > 0 ? 4 : 0), qx1 = dx < 0 ? -1 : (dx > 0 ? 3 + offXz : 3);
        int qy0 = dy < 0 ? -1 : (dy > 0 ? 4 : 0), qy1 = dy < 0 ? -1 : (dy > 0 ? 4 : 3);
        int qz0 = dz < 0 ? -offXz : (dz > 0 ? 4 : 0), qz1 = dz < 0 ? -1 : (dz > 0 ? 3 + offXz : 3);
        int slice = dimXz * dimXz;
        for (int qy = qy0; qy <= qy1; qy++) {
            int yBase = (qy + 1) * slice;
            for (int qz = qz0; qz <= qz1; qz++) {
                int rowBase = yBase + (qz + offXz) * dimXz;
                for (int qx = qx0; qx <= qx1; qx++) {
                    dst[rowBase + (qx + offXz)] = src.get(qx & 3, qy & 3, qz & 3);
                }
            }
        }
    }

    private static BlockState[] extractBorderFromContainers(PalettedContainer<BlockState>[] states) {
        BlockState[] border = null;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    PalettedContainer<BlockState> c = states[neighborIndex(dx, dy, dz)];
                    if (c != null) {
                        if (border == null) border = acquirePooledBorderArray();
                        copyNeighborBorderStates(c, dx, dy, dz, border);
                    }
                }
            }
        }
        return border;
    }

    @SuppressWarnings("unchecked")
    private static Holder<Biome>[] extractBiomeGridFromContainers(
            PalettedContainerRO<Holder<Biome>>[] biomes, int blendRadius) {
        int dimXz = blendRadius > 4 ? 8 : 6, offXz = blendRadius > 4 ? 2 : 1;
        Holder<Biome>[] grid = new Holder[6 * dimXz * dimXz];
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    PalettedContainerRO<Holder<Biome>> c = biomes[neighborIndex(dx, dy, dz)];
                    if (c != null) copyNeighborBiomesIntoGrid(c, dx, dy, dz, dimXz, offXz, grid);
                }
            }
        }
        return grid;
    }

    private static DataLayer getSkyLayerCached(
            FrameLightLayerCache lightCache, LayerLightEventListener skyListener, int cx, int sy, int cz) {
        return lightCache != null
                ? lightCache.getSkyLayerFast(skyListener, cx, sy, cz)
                : FrameLightLayerCache.getSkyLayer(skyListener, cx, sy, cz);
    }

    private static DataLayer getBlockLayerCached(
            FrameLightLayerCache lightCache, LayerLightEventListener blockListener, int cx, int sy, int cz) {
        return lightCache != null
                ? lightCache.getBlockLayerFast(blockListener, cx, sy, cz)
                : FrameLightLayerCache.getBlockLayer(blockListener, cx, sy, cz);
    }

    private static DataLayer findSkyLayerAbove(
            FrameLightLayerCache lightCache, LayerLightEventListener skyListener, int ncx, int nsy, int ncz, int maxSectionY) {
        int searchTop = Math.max(nsy, maxSectionY + 1);
        for (int upY = nsy + 1; upY <= searchTop; upY++) {
            DataLayer above = getSkyLayerCached(lightCache, skyListener, ncx, upY, ncz);
            if (above != null) {
                return above;
            }
        }
        return null;
    }

    private static void packNeighborLightIntoHalo(
            FrameLightLayerCache lightCache,
            LayerLightEventListener skyListener, LayerLightEventListener blockListener,
            boolean hasSkyLight, int ncx, int nsy, int ncz, int maxSectionY,
            int dx, int dy, int dz, byte[] outHalo) {
        DataLayer skyDl = null;
        boolean extrudeSky = false;
        int uniformSky = 0;
        if (hasSkyLight && skyListener != null) {
            skyDl = getSkyLayerCached(lightCache, skyListener, ncx, nsy, ncz);
            if (skyDl == null) {
                int searchTop = Math.max(nsy, maxSectionY + 1);
                for (int upY = nsy + 1; upY <= searchTop; upY++) {
                    DataLayer above = getSkyLayerCached(lightCache, skyListener, ncx, upY, ncz);
                    if (above != null) { skyDl = above; extrudeSky = true; break; }
                }
                if (skyDl == null) uniformSky = 15;
            }
            if (skyDl != null) {
                if (skyDl.isDefinitelyFilledWith(15)) { uniformSky = 15; skyDl = null; }
                else if (skyDl.isDefinitelyFilledWith(0)) { uniformSky = 0; skyDl = null; }
            }
        }
        packNeighborLightResolved(lightCache, skyDl, extrudeSky, uniformSky, blockListener, ncx, nsy, ncz, dx, dy, dz, outHalo);
    }

    private static BlockState[] copyCenterStatesFallback(PalettedContainer<BlockState> srcCenter) {
        BlockState[] flatCenter = acquirePooledCenterArray();
        for (int ly = 0; ly < 16; ly++) {
            int yBase = ly << 8;
            for (int lz = 0; lz < 16; lz++) {
                int row = yBase | (lz << 4);
                for (int lx = 0; lx < 16; lx++) {
                    flatCenter[row | lx] = srcCenter.get(lx, ly, lz);
                }
            }
        }
        return flatCenter;
    }

    private static void packEdgeOrCornerLightFromCache(
            FrameLightLayerCache lightCache,
            boolean hasSkyLight,
            LayerLightEventListener skyListener,
            LayerLightEventListener blockListener,
            int ncx, int nsy, int ncz,
            int sx, int sy, int sz,
            int dx, int dy, int dz,
            BlockPos.MutableBlockPos pos,
            byte[] outHalo) {
        Object peekSky = (hasSkyLight && lightCache != null)
                ? lightCache.peekSkyLayerFast(skyListener, ncx, nsy, ncz)
                : FrameLightLayerCache.CACHE_MISS;
        Object peekBlk = lightCache != null
                ? lightCache.peekBlockLayerFast(blockListener, ncx, nsy, ncz)
                : FrameLightLayerCache.CACHE_MISS;
        packEdgeOrCornerLightZeroAlloc(
                hasSkyLight, skyListener, blockListener, peekSky, peekBlk,
                sx, sy, sz, dx, dy, dz, pos, outHalo);
    }

    private static void packEdgeOrCornerLightZeroAlloc(
            boolean hasSkyLight,
            LayerLightEventListener skyListener,
            LayerLightEventListener blockListener,
            Object peekSky,
            Object peekBlk,
            int sx, int sy, int sz,
            int dx, int dy, int dz,
            BlockPos.MutableBlockPos pos,
            byte[] outHalo) {
        boolean skyHit = peekSky != FrameLightLayerCache.CACHE_MISS;
        DataLayer cachedSky = skyHit ? (DataLayer) peekSky : null;
        boolean blkHit = peekBlk != FrameLightLayerCache.CACHE_MISS;
        DataLayer cachedBlk = blkHit ? (DataLayer) peekBlk : null;
        if (cachedBlk != null && cachedBlk.isDefinitelyFilledWith(0)) {
            cachedBlk = null;
        }
        int baseX = sx << 4;
        int baseY = sy << 4;
        int baseZ = sz << 4;
        int lx0 = dx < 0 ? -1 : (dx > 0 ? 16 : 0), lx1 = dx < 0 ? -1 : (dx > 0 ? 16 : 15);
        int ly0 = dy < 0 ? -1 : (dy > 0 ? 16 : 0), ly1 = dy < 0 ? -1 : (dy > 0 ? 16 : 15);
        int lz0 = dz < 0 ? -1 : (dz > 0 ? 16 : 0), lz1 = dz < 0 ? -1 : (dz > 0 ? 16 : 15);
        for (int ly = ly0; ly <= ly1; ly++) {
            int syLocal = ly & 15;
            int wy = baseY + ly;
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int lz = lz0; lz <= lz1; lz++) {
                int szLocal = lz & 15;
                int wz = baseZ + lz;
                int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                for (int lx = lx0; lx <= lx1; lx++) {
                    int sxLocal = lx & 15;
                    int sky;
                    if (!hasSkyLight || skyListener == null) {
                        sky = 0;
                    } else if (cachedSky != null) {
                        sky = cachedSky.get(sxLocal, syLocal, szLocal) & 0xF;
                    } else {
                        pos.set(baseX + lx, wy, wz);
                        sky = skyListener.getLightValue(pos) & 0xF;
                    }
                    int blk;
                    if (blockListener == null) {
                        blk = 0;
                    } else if (blkHit) {
                        blk = cachedBlk != null ? (cachedBlk.get(sxLocal, syLocal, szLocal) & 0xF) : 0;
                    } else {
                        pos.set(baseX + lx, wy, wz);
                        blk = blockListener.getLightValue(pos) & 0xF;
                    }
                    outHalo[rowBase + lx + 1] = (byte) ((sky << 4) | blk);
                }
            }
        }
    }

    private static void packNeighborLightResolved(
            FrameLightLayerCache lightCache,
            DataLayer skyDl, boolean extrudeSky, int uniformSky,
            LayerLightEventListener blockListener, int ncx, int nsy, int ncz,
            int dx, int dy, int dz, byte[] outHalo) {
        DataLayer blkDl = blockListener != null ? getBlockLayerCached(lightCache, blockListener, ncx, nsy, ncz) : null;
        if (blkDl != null && blkDl.isDefinitelyFilledWith(0)) blkDl = null;
        if (skyDl == null && blkDl == null && uniformSky == 0) return;

        int lx0 = dx < 0 ? -1 : (dx > 0 ? 16 : 0), lx1 = dx < 0 ? -1 : (dx > 0 ? 16 : 15);
        int ly0 = dy < 0 ? -1 : (dy > 0 ? 16 : 0), ly1 = dy < 0 ? -1 : (dy > 0 ? 16 : 15);
        int lz0 = dz < 0 ? -1 : (dz > 0 ? 16 : 0), lz1 = dz < 0 ? -1 : (dz > 0 ? 16 : 15);
        if (skyDl == null && blkDl == null) {
            byte val = (byte) (uniformSky << 4);
            for (int ly = ly0; ly <= ly1; ly++) {
                int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
                for (int lz = lz0; lz <= lz1; lz++) {
                    int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                    Arrays.fill(outHalo, rowBase + lx0 + 1, rowBase + lx1 + 2, val);
                }
            }
            return;
        }
        for (int ly = ly0; ly <= ly1; ly++) {
            int syLocal = ly & 15, skyY = extrudeSky ? 0 : syLocal;
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int lz = lz0; lz <= lz1; lz++) {
                int szLocal = lz & 15;
                int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                for (int lx = lx0; lx <= lx1; lx++) {
                    int sxLocal = lx & 15;
                    int sky = skyDl != null ? (skyDl.get(sxLocal, skyY, szLocal) & 0xF) : uniformSky;
                    int blk = blkDl != null ? (blkDl.get(sxLocal, syLocal, szLocal) & 0xF) : 0;
                    outHalo[rowBase + lx + 1] = (byte) ((sky << 4) | blk);
                }
            }
        }
    }

    static void fillUnloadedHorizontalLightHalo(
            byte[] packedLightHalo, int loadedColumnsMask, boolean fillDiagonals, boolean hasSkyLight) {
        int requiredMask = fillDiagonals ? ALL_HORIZONTAL_COLUMNS_MASK : CARDINAL_HORIZONTAL_COLUMNS_MASK;
        if ((loadedColumnsMask & requiredMask) == requiredMask) {
            return;
        }
        int centerMaxSky = hasSkyLight ? findCenterMaxSkyWithTopHalo(packedLightHalo) : 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if ((dx == 0 && dz == 0) || (!fillDiagonals && dx != 0 && dz != 0)) {
                    continue;
                }
                int colBit = 1 << ((dz + 1) * 3 + (dx + 1));
                if ((loadedColumnsMask & colBit) == 0) {
                    fillUnloadedColumnLightHalo(packedLightHalo, dx, dz, hasSkyLight, centerMaxSky);
                }
            }
        }
    }

    private static int findCenterMaxSkyWithTopHalo(byte[] halo) {
        int maxSky = 0;
        for (int ly = 16; ly >= 0; ly--) {
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int lz = 0; lz < 16; lz++) {
                int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM + 1;
                for (int lx = 0; lx < 16; lx++) {
                    int sky = (halo[rowBase + lx] >>> 4) & 0xF;
                    if (sky > maxSky) {
                        maxSky = sky;
                        if (maxSky == 15) {
                            return 15;
                        }
                    }
                }
            }
        }
        return maxSky;
    }

    private static void fillUnloadedColumnLightHalo(
            byte[] halo, int dx, int dz, boolean hasSkyLight, int centerMaxSky) {
        int lx0 = dx < 0 ? -1 : (dx > 0 ? 16 : 0);
        int lx1 = dx < 0 ? -1 : (dx > 0 ? 16 : 15);
        int lz0 = dz < 0 ? -1 : (dz > 0 ? 16 : 0);
        int lz1 = dz < 0 ? -1 : (dz > 0 ? 16 : 15);
        boolean fallbackSkyAllowed = hasSkyLight && centerMaxSky > 0;
        for (int lz = lz0; lz <= lz1; lz++) {
            int inZ = Math.clamp(lz, 0, 15);
            int dstZOff = (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
            int srcZOff = (inZ + 1) * VoxelSectionSnapshot.HALO_DIM;
            for (int lx = lx0; lx <= lx1; lx++) {
                int inX = Math.clamp(lx, 0, 15);
                int dstColOff = dstZOff + (lx + 1);
                int srcColOff = srcZOff + (inX + 1);
                int carrySky = 0;
                for (int ly = 16; ly >= -1; ly--) {
                    int inY = Math.clamp(ly, 0, 15);
                    int pCur = halo[(inY + 1) * VoxelSectionSnapshot.HALO_SLICE + srcColOff] & 0xFF;
                    int pUp = halo[(inY + 2) * VoxelSectionSnapshot.HALO_SLICE + srcColOff] & 0xFF;
                    int curSky = Math.max(pCur >>> 4, pUp >>> 4);
                    int curBlk = Math.max(pCur & 0xF, pUp & 0xF);
                    if (curSky > 0) {
                        carrySky = curSky;
                    }
                    int sky = 0;
                    if (hasSkyLight) {
                        if (curSky > 0) {
                            sky = curSky;
                        } else if (fallbackSkyAllowed) {
                            sky = carrySky > 0 ? carrySky : centerMaxSky;
                        }
                    }
                    halo[(ly + 1) * VoxelSectionSnapshot.HALO_SLICE + dstColOff] = (byte) ((sky << 4) | curBlk);
                }
            }
        }
    }

    private static byte[] packFromDataLayers(DataLayer[] skyLayers, DataLayer[] blockLayers) {
        byte[] out = acquirePooledLightHalo();
        for (int ly = -1; ly <= 16; ly++) {
            int dy = Math.floorDiv(ly, 16), syLocal = ly & 15;
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int lz = -1; lz <= 16; lz++) {
                int dz = Math.floorDiv(lz, 16), szLocal = lz & 15;
                int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                for (int lx = -1; lx <= 16; lx++) {
                    int nIdx = neighborIndex(Math.floorDiv(lx, 16), dy, dz);
                    DataLayer sl = skyLayers[nIdx], bl = blockLayers[nIdx];
                    int sky = sl != null ? (sl.get(lx & 15, syLocal, szLocal) & 0xF) : 0;
                    int blk = bl != null ? (bl.get(lx & 15, syLocal, szLocal) & 0xF) : 0;
                    out[rowBase + lx + 1] = (byte) ((sky << 4) | blk);
                }
            }
        }
        return out;
    }

    /** Returns the pre-packed {@code 18×18×18} halo sky/block light grid ({@code 0 B} allocation). */
    public byte[] packLightGrid() {
        return packedLightHalo;
    }

    /** Returns a 6-bit mask of resident cardinal neighbors indexed by {@code QuadDirection.dir()}. */
    @Override
    public int residentCardinalMask() {
        return residentCardinalMask;
    }

    @Override
    public int neighborOctantFullOpaque8(int dir) {
        return (dir >= 0 && dir < 6) ? neighborOctantMasks[dir] : -1;
    }

    public void setNeighborOctantMask(int dir, int mask) {
        if (dir >= 0 && dir < 6) {
            neighborOctantMasks[dir] = mask < 0 ? -1 : (mask & 0xFF);
        }
    }

    public byte computedOctantFullOpaque8() {
        return computedOctantFullOpaque8;
    }

    public int octantFullOpaque8OrUncomputed() {
        return hasComputedOctantFullOpaque8 ? (computedOctantFullOpaque8 & 0xFF) : -1;
    }

    public void setComputedOctantFullOpaque8(byte octantMask8) {
        this.computedOctantFullOpaque8 = octantMask8;
        this.hasComputedOctantFullOpaque8 = true;
    }

    /** Attaches COW copies of contiguous sections {@code sy - 1} / {@code sy - 2} for bottom-up water optics. */
    public void attachBelowOpticalContainers(
            PalettedContainer<BlockState> below1,
            PalettedContainer<BlockState> below2) {
        this.below1FluidStates = below1;
        this.below2FluidStates = below2;
    }

    /** Returns a zero-copy {@link VoxelSectionView} for {@code sy - depthOffset} ({@code 1} or {@code 2}), or {@code null}. */
    VoxelSectionView belowOpticalSectionView(int depthOffset) {
        PalettedContainer<BlockState> container = depthOffset == 1 ? below1FluidStates
                : (depthOffset == 2 ? below2FluidStates : null);
        if (container == null) {
            return null;
        }
        return new ContainerOpticalView(container);
    }

    private static final class ContainerOpticalView implements VoxelSectionView {
        private final PalettedContainer<BlockState> states;

        ContainerOpticalView(PalettedContainer<BlockState> states) {
            this.states = states;
        }

        @Override
        public int blockStateId(int lx, int ly, int lz) {
            if ((lx | ly | lz) < 0 || lx >= 16 || ly >= 16 || lz >= 16) {
                return 0;
            }
            return STATE_ID_CACHE.get().resolve(states.get(lx, ly, lz));
        }

        @Override public int packedLight(int lx, int ly, int lz) { return 0; }
        @Override public int residentCardinalMask() { return 0; }
        @Override public boolean hasAuthoritativeSkyLight() { return false; }
        @Override public int maxSkyLightWithTopHalo() { return 0; }
    }

    @Override
    public boolean hasAuthoritativeSkyLight() {
        return dimensionHasSkyLight;
    }

    private static final class StateIdCache {
        private static final int MASK = 63;
        private final BlockState[] keys = new BlockState[64];
        private final int[] ids = new int[64];
        private BlockState lastState = AIR_STATE;
        private int lastId;

        int resolve(BlockState st) {
            if (st == null || st == AIR_STATE) {
                return 0;
            }
            if (st == lastState) {
                return lastId;
            }
            int slot = System.identityHashCode(st) & MASK;
            if (keys[slot] == st) {
                int id = ids[slot];
                lastState = st;
                lastId = id;
                return id;
            }
            int id = Block.BLOCK_STATE_REGISTRY.getId(st);
            keys[slot] = st;
            ids[slot] = id;
            lastState = st;
            lastId = id;
            return id;
        }
    }

    private static final ThreadLocal<StateIdCache> STATE_ID_CACHE =
            ThreadLocal.withInitial(StateIdCache::new);

    @Override
    public int blockStateId(int lx, int ly, int lz) {
        return STATE_ID_CACHE.get().resolve(blockStateLocal(lx, ly, lz));
    }

    @Override
    public void copyCoreAndCardinalBlockStateIds(int[] outHalo5832) {
        StateIdCache cache = STATE_ID_CACHE.get();
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        PalettedSectionFastReader.RawCenterSnapshot raw = this.centerRawSnapshot;
        if (raw != null) {
            raw.unpackIntoHalo5832(outHalo5832, cache::resolve);
        } else {
        BlockState[] flat = this.centerFlatStates;
        if (flat != null) {
            for (int y = 0; y < 16; y++) {
                int dstY = (y + 1) * dY;
                int srcY = y << 8;
                for (int z = 0; z < 16; z++) {
                    int row = dstY + (z + 1) * dZ + 1;
                    int srcRow = srcY | (z << 4);
                    for (int x = 0; x < 16; x++) {
                        outHalo5832[row + x] = cache.resolve(flat[srcRow | x]);
                    }
                }
            }
        } else if (this.uniformCenterState != null) {
            int firstId = cache.resolve(this.uniformCenterState);
            for (int y = 0; y < 16; y++) {
                int dstY = (y + 1) * dY;
                for (int z = 0; z < 16; z++) {
                    int row = dstY + (z + 1) * dZ + 1;
                    Arrays.fill(outHalo5832, row, row + 16, firstId);
                }
            }
        } else if (this.centerStates != null) {
            PalettedContainer<BlockState> center = this.centerStates;
            BlockState first = center.get(0, 0, 0);
            if (!center.maybeHas(s -> s != first)) {
                int firstId = cache.resolve(first);
                for (int y = 0; y < 16; y++) {
                    int dstY = (y + 1) * dY;
                    for (int z = 0; z < 16; z++) {
                        int row = dstY + (z + 1) * dZ + 1;
                        Arrays.fill(outHalo5832, row, row + 16, firstId);
                    }
                }
            } else {
                for (int y = 0; y < 16; y++) {
                    int dstY = (y + 1) * dY;
                    for (int z = 0; z < 16; z++) {
                        int row = dstY + (z + 1) * dZ + 1;
                        for (int x = 0; x < 16; x++) {
                            outHalo5832[row + x] = cache.resolve(center.get(x, y, z));
                        }
                    }
                }
            }
        } else {
            for (int y = 0; y < 16; y++) {
                int dstY = (y + 1) * dY;
                for (int z = 0; z < 16; z++) {
                    int row = dstY + (z + 1) * dZ + 1;
                    Arrays.fill(outHalo5832, row, row + 16, 0);
                }
            }
        }
        }
        copyCardinalBordersToHalo(this.borderStates, cache, outHalo5832);
    }

    private static void copyCardinalBordersToHalo(
            BlockState[] border, StateIdCache cache, int[] outHalo5832) {
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        if (border == null) {
            clearCardinalBorders(outHalo5832);
            return;
        }
        for (int y = 0; y < 16; y++) {
            int dstY = (y + 1) * dY;
            int yRow = y << 4;
            for (int z = 0; z < 16; z++) {
                int row = dstY + (z + 1) * dZ;
                outHalo5832[row] = cache.resolve(border[yRow + z]);
                outHalo5832[row + 17] = cache.resolve(border[256 + yRow + z]);
            }
            for (int x = 0; x < 16; x++) {
                outHalo5832[dstY + 1 + x] = cache.resolve(border[1024 + yRow + x]);
                outHalo5832[dstY + 17 * dZ + 1 + x] = cache.resolve(border[1280 + yRow + x]);
            }
        }
        for (int z = 0; z < 16; z++) {
            int zRow = z << 4;
            int dstRow = (z + 1) * dZ + 1;
            for (int x = 0; x < 16; x++) {
                outHalo5832[dstRow + x] = cache.resolve(border[512 + zRow + x]);
                outHalo5832[17 * dY + dstRow + x] = cache.resolve(border[768 + zRow + x]);
            }
        }
    }

    private static void clearCardinalBorders(int[] outHalo5832) {
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        for (int y = 0; y < 16; y++) {
            int dstY = (y + 1) * dY;
            for (int z = 0; z < 16; z++) {
                int row = dstY + (z + 1) * dZ;
                outHalo5832[row] = 0;
                outHalo5832[row + 17] = 0;
            }
            Arrays.fill(outHalo5832, dstY + 1, dstY + 17, 0);
            Arrays.fill(outHalo5832, dstY + 17 * dZ + 1, dstY + 17 * dZ + 17, 0);
        }
        for (int z = 0; z < 16; z++) {
            int dstRow = (z + 1) * dZ + 1;
            Arrays.fill(outHalo5832, dstRow, dstRow + 16, 0);
            Arrays.fill(outHalo5832, 17 * dY + dstRow, 17 * dY + dstRow + 16, 0);
        }
    }

    @Override
    public int packedLight(int lx, int ly, int lz) {
        return samplePackedLightLocal(lx, ly, lz);
    }

    @Override
    public int maxSkyLightWithTopHalo() {
        int maxSky = 0;
        byte[] halo = this.packedLightHalo;
        for (int ly = 0; ly <= 16; ly++) {
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int lz = 0; lz < 16; lz++) {
                int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM + 1;
                for (int lx = 0; lx < 16; lx++) {
                    int sky = (halo[rowBase + lx] >>> 4) & 0xF;
                    if (sky > maxSky) {
                        maxSky = sky;
                        if (maxSky == 15) {
                            return 15;
                        }
                    }
                }
            }
        }
        return maxSky;
    }

    /**
     * Resolves a section's immutable sky-light {@link DataLayer} matching Minecraft 26.3's
     * {@code SkyLightSectionStorage.getLightValue} rules:
     * <ul>
     *   <li>Returns {@code null} (sky light {@code 0}) in dimensions without sky light (Nether/End).</li>
     *   <li>Returns {@code dl.copy()} when a {@link DataLayer} exists directly at {@code sectionY}.</li>
     *   <li>When {@code dl == null}, walks upward to {@code maxSectionY + 1}: if a non-null layer
     *       exists above, extrudes its {@code y == 0} bottom slice vertically; if no non-null layer
     *       exists above (open sky), returns the shared immutable {@code DataLayer(15)}.</li>
     * </ul>
     */
    static DataLayer resolveSkyLayer(
            boolean hasSkyLight, IntFunction<DataLayer> layerLookup, int sectionY, int maxSectionY) {
        if (!hasSkyLight || layerLookup == null) return null;
        DataLayer direct = layerLookup.apply(sectionY);
        if (direct != null) {
            if (direct.isDefinitelyFilledWith(15)) return FULL_SKY_LIGHT;
            if (direct.isDefinitelyFilledWith(0)) return null;
            return direct.copy();
        }
        for (int upY = sectionY + 1, top = Math.max(sectionY, maxSectionY + 1); upY <= top; upY++) {
            DataLayer above = layerLookup.apply(upY);
            if (above != null) return extrudeBottomSlice(above);
        }
        return FULL_SKY_LIGHT;
    }

    private static DataLayer extrudeBottomSlice(DataLayer above) {
        if (above.isDefinitelyFilledWith(15)) return FULL_SKY_LIGHT;
        if (above.isDefinitelyFilledWith(0)) return null;
        DataLayer extruded = new DataLayer(0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int v = above.get(x, 0, z) & 0xF;
                if (v != 0) for (int y = 0; y < 16; y++) extruded.set(x, y, z, v);
            }
        }
        return extruded;
    }

    public static CowSectionSnapshot fromContainers(
            int sx, int sy, int sz, int minY, int height, long worldEpoch, long generation, boolean centerOnlyAir,
            PalettedContainer<BlockState>[] states, PalettedContainerRO<Holder<Biome>>[] biomes,
            DataLayer[] skyLight, DataLayer[] blockLight) {
        return fromContainers(sx, sy, sz, minY, height, worldEpoch, generation, centerOnlyAir,
                DEFAULT_BIOME_BLEND_RADIUS, states, biomes, skyLight, blockLight);
    }

    public static CowSectionSnapshot fromContainers(
            int sx, int sy, int sz, int minY, int height, long worldEpoch, long generation, boolean centerOnlyAir,
            int biomeBlendRadius, PalettedContainer<BlockState>[] states, PalettedContainerRO<Holder<Biome>>[] biomes,
            DataLayer[] skyLight, DataLayer[] blockLight) {
        return new CowSectionSnapshot(sx, sy, sz, minY, height, worldEpoch, generation, centerOnlyAir,
                biomeBlendRadius, CardinalLighting.DEFAULT, states, biomes, skyLight, blockLight);
    }

    public static int neighborIndex(int dx, int dy, int dz) { return (dy + 1) * 9 + (dz + 1) * 3 + (dx + 1); }
    public SectionPos sectionPos() { return SectionPos.of(sectionX, sectionY, sectionZ); }
    public int sectionX() { return sectionX; }
    public int sectionY() { return sectionY; }
    public int sectionZ() { return sectionZ; }
    public long worldEpoch() { return worldEpoch; }
    public long generation() { return generation; }
    public boolean centerOnlyAir() { return centerOnlyAir; }

    /** Fast local-coordinate {@code [-1..16]^3} block-state lookup (zero {@link BlockPos} allocation). */
    public BlockState blockStateLocal(int lx, int ly, int lz) {
        if ((lx | ly | lz) >= 0 && lx < 16 && ly < 16 && lz < 16) {
            PalettedSectionFastReader.RawCenterSnapshot raw = this.centerRawSnapshot;
            if (raw != null) {
                return raw.getAt(lx, ly, lz);
            }
            BlockState[] flat = this.centerFlatStates;
            if (flat != null) {
                BlockState st = flat[(ly << 8) | (lz << 4) | lx];
                return st != null ? st : AIR_STATE;
            }
            if (this.uniformCenterState != null) {
                return this.uniformCenterState;
            }
            return centerStates != null ? centerStates.get(lx, ly, lz) : AIR_STATE;
        }
        if (borderStates != null && lx >= -1 && lx <= 16 && ly >= -1 && ly <= 16 && lz >= -1 && lz <= 16) {
            BlockState st = borderStates[borderIndex(lx, ly, lz)];
            return st != null ? st : AIR_STATE;
        }
        return AIR_STATE;
    }

    /** Fast local-coordinate {@code [-1..16]^3} packed {@code (sky << 4) | block} light lookup. */
    public int samplePackedLightLocal(int lx, int ly, int lz) {
        if (lx < -1 || lx > 16 || ly < -1 || ly > 16 || lz < -1 || lz > 16) {
            return 0;
        }
        return packedLightHalo[VoxelSectionSnapshot.index(lx, ly, lz)] & 0xFF;
    }

    /** Materializes the pure-Java {@code 18×18×18} {@link VoxelSectionSnapshot} on a background worker thread. */
    public VoxelSectionSnapshot toCoreSnapshot() {
        int[] stateIds = new int[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomeIds = new int[VoxelSectionSnapshot.HALO_VOLUME];
        fillCoreArrays(stateIds, biomeIds, false);
        return new VoxelSectionSnapshot(sectionX, sectionY, sectionZ, worldEpoch, generation, centerOnlyAir,
                residentCardinalMask, dimensionHasSkyLight, stateIds, packedLightHalo.clone(), biomeIds);
    }

    /**
     * Populates a reusable {@link SectionVisualIR} directly from this COW snapshot for unified
     * {@code LOD 1} extraction across online and offline bakers (Track {@code L-2} {@code FR-1}).
     */
    public void populateSectionVisualIR(
            SectionVisualIR out,
            long sectionKey,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        Objects.requireNonNull(out, "out");
        out.copyFromVoxelSectionView(sectionKey, this, grassTintArgb, foliageTintArgb, waterTintArgb);
        out.setCenterOnlyAir(centerOnlyAir);
        int octHint = octantFullOpaque8OrUncomputed();
        if (octHint >= 0) {
            out.setOctantFullOpaque8Hint(octHint);
        }
        if (biomeGrid != null && biomeDimXz > 1) {
            int[] grid = out.waterTintGrid8x8Array();
            boolean varied = false;
            int wy = minBlockY + 8;
            for (int mz = 0; mz < SectionVisualIR.WATER_TINT_GRID_DIM; mz++) {
                int wz = minBlockZ + (mz << 1) + 1;
                for (int mx = 0; mx < SectionVisualIR.WATER_TINT_GRID_DIM; mx++) {
                    int wx = minBlockX + (mx << 1) + 1;
                    int cellWaterTint = 0xFF000000
                            | (getBlockTint(wx, wy, wz, BiomeColors.WATER_COLOR_RESOLVER) & 0xFFFFFF);
                    grid[(mz << 3) | mx] = cellWaterTint;
                    if (cellWaterTint != waterTintArgb) {
                        varied = true;
                    }
                }
            }
            out.setHasPerCellWaterTintGrid(varied);
        }
    }

    private void fillCoreArrays(int[] stateIds, int[] biomeIds, boolean cardinalOnly) {
        Holder<Biome> cachedBiomeHolder = null;
        int cachedBiomeId = 0;
        for (int ly = -1; ly <= 16; ly++) {
            int dy = ly < 0 ? -1 : (ly >= 16 ? 1 : 0);
            for (int lz = -1; lz <= 16; lz++) {
                int dz = lz < 0 ? -1 : (lz >= 16 ? 1 : 0);
                if (cardinalOnly && dy != 0 && dz != 0) continue;
                int rowBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                int lxMin = (cardinalOnly && (dy != 0 || dz != 0)) ? 0 : -1;
                int lxMax = (cardinalOnly && (dy != 0 || dz != 0)) ? 15 : 16;
                for (int lx = lxMin; lx <= lxMax; lx++) {
                    int dstIdx = rowBase + (lx + 1);
                    BlockState st = blockStateLocal(lx, ly, lz);
                    stateIds[dstIdx] = (st != null && st != AIR_STATE) ? Block.BLOCK_STATE_REGISTRY.getId(st) : 0;
                    if (biomeIds != null) {
                        Holder<Biome> holder = sampleBiomeLocal(lx, ly, lz);
                        if (holder != null) {
                            if (holder != cachedBiomeHolder) {
                                cachedBiomeHolder = holder;
                                cachedBiomeId = computeBiomeStableId(holder);
                            }
                            biomeIds[dstIdx] = cachedBiomeId;
                        }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // BlockAndTintGetter implementation (100% lock-free, zero world-chunk refs)
    // -------------------------------------------------------------------------

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return blockStateLocal(pos.getX() - minBlockX, pos.getY() - minBlockY, pos.getZ() - minBlockZ);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    @Override
    public LevelLightEngine getLightEngine() {
        return LevelLightEngine.EMPTY;
    }

    @Override
    public int getBrightness(LightLayer layer, BlockPos pos) {
        int packed = samplePackedLightLocal(pos.getX() - minBlockX, pos.getY() - minBlockY, pos.getZ() - minBlockZ);
        return layer == LightLayer.SKY ? (packed >>> 4) : (packed & 0xF);
    }

    @Override
    public int getRawBrightness(BlockPos pos, int skyDarken) {
        int packed = samplePackedLightLocal(pos.getX() - minBlockX, pos.getY() - minBlockY, pos.getZ() - minBlockZ);
        return Math.max(packed & 0xF, (packed >>> 4) - skyDarken);
    }

    @Override
    public boolean canSeeSky(BlockPos pos) {
        return getBrightness(LightLayer.SKY, pos) >= 15;
    }

    @Override
    public CardinalLighting cardinalLighting() {
        return cardinalLighting;
    }

    @Override
    public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
        if (pos == null) {
            return 0xFFFFFF;
        }
        return getBlockTint(pos.getX(), pos.getY(), pos.getZ(), colorResolver);
    }

    /** Zero-allocation block tint sampler supporting {@code 5×5} biome blending on worker threads. */
    public int getBlockTint(int wx, int wy, int wz, ColorResolver colorResolver) {
        if (colorResolver == null) {
            return 0xFFFFFF;
        }
        int r = biomeBlendRadius;
        if (r == 0) {
            return sampleSingleBlockTint(wx, wy, wz, colorResolver);
        }
        if (colorResolver == BiomeColors.FOLIAGE_COLOR_RESOLVER
                || colorResolver == BiomeColors.WATER_COLOR_RESOLVER) {
            int ly = wy - minBlockY;
            Holder<Biome> h00 = sampleBiomeLocal(wx - r - minBlockX, ly, wz - r - minBlockZ);
            Holder<Biome> h10 = sampleBiomeLocal(wx + r - minBlockX, ly, wz - r - minBlockZ);
            Holder<Biome> h01 = sampleBiomeLocal(wx - r - minBlockX, ly, wz + r - minBlockZ);
            Holder<Biome> h11 = sampleBiomeLocal(wx + r - minBlockX, ly, wz + r - minBlockZ);
            if (h00 == h10 && h00 == h01 && h00 == h11) {
                return (h00 != null && h00.isBound())
                        ? colorResolver.getColor(h00.value(), wx, wz)
                        : 0xFFFFFF;
            }
        }
        int sumR = 0;
        int sumG = 0;
        int sumB = 0;
        int samples = (2 * r + 1) * (2 * r + 1);
        for (int oz = -r; oz <= r; oz++) {
            for (int ox = -r; ox <= r; ox++) {
                int c = sampleSingleBlockTint(wx + ox, wy, wz + oz, colorResolver);
                sumR += (c >>> 16) & 0xFF;
                sumG += (c >>> 8) & 0xFF;
                sumB += c & 0xFF;
            }
        }
        return ((sumR / samples) << 16) | ((sumG / samples) << 8) | (sumB / samples);
    }

    @Override
    public int getHeight() {
        return height;
    }

    @Override
    public int getMinY() {
        return minY;
    }

    private Holder<Biome> sampleBiomeLocal(int lx, int ly, int lz) {
        if (biomeGrid == null || biomeDimXz <= 0) return null;
        if (biomeDimXz == 1) return biomeGrid[0];
        int qx = Math.clamp((lx >> 2) + biomeOffXz, 0, biomeDimXz - 1);
        int qy = Math.clamp((ly >> 2) + 1, 0, 5);
        int qz = Math.clamp((lz >> 2) + biomeOffXz, 0, biomeDimXz - 1);
        Holder<Biome> h = biomeGrid[(qy * biomeDimXz + qz) * biomeDimXz + qx];
        if (h == null) {
            h = biomeGrid[(1 * biomeDimXz + biomeOffXz) * biomeDimXz + biomeOffXz];
        }
        return h;
    }

    private int sampleSingleBlockTint(int wx, int wy, int wz, ColorResolver colorResolver) {
        Holder<Biome> holder = sampleBiomeLocal(wx - minBlockX, wy - minBlockY, wz - minBlockZ);
        return (holder != null && holder.isBound())
                ? colorResolver.getColor(holder.value(), wx, wz)
                : 0xFFFFFF;
    }

    private static int computeBiomeStableId(Holder<Biome> holder) {
        var keyOpt = holder.unwrapKey();
        return keyOpt.isPresent() ? keyOpt.get().identifier().hashCode() : System.identityHashCode(holder);
    }

    private static int resolveClientBiomeBlendRadius() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                return Math.clamp(mc.options.biomeBlendRadius().get(), 0, 7);
            }
        } catch (Throwable _) {
            // Fall back to default biome blend radius outside live Minecraft client
        }
        return DEFAULT_BIOME_BLEND_RADIUS;
    }
}
