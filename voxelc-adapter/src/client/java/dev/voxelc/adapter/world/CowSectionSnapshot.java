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
    private final DataLayer[] skyLight;
    private final DataLayer[] blockLight;

    CowSectionSnapshot(
            int sectionX,
            int sectionY,
            int sectionZ,
            int minY,
            int height,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
            int biomeBlendRadius,
            CardinalLighting cardinalLighting,
            PalettedContainer<BlockState>[] blockStates,
            PalettedContainerRO<Holder<Biome>>[] biomes,
            DataLayer[] skyLight,
            DataLayer[] blockLight
    ) {
        this(sectionX, sectionY, sectionZ, minY, height, worldEpoch, generation, centerOnlyAir,
                biomeBlendRadius, 0x3F, false, cardinalLighting, blockStates, biomes, skyLight, blockLight);
    }

    CowSectionSnapshot(
            int sectionX,
            int sectionY,
            int sectionZ,
            int minY,
            int height,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
            int biomeBlendRadius,
            int residentCardinalMask,
            boolean dimensionHasSkyLight,
            CardinalLighting cardinalLighting,
            PalettedContainer<BlockState>[] blockStates,
            PalettedContainerRO<Holder<Biome>>[] biomes,
            DataLayer[] skyLight,
            DataLayer[] blockLight
    ) {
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
        this.skyLight = Objects.requireNonNull(skyLight, "skyLight");
        this.blockLight = Objects.requireNonNull(blockLight, "blockLight");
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
        DataLayer[] skyLayers = new DataLayer[NEIGHBOR_COUNT];
        DataLayer[] blockLayers = new DataLayer[NEIGHBOR_COUNT];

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
                    // Only copy light layers when neighbor chunk is actually loaded (prevents unloaded border sky=15 leak!).
                    if (chunk != null && skyListener != null) {
                        skyLayers[idx] = resolveSkyLayer(
                                hasSkyLight,
                                queryY -> skyListener.getDataLayerData(SectionPos.of(ncx, queryY, ncz)),
                                nsy,
                                maxSectionY);
                    }
                    if (chunk != null && blockListener != null) {
                        DataLayer dl = blockListener.getDataLayerData(SectionPos.of(ncx, nsy, ncz));
                        if (dl != null) {
                            blockLayers[idx] = dl.copy();
                        }
                    }
                }
            }
        }

        return new CowSectionSnapshot(
                sx, sy, sz,
                level.getMinY(), level.getHeight(),
                worldEpoch, generation, centerOnlyAir,
                blendRadius,
                residentMask,
                hasSkyLight,
                level.cardinalLighting(),
                states, biomeContainers, skyLayers, blockLayers);
    }

    /**
     * Captures ONLY the {@code 3×3×3} sky/block {@link DataLayer}s for {@code DIRTY_LIGHT} fast-path
     * updates (zero {@code PalettedContainer<BlockState>} or biome copies).
     */
    @SuppressWarnings("unchecked")
    public static CowSectionSnapshot captureLightOnly(
            ClientLevel level,
            int sx,
            int sy,
            int sz,
            long worldEpoch,
            long generation
    ) {
        if (level == null) {
            return null;
        }
        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        LayerLightEventListener blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        int maxSectionY = level.getMaxSectionY();

        DataLayer[] skyLayers = new DataLayer[NEIGHBOR_COUNT];
        DataLayer[] blockLayers = new DataLayer[NEIGHBOR_COUNT];
        for (int dx = -1; dx <= 1; dx++) {
            int ncx = sx + dx;
            for (int dz = -1; dz <= 1; dz++) {
                int ncz = sz + dz;
                LevelChunk chunk = level.getChunkSource().getChunk(ncx, ncz, ChunkStatus.FULL, false);
                if (chunk == null) {
                    continue;
                }
                for (int dy = -1; dy <= 1; dy++) {
                    int nsy = sy + dy;
                    int idx = neighborIndex(dx, dy, dz);
                    if (skyListener != null) {
                        skyLayers[idx] = resolveSkyLayer(
                                hasSkyLight,
                                queryY -> skyListener.getDataLayerData(SectionPos.of(ncx, queryY, ncz)),
                                nsy,
                                maxSectionY);
                    }
                    if (blockListener != null) {
                        DataLayer dl = blockListener.getDataLayerData(SectionPos.of(ncx, nsy, ncz));
                        if (dl != null) {
                            blockLayers[idx] = dl.copy();
                        }
                    }
                }
            }
        }
        return new CowSectionSnapshot(
                sx, sy, sz,
                level.getMinY(), level.getHeight(),
                worldEpoch, generation, false,
                0, 0x3F, hasSkyLight, level.cardinalLighting(),
                new PalettedContainer[NEIGHBOR_COUNT],
                new PalettedContainerRO[NEIGHBOR_COUNT],
                skyLayers, blockLayers);
    }

    /** Packs the {@code 18×18×18} halo sky/block light grid ({@code (sky << 4) | block}) off-thread. */
    public byte[] packLightGrid() {
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int ly = -1; ly <= 16; ly++) {
            for (int lz = -1; lz <= 16; lz++) {
                for (int lx = -1; lx <= 16; lx++) {
                    light[VoxelSectionSnapshot.index(lx, ly, lz)] = (byte) samplePackedLightLocal(lx, ly, lz);
                }
            }
        }
        return light;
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

    /** Fast local-coordinate {@code [-16..31]^3} packed {@code (sky << 4) | block} light lookup. */
    public int samplePackedLightLocal(int lx, int ly, int lz) {
        int sky = sampleLayerLocal(skyLight, lx, ly, lz);
        int block = sampleLayerLocal(blockLight, lx, ly, lz);
        return (sky << 4) | block;
    }

    /**
     * Materializes the pure-Java {@code 18×18×18} ({@code [-1..16]^3}) {@link VoxelSectionSnapshot}
     * on a background worker thread with cached biome-holder ID lookup (zero per-voxel {@code Optional}).
     */
    public VoxelSectionSnapshot toCoreSnapshot() {
        int[] stateIds = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] packedLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomeIds = new int[VoxelSectionSnapshot.HALO_VOLUME];

        Holder<Biome> cachedBiomeHolder = null;
        int cachedBiomeId = 0;

        for (int ly = -1; ly <= 16; ly++) {
            int dy = Math.floorDiv(ly, 16);
            int syLocal = ly & 15;
            for (int lz = -1; lz <= 16; lz++) {
                int dz = Math.floorDiv(lz, 16);
                int szLocal = lz & 15;
                int rowBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                for (int lx = -1; lx <= 16; lx++) {
                    int dx = Math.floorDiv(lx, 16);
                    int sxLocal = lx & 15;
                    int nIdx = neighborIndex(dx, dy, dz);
                    int dstIdx = rowBase + (lx + 1);

                    PalettedContainer<BlockState> container = blockStates[nIdx];
                    if (container != null) {
                        BlockState st = container.get(sxLocal, syLocal, szLocal);
                        stateIds[dstIdx] = st != null ? Block.BLOCK_STATE_REGISTRY.getId(st) : 0;
                    }
                    DataLayer sLayer = skyLight[nIdx];
                    DataLayer bLayer = blockLight[nIdx];
                    int sky = sLayer != null ? (sLayer.get(sxLocal, syLocal, szLocal) & 0xF) : 0;
                    int blk = bLayer != null ? (bLayer.get(sxLocal, syLocal, szLocal) & 0xF) : 0;
                    packedLight[dstIdx] = (byte) ((sky << 4) | blk);

                    PalettedContainerRO<Holder<Biome>> bContainer = biomes[nIdx];
                    if (bContainer != null) {
                        Holder<Biome> holder = bContainer.get(sxLocal >> 2, syLocal >> 2, szLocal >> 2);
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
        return new VoxelSectionSnapshot(
                sectionX, sectionY, sectionZ, worldEpoch, generation, centerOnlyAir,
                residentCardinalMask, dimensionHasSkyLight,
                stateIds, packedLight, biomeIds);
    }

    private static final class MacroSnapScratch {
        final int[] stateIds = new int[VoxelSectionSnapshot.HALO_VOLUME];
        final byte[] packedLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
    }

    private static final ThreadLocal<MacroSnapScratch> MACRO_SNAP_SCRATCH =
            ThreadLocal.withInitial(MacroSnapScratch::new);

    /**
     * Fast zero-array-allocation worker-side conversion for {@code LOD >= 1} macro downsampling:
     * reuses a thread-local scratchpad (safe because {@code MacroVoxelDownsampler} consumes the
     * snapshot synchronously without retaining it).
     */
    public VoxelSectionSnapshot toCoreSnapshotForMacro() {
        MacroSnapScratch scratch = MACRO_SNAP_SCRATCH.get();
        int[] stateIds = scratch.stateIds;
        byte[] packedLight = scratch.packedLight;
        for (int ly = -1; ly <= 16; ly++) {
            int dy = Math.floorDiv(ly, 16);
            int syLocal = ly & 15;
            for (int lz = -1; lz <= 16; lz++) {
                int dz = Math.floorDiv(lz, 16);
                if (dy != 0 && dz != 0) {
                    continue;
                }
                int szLocal = lz & 15;
                int rowBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                int lxMin = (dy != 0 || dz != 0) ? 0 : -1;
                int lxMax = (dy != 0 || dz != 0) ? 15 : 16;
                for (int lx = lxMin; lx <= lxMax; lx++) {
                    int dx = Math.floorDiv(lx, 16);
                    int sxLocal = lx & 15;
                    int nIdx = neighborIndex(dx, dy, dz);
                    int dstIdx = rowBase + (lx + 1);
                    PalettedContainer<BlockState> container = blockStates[nIdx];
                    if (container != null) {
                        BlockState st = container.get(sxLocal, syLocal, szLocal);
                        stateIds[dstIdx] = st != null ? Block.BLOCK_STATE_REGISTRY.getId(st) : 0;
                    } else {
                        stateIds[dstIdx] = 0;
                    }
                    DataLayer sLayer = skyLight[nIdx];
                    DataLayer bLayer = blockLight[nIdx];
                    int sky = sLayer != null ? (sLayer.get(sxLocal, syLocal, szLocal) & 0xF) : 0;
                    int blk = bLayer != null ? (bLayer.get(sxLocal, syLocal, szLocal) & 0xF) : 0;
                    packedLight[dstIdx] = (byte) ((sky << 4) | blk);
                }
            }
        }
        return new VoxelSectionSnapshot(
                sectionX, sectionY, sectionZ, worldEpoch, generation, centerOnlyAir,
                residentCardinalMask, dimensionHasSkyLight,
                stateIds, packedLight, EMPTY_BIOME_IDS);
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
        int lx = pos.getX() - minBlockX;
        int ly = pos.getY() - minBlockY;
        int lz = pos.getZ() - minBlockZ;
        return sampleLayerLocal(layer == LightLayer.SKY ? skyLight : blockLight, lx, ly, lz);
    }

    @Override
    public int getRawBrightness(BlockPos pos, int skyDarken) {
        int lx = pos.getX() - minBlockX;
        int ly = pos.getY() - minBlockY;
        int lz = pos.getZ() - minBlockZ;
        int sky = sampleLayerLocal(skyLight, lx, ly, lz) - skyDarken;
        int blk = sampleLayerLocal(blockLight, lx, ly, lz);
        return Math.max(blk, sky);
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

    private static int sampleLayerLocal(DataLayer[] layers, int lx, int ly, int lz) {
        int dx = Math.floorDiv(lx, 16);
        int dy = Math.floorDiv(ly, 16);
        int dz = Math.floorDiv(lz, 16);
        if (dx < -1 || dx > 1 || dy < -1 || dy > 1 || dz < -1 || dz > 1) {
            return 0;
        }
        DataLayer dl = layers[neighborIndex(dx, dy, dz)];
        return dl != null ? (dl.get(lx & 15, ly & 15, lz & 15) & 0xF) : 0;
    }
}
