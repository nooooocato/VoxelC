package dev.voxelc.adapter.world;

import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import java.util.Objects;
import java.util.function.IntFunction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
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
public final class CowSectionSnapshot implements BlockAndTintGetter {

    private static final BlockState AIR_STATE = Blocks.AIR.defaultBlockState();
    private static final DataLayer FULL_SKY_LIGHT = new DataLayer(15);
    private static final int[] EMPTY_BIOME_IDS = new int[VoxelSectionSnapshot.HALO_VOLUME];
    private static final int NEIGHBOR_COUNT = 27; // 3x3x3
    private static final int DEFAULT_BIOME_BLEND_RADIUS = 2;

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

    private final PalettedContainer<BlockState>[] blockStates;
    private final PalettedContainerRO<Holder<Biome>>[] biomes;
    private final byte[] packedLightHalo;

    CowSectionSnapshot(
            int sectionX, int sectionY, int sectionZ, int minY, int height,
            long worldEpoch, long generation, boolean centerOnlyAir, int biomeBlendRadius,
            CardinalLighting cardinalLighting,
            PalettedContainer<BlockState>[] blockStates, PalettedContainerRO<Holder<Biome>>[] biomes,
            DataLayer[] skyLight, DataLayer[] blockLight) {
        this(sectionX, sectionY, sectionZ, minY, height, worldEpoch, generation, centerOnlyAir,
                biomeBlendRadius, 0x3F, false, cardinalLighting, blockStates, biomes,
                packFromDataLayers(Objects.requireNonNull(skyLight, "skyLight"),
                        Objects.requireNonNull(blockLight, "blockLight")));
    }

    CowSectionSnapshot(
            int sectionX, int sectionY, int sectionZ, int minY, int height,
            long worldEpoch, long generation, boolean centerOnlyAir, int biomeBlendRadius,
            int residentCardinalMask, boolean dimensionHasSkyLight, CardinalLighting cardinalLighting,
            PalettedContainer<BlockState>[] blockStates, PalettedContainerRO<Holder<Biome>>[] biomes,
            byte[] packedLightHalo) {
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
        this.blockStates = Objects.requireNonNull(blockStates, "blockStates");
        this.biomes = Objects.requireNonNull(biomes, "biomes");
        this.packedLightHalo = Objects.requireNonNull(packedLightHalo, "packedLightHalo");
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

        boolean macroFastPath = targetLod > 0;
        PalettedContainer<BlockState>[] states = new PalettedContainer[NEIGHBOR_COUNT];
        PalettedContainerRO<Holder<Biome>>[] biomeContainers = new PalettedContainerRO[NEIGHBOR_COUNT];
        byte[] packedLightHalo = new byte[VoxelSectionSnapshot.HALO_VOLUME];

        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener skyListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.SKY) : null;
        LayerLightEventListener blockListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.BLOCK) : null;
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        int blendRadius = resolveClientBiomeBlendRadius();

        boolean centerOnlyAir = true;
        // Bits 0..5 match QuadDirection.dir() (0=+X, 1=-X, 2=+Y, 3=-Y, 4=+Z, 5=-Z).
        int residentMask = (1 << 2) | (1 << 3);
        for (int dx = -1; dx <= 1; dx++) {
            int ncx = sx + dx;
            for (int dz = -1; dz <= 1; dz++) {
                if (macroFastPath && dx != 0 && dz != 0) {
                    continue; // Macro LOD >= 1 never accesses diagonal XZ edge/corner columns.
                }
                int ncz = sz + dz;
                LevelChunk chunk = (dx == 0 && dz == 0)
                        ? centerChunk
                        : level.getChunkSource().getChunk(ncx, ncz, ChunkStatus.FULL, false);
                if (chunk != null) {
                    if (dx == 1 && dz == 0) {
                        residentMask |= (1 << 0);
                    } else if (dx == -1 && dz == 0) {
                        residentMask |= (1 << 1);
                    } else if (dx == 0 && dz == 1) {
                        residentMask |= (1 << 4);
                    } else if (dx == 0 && dz == -1) {
                        residentMask |= (1 << 5);
                    }
                }
                LevelChunkSection[] chunkSections = chunk != null ? chunk.getSections() : null;
                for (int dy = -1; dy <= 1; dy++) {
                    if (macroFastPath && (Math.abs(dx) + Math.abs(dy) + Math.abs(dz)) > 1) {
                        continue; // Macro LOD >= 1 only reads center + 6 cardinal face neighbors.
                    }
                    int nsy = sy + dy;
                    int idx = neighborIndex(dx, dy, dz);
                    if (chunkSections != null && nsy >= minSectionY && nsy <= maxSectionY) {
                        int secIdx = level.getSectionIndexFromSectionY(nsy);
                        if (secIdx >= 0 && secIdx < chunkSections.length) {
                            LevelChunkSection sec = chunkSections[secIdx];
                            if (sec != null) {
                                boolean onlyAir = sec.hasOnlyAir();
                                if (dx == 0 && dy == 0 && dz == 0) {
                                    centerOnlyAir = onlyAir;
                                }
                                if (!onlyAir) {
                                    states[idx] = sec.getStates().copy();
                                }
                                if (!macroFastPath || (dx == 0 && dy == 0 && dz == 0)) {
                                    PalettedContainerRO<Holder<Biome>> secBiomes = sec.getBiomes();
                                    if (secBiomes != null) {
                                        biomeContainers[idx] = secBiomes.copy();
                                    }
                                }
                            }
                        }
                    }
                    if (chunk != null) {
                        packNeighborLightIntoHalo(skyListener, blockListener, hasSkyLight,
                                ncx, nsy, ncz, maxSectionY, dx, dy, dz, packedLightHalo);
                    }
                }
            }
        }

        return new CowSectionSnapshot(
                sx, sy, sz, level.getMinY(), level.getHeight(), worldEpoch, generation, centerOnlyAir,
                blendRadius, residentMask, hasSkyLight, level.cardinalLighting(),
                states, biomeContainers, packedLightHalo);
    }

    /** Captures ONLY the {@code 18×18×18} sky/block light halo for {@code DIRTY_LIGHT} fast-path updates. */
    @SuppressWarnings("unchecked")
    public static CowSectionSnapshot captureLightOnly(
            ClientLevel level, int sx, int sy, int sz, long worldEpoch, long generation) {
        if (level == null) {
            return null;
        }
        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        LayerLightEventListener blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        int maxSectionY = level.getMaxSectionY();
        byte[] packedLightHalo = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (level.getChunkSource().getChunk(sx + dx, sz + dz, ChunkStatus.FULL, false) == null) {
                    continue;
                }
                for (int dy = -1; dy <= 1; dy++) {
                    packNeighborLightIntoHalo(skyListener, blockListener, hasSkyLight,
                            sx + dx, sy + dy, sz + dz, maxSectionY, dx, dy, dz, packedLightHalo);
                }
            }
        }
        return new CowSectionSnapshot(
                sx, sy, sz, level.getMinY(), level.getHeight(), worldEpoch, generation, false,
                0, 0x3F, hasSkyLight, level.cardinalLighting(),
                new PalettedContainer[NEIGHBOR_COUNT], new PalettedContainerRO[NEIGHBOR_COUNT],
                packedLightHalo);
    }

    private static void packNeighborLightIntoHalo(
            LayerLightEventListener skyListener, LayerLightEventListener blockListener,
            boolean hasSkyLight, int ncx, int nsy, int ncz, int maxSectionY,
            int dx, int dy, int dz, byte[] outHalo) {
        DataLayer skyDl = null;
        boolean extrudeSky = false;
        int uniformSky = 0;
        if (hasSkyLight && skyListener != null) {
            skyDl = skyListener.getDataLayerData(SectionPos.of(ncx, nsy, ncz));
            if (skyDl == null) {
                int searchTop = Math.max(nsy, maxSectionY + 1);
                for (int upY = nsy + 1; upY <= searchTop; upY++) {
                    DataLayer above = skyListener.getDataLayerData(SectionPos.of(ncx, upY, ncz));
                    if (above != null) { skyDl = above; extrudeSky = true; break; }
                }
                if (skyDl == null) uniformSky = 15;
            }
            if (skyDl != null) {
                if (skyDl.isDefinitelyFilledWith(15)) { uniformSky = 15; skyDl = null; }
                else if (skyDl.isDefinitelyFilledWith(0)) { uniformSky = 0; skyDl = null; }
            }
        }
        DataLayer blkDl = blockListener != null ? blockListener.getDataLayerData(SectionPos.of(ncx, nsy, ncz)) : null;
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
                    java.util.Arrays.fill(outHalo, rowBase + lx0 + 1, rowBase + lx1 + 2, val);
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

    private static byte[] packFromDataLayers(DataLayer[] skyLayers, DataLayer[] blockLayers) {
        byte[] out = new byte[VoxelSectionSnapshot.HALO_VOLUME];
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
    public int residentCardinalMask() {
        return residentCardinalMask;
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
            boolean hasSkyLight,
            IntFunction<DataLayer> layerLookup,
            int sectionY,
            int maxSectionY
    ) {
        if (!hasSkyLight || layerLookup == null) {
            return null;
        }
        DataLayer direct = layerLookup.apply(sectionY);
        if (direct != null) {
            if (direct.isDefinitelyFilledWith(15)) {
                return FULL_SKY_LIGHT;
            }
            if (direct.isDefinitelyFilledWith(0)) {
                return null;
            }
            return direct.copy();
        }
        int searchTop = Math.max(sectionY, maxSectionY + 1);
        for (int upY = sectionY + 1; upY <= searchTop; upY++) {
            DataLayer above = layerLookup.apply(upY);
            if (above != null) {
                return extrudeBottomSlice(above);
            }
        }
        return FULL_SKY_LIGHT;
    }

    private static DataLayer extrudeBottomSlice(DataLayer above) {
        if (above.isDefinitelyFilledWith(15)) {
            return FULL_SKY_LIGHT;
        }
        if (above.isDefinitelyFilledWith(0)) {
            return null;
        }
        DataLayer extruded = new DataLayer(0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int v = above.get(x, 0, z) & 0xF;
                if (v != 0) {
                    for (int y = 0; y < 16; y++) {
                        extruded.set(x, y, z, v);
                    }
                }
            }
        }
        return extruded;
    }

    /** Creates an isolated snapshot from already-copied {@code 3×3×3} containers (for unit tests). */
    public static CowSectionSnapshot fromContainers(
            int sx,
            int sy,
            int sz,
            int minY,
            int height,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
            PalettedContainer<BlockState>[] states,
            PalettedContainerRO<Holder<Biome>>[] biomes,
            DataLayer[] skyLight,
            DataLayer[] blockLight
    ) {
        return fromContainers(
                sx, sy, sz, minY, height, worldEpoch, generation, centerOnlyAir,
                DEFAULT_BIOME_BLEND_RADIUS, states, biomes, skyLight, blockLight);
    }

    /** Creates an isolated snapshot with explicit {@code biomeBlendRadius} (for unit tests). */
    public static CowSectionSnapshot fromContainers(
            int sx,
            int sy,
            int sz,
            int minY,
            int height,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
            int biomeBlendRadius,
            PalettedContainer<BlockState>[] states,
            PalettedContainerRO<Holder<Biome>>[] biomes,
            DataLayer[] skyLight,
            DataLayer[] blockLight
    ) {
        return new CowSectionSnapshot(
                sx, sy, sz, minY, height, worldEpoch, generation, centerOnlyAir,
                biomeBlendRadius, CardinalLighting.DEFAULT, states, biomes, skyLight, blockLight);
    }

    public static int neighborIndex(int dx, int dy, int dz) {
        return (dy + 1) * 9 + (dz + 1) * 3 + (dx + 1);
    }

    public SectionPos sectionPos() {
        return SectionPos.of(sectionX, sectionY, sectionZ);
    }

    public int sectionX() {
        return sectionX;
    }

    public int sectionY() {
        return sectionY;
    }

    public int sectionZ() {
        return sectionZ;
    }

    public long worldEpoch() {
        return worldEpoch;
    }

    public long generation() {
        return generation;
    }

    public boolean centerOnlyAir() {
        return centerOnlyAir;
    }

    /** Fast local-coordinate {@code [-16..31]^3} block-state lookup (zero {@link BlockPos} allocation). */
    public BlockState blockStateLocal(int lx, int ly, int lz) {
        int dx = Math.floorDiv(lx, 16);
        int dy = Math.floorDiv(ly, 16);
        int dz = Math.floorDiv(lz, 16);
        if (dx < -1 || dx > 1 || dy < -1 || dy > 1 || dz < -1 || dz > 1) {
            return AIR_STATE;
        }
        PalettedContainer<BlockState> container = blockStates[neighborIndex(dx, dy, dz)];
        if (container == null) {
            return AIR_STATE;
        }
        return container.get(lx & 15, ly & 15, lz & 15);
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

    private static final ThreadLocal<int[]> MACRO_STATE_SCRATCH =
            ThreadLocal.withInitial(() -> new int[VoxelSectionSnapshot.HALO_VOLUME]);

    /** Zero-array-allocation worker-side conversion for {@code LOD >= 1} macro downsampling. */
    public VoxelSectionSnapshot toCoreSnapshotForMacro() {
        int[] stateIds = MACRO_STATE_SCRATCH.get();
        fillCoreArrays(stateIds, null, true);
        return new VoxelSectionSnapshot(sectionX, sectionY, sectionZ, worldEpoch, generation, centerOnlyAir,
                residentCardinalMask, dimensionHasSkyLight, stateIds, packedLightHalo, EMPTY_BIOME_IDS);
    }

    private void fillCoreArrays(int[] stateIds, int[] biomeIds, boolean cardinalOnly) {
        Holder<Biome> cachedBiomeHolder = null;
        int cachedBiomeId = 0;
        for (int ly = -1; ly <= 16; ly++) {
            int dy = Math.floorDiv(ly, 16), syLocal = ly & 15;
            for (int lz = -1; lz <= 16; lz++) {
                int dz = Math.floorDiv(lz, 16);
                if (cardinalOnly && dy != 0 && dz != 0) {
                    continue;
                }
                int szLocal = lz & 15;
                int rowBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                int lxMin = (cardinalOnly && (dy != 0 || dz != 0)) ? 0 : -1;
                int lxMax = (cardinalOnly && (dy != 0 || dz != 0)) ? 15 : 16;
                for (int lx = lxMin; lx <= lxMax; lx++) {
                    int nIdx = neighborIndex(Math.floorDiv(lx, 16), dy, dz);
                    int sxLocal = lx & 15, dstIdx = rowBase + (lx + 1);
                    PalettedContainer<BlockState> container = blockStates[nIdx];
                    BlockState st = container != null ? container.get(sxLocal, syLocal, szLocal) : null;
                    stateIds[dstIdx] = st != null ? Block.BLOCK_STATE_REGISTRY.getId(st) : 0;
                    if (biomeIds != null) {
                        PalettedContainerRO<Holder<Biome>> bContainer = biomes[nIdx];
                        Holder<Biome> holder = bContainer != null
                                ? bContainer.get(sxLocal >> 2, syLocal >> 2, szLocal >> 2) : null;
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
        if (colorResolver == null) {
            return 0xFFFFFF;
        }
        int wx = pos.getX();
        int wy = pos.getY();
        int wz = pos.getZ();
        int r = biomeBlendRadius;
        if (r == 0) {
            return sampleSingleBlockTint(wx, wy, wz, colorResolver);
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

    private int sampleSingleBlockTint(int wx, int wy, int wz, ColorResolver colorResolver) {
        int lx = Math.clamp(wx - minBlockX, -16, 31);
        int ly = Math.clamp(wy - minBlockY, -16, 31);
        int lz = Math.clamp(wz - minBlockZ, -16, 31);
        int dx = Math.floorDiv(lx, 16);
        int dy = Math.floorDiv(ly, 16);
        int dz = Math.floorDiv(lz, 16);
        PalettedContainerRO<Holder<Biome>> bContainer = biomes[neighborIndex(dx, dy, dz)];
        if (bContainer == null) {
            bContainer = biomes[neighborIndex(0, 0, 0)];
        }
        if (bContainer == null) {
            return 0xFFFFFF;
        }
        Holder<Biome> holder = bContainer.get((lx & 15) >> 2, (ly & 15) >> 2, (lz & 15) >> 2);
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
        }
        return DEFAULT_BIOME_BLEND_RADIUS;
    }
}
