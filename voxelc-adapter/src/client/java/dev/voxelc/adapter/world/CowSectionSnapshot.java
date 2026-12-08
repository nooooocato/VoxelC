package dev.voxelc.adapter.world;

import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import java.util.Objects;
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
 * <p>Retains zero {@link ClientLevel}, {@link LevelChunk}, or {@code RenderSectionRegion} references
 * so background meshers and future {@code P3.5} Continuity diagonal CTM rules run 100% lock-free
 * without main-thread heap retention spikes.
 */
public final class CowSectionSnapshot implements BlockAndTintGetter {

    private static final BlockState AIR_STATE = Blocks.AIR.defaultBlockState();
    private static final int NEIGHBOR_COUNT = 27; // 3x3x3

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
    private final CardinalLighting cardinalLighting;

    private final PalettedContainer<BlockState>[] blockStates;
    private final PalettedContainerRO<Holder<Biome>>[] biomes;
    private final DataLayer[] skyLight;
    private final DataLayer[] blockLight;

    @SuppressWarnings("unchecked")
    CowSectionSnapshot(
            int sectionX,
            int sectionY,
            int sectionZ,
            int minY,
            int height,
            long worldEpoch,
            long generation,
            boolean centerOnlyAir,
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
    @SuppressWarnings("unchecked")
    public static CowSectionSnapshot capture(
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
        LevelChunk centerChunk = level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
        if (centerChunk == null) {
            return null;
        }
        int minSectionY = level.getMinSectionY();
        int maxSectionY = level.getMaxSectionY();
        if (sy < minSectionY || sy > maxSectionY) {
            return null;
        }

        PalettedContainer<BlockState>[] states = new PalettedContainer[NEIGHBOR_COUNT];
        PalettedContainerRO<Holder<Biome>>[] biomeContainers = new PalettedContainerRO[NEIGHBOR_COUNT];
        DataLayer[] skyLayers = new DataLayer[NEIGHBOR_COUNT];
        DataLayer[] blockLayers = new DataLayer[NEIGHBOR_COUNT];

        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener skyListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.SKY) : null;
        LayerLightEventListener blockListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.BLOCK) : null;

        boolean centerOnlyAir = true;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                LevelChunk chunk = (dx == 0 && dz == 0)
                        ? centerChunk
                        : level.getChunkSource().getChunk(sx + dx, sz + dz, ChunkStatus.FULL, false);
                LevelChunkSection[] chunkSections = chunk != null ? chunk.getSections() : null;
                for (int dy = -1; dy <= 1; dy++) {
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
                                PalettedContainerRO<Holder<Biome>> secBiomes = sec.getBiomes();
                                if (secBiomes != null) {
                                    biomeContainers[idx] = secBiomes.copy();
                                }
                            }
                        }
                    }
                    SectionPos nPos = SectionPos.of(sx + dx, nsy, sz + dz);
                    if (skyListener != null) {
                        DataLayer dl = skyListener.getDataLayerData(nPos);
                        if (dl != null) {
                            skyLayers[idx] = dl.copy();
                        }
                    }
                    if (blockListener != null) {
                        DataLayer dl = blockListener.getDataLayerData(nPos);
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
                level.cardinalLighting(),
                states, biomeContainers, skyLayers, blockLayers);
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
        return new CowSectionSnapshot(
                sx, sy, sz, minY, height, worldEpoch, generation, centerOnlyAir,
                CardinalLighting.DEFAULT, states, biomes, skyLight, blockLight);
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
     * on a background worker thread for {@code LOD 0..5} downsampling and cross-module core consumers.
     */
    public VoxelSectionSnapshot toCoreSnapshot() {
        int[] stateIds = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] packedLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomeIds = new int[VoxelSectionSnapshot.HALO_VOLUME];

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
                        biomeIds[dstIdx] = holder != null ? holder.unwrapKey().map(k -> k.identifier().hashCode()).orElse(0) : 0;
                    }
                }
            }
        }
        return new VoxelSectionSnapshot(
                sectionX, sectionY, sectionZ, worldEpoch, generation, centerOnlyAir,
                stateIds, packedLight, biomeIds);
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
        int lx = pos.getX() - minBlockX;
        int ly = pos.getY() - minBlockY;
        int lz = pos.getZ() - minBlockZ;
        int dx = Math.clamp(Math.floorDiv(lx, 16), -1, 1);
        int dy = Math.clamp(Math.floorDiv(ly, 16), -1, 1);
        int dz = Math.clamp(Math.floorDiv(lz, 16), -1, 1);
        PalettedContainerRO<Holder<Biome>> bContainer = biomes[neighborIndex(dx, dy, dz)];
        if (bContainer == null) {
            bContainer = biomes[neighborIndex(0, 0, 0)];
        }
        if (bContainer == null) {
            return 0xFFFFFF;
        }
        Holder<Biome> holder = bContainer.get((lx & 15) >> 2, (ly & 15) >> 2, (lz & 15) >> 2);
        return (holder != null && holder.isBound())
                ? colorResolver.getColor(holder.value(), pos.getX(), pos.getZ())
                : 0xFFFFFF;
    }

    @Override
    public int getHeight() {
        return height;
    }

    @Override
    public int getMinY() {
        return minY;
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
