package dev.voxelc.lod;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.PlanarGreedyMergeKernel;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Full-level {@code LOD 1..3} greedy macro-section mesher operating directly on flat primitive
 * {@link MacroCellAggregator.MacroCellGridSoa} with thread-local scratch buffers (zero per-cell
 * boxing, canonical 6-direction Stream-0 {@link QuadData} quads + {@code LOD 1} Stream-1
 * translucent water/glass sheets).
 */
public final class MacroSectionMesher {

    private static final int[] DIR_DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DIR_DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DIR_DZ = {0, 0, 0, 0, 1, -1};
    private static final QuadDirection[] ALL_DIRS = QuadDirection.values();

    private static final long KEY_FLOOR_SKIRT_DOWN = 1L << 27;
    private static final long KEY_MACRO_FLUID_INSET = 1L << 41;
    private static final long DROP4_NO_VERTICAL_MASK = (0xFL << 28) | KEY_MACRO_FLUID_INSET;
    private static final ThreadLocal<MesherScratch> SCRATCH =
            ThreadLocal.withInitial(MesherScratch::new);

    private static final class MesherScratch {
        final long[] s0Mask = new long[256];
        final BiomePaletteInterner paletteInterner = new BiomePaletteInterner();
        int[] quads = new int[512];
    }

    private MacroSectionMesher() {}

    /**
     * Emits greedy Stream-0 quads from a pre-populated {@code 16×16×16} macro grid (unit tests).
     */
    public static MacroVoxelDownsampler.DownsampledSection emitMacroQuads(
            int lodLevel, MacroVoxelDownsampler.MacroCell[] cells16x16x16) {
        Objects.requireNonNull(cells16x16x16, "cells16x16x16");
        if (cells16x16x16.length != 4096) {
            throw new IllegalArgumentException(
                    "Expected 4096 macro cells, got " + cells16x16x16.length);
        }
        int lod = Math.clamp(lodLevel, 1, 4);
        MacroCellAggregator.MacroCellGridSoa soa = new MacroCellAggregator.MacroCellGridSoa(4096);
        soa.reset(lod, 16, 1 << lod);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    MacroVoxelDownsampler.MacroCell c = cells16x16x16[(y << 8) | (z << 4) | x];
                    if (c == null) {
                        continue;
                    }
                    int f =
                            (c.solid() ? MacroCellAggregator.FLAG_SOLID : 0)
                                    | (c.floraSplatted()
                                            ? MacroCellAggregator.FLAG_FLORA_SPLATTED
                                            : 0)
                                    | (c.isFluid() ? MacroCellAggregator.FLAG_FLUID : 0)
                                    | (c.isTranslucentFluid()
                                            ? MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                                            : 0)
                                    | (c.isGlass() ? MacroCellAggregator.FLAG_GLASS : 0)
                                    | (c.isFluid() ? MacroCellAggregator.FLAG_FLUID_INSET : 0);
                    int tintMask6 =
                            (c.topBiomeTinted() ? (1 << 2) : 0)
                                    | (c.sideBiomeTinted() ? 0b110011 : 0);
                    soa.setCell(
                            soa.index(x, y, z),
                            f,
                            c.materialId(),
                            c.sideMaterialId(),
                            tintMask6,
                            c.topArgb(),
                            c.sideArgb(),
                            c.volumeAlbedoArgb(),
                            c.porosityAo(),
                            c.emittedLight(),
                            QuadData.packScaledTopDrop4(c.topDrop4() & 7, soa.cellDim),
                            0,
                            c.opacity(),
                            c.skyVis(),
                            0f,
                            0f);
                }
            }
        }
        return emitMacroSectionSoa(lod, soa, null, null, null);
    }

    static MacroVoxelDownsampler.DownsampledSection emitMacroSectionSoa(
            int lodLevel,
            MacroCellAggregator.MacroCellGridSoa grid,
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        return emitMacroSectionSoa(
                lodLevel, grid, snapshot, descriptors, uvLookup, 0xFF79C05A, 0xFF59AE30);
    }

    static MacroVoxelDownsampler.DownsampledSection emitMacroSectionSoa(
            int lodLevel,
            MacroCellAggregator.MacroCellGridSoa grid,
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            int grassTintArgb,
            int foliageTintArgb) {
        return emitMacroSectionSoa(
                lodLevel,
                grid,
                snapshot,
                descriptors,
                uvLookup,
                grassTintArgb,
                foliageTintArgb,
                true);
    }

    @FunctionalInterface
    interface CrossNodeBoundaryOracle {
        boolean isOuterFluidFaceOccluded(int dir, int x, int y, int z, int selfDrop4);

        default boolean isOuterSolidFaceOccluded(int dir, int x, int y, int z) {
            return false;
        }
    }

    static MacroVoxelDownsampler.DownsampledSection emitMacroSectionSoa(
            int lodLevel,
            MacroCellAggregator.MacroCellGridSoa grid,
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            int grassTintArgb,
            int foliageTintArgb,
            boolean expandGeneralQuads) {
        return emitMacroSectionSoa(
                lodLevel,
                grid,
                snapshot,
                descriptors,
                uvLookup,
                grassTintArgb,
                foliageTintArgb,
                expandGeneralQuads,
                null);
    }

    static MacroVoxelDownsampler.DownsampledSection emitMacroSectionSoa(
            int lodLevel,
            MacroCellAggregator.MacroCellGridSoa grid,
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            int grassTintArgb,
            int foliageTintArgb,
            boolean expandGeneralQuads,
            CrossNodeBoundaryOracle boundaryOracle) {
        return emitMacroSectionSoa(
                lodLevel,
                grid,
                snapshot,
                descriptors,
                uvLookup,
                grassTintArgb,
                foliageTintArgb,
                expandGeneralQuads,
                boundaryOracle,
                false);
    }

    static MacroVoxelDownsampler.DownsampledSection emitMacroSectionSoa(
            int lodLevel,
            MacroCellAggregator.MacroCellGridSoa grid,
            VoxelSectionView snapshot,
            BlockStateDescriptorTable descriptors,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            int grassTintArgb,
            int foliageTintArgb,
            boolean expandGeneralQuads,
            CrossNodeBoundaryOracle boundaryOracle,
            boolean forceOffloadP0Glass) {
        Objects.requireNonNull(grid, "grid");
        if (grid.allOpaqueBuried && grid.presentProxyMask == 0 && !grid.hasBeaconEmitter) {
            return new MacroVoxelDownsampler.DownsampledSection(
                    lodLevel,
                    new int[0],
                    0,
                    new int[] {0xFFFFFFFF},
                    1,
                    grid.maxEmittedLight,
                    (byte) (Math.max(grid.maxEmittedLight, grid.maxHaloBlkLight) & 0xF),
                    (short) 0,
                    Stream1QuadList.EMPTY,
                    new int[0],
                    null,
                    List.of());
        }
        int maxEmit = grid.maxEmittedLight;
        int maxHalo = grid.maxHaloBlkLight;

        MesherScratch scratch = SCRATCH.get();
        BiomePaletteInterner interner = scratch.paletteInterner;
        interner.reset();
        EmitState state =
                new EmitState(
                        lodLevel,
                        grid.cellsPerAxis,
                        grid.cellDim,
                        snapshot,
                        grid.haloStates,
                        descriptors,
                        scratch,
                        boundaryOracle);
        MacroStream1ProxyExtractor.ExtractionResult proxyCards =
                MacroStream1ProxyExtractor.ExtractionResult.EMPTY;
        if ((lodLevel == 1 || lodLevel == 2)
                && snapshot != null
                && descriptors != null
                && grid.presentProxyMask != 0) {
            proxyCards =
                    MacroStream1ProxyExtractor.extract(
                            lodLevel, snapshot, grid, descriptors, grassTintArgb, foliageTintArgb);
        }
        boolean offloadP0GlassToStream1 =
                forceOffloadP0Glass
                        || ((lodLevel == 1 || lodLevel == 2)
                                && proxyCards.p0Count() > 0
                                && proxyCards.p0Stream0FallbackCount() == 0);
        long[] s0Mask = scratch.s0Mask;
        for (int d = 0; d < 6; d++) {
            emitDirectionSlices(state, grid, d, interner, s0Mask, offloadP0GlassToStream1);
        }

        byte uniformLight = state.resolveUniformLight(maxEmit, maxHalo);
        Stream1QuadList generalQuads =
                (expandGeneralQuads && proxyCards.cardCount() > 0)
                        ? proxyCards.toStream1QuadList(uvLookup)
                        : Stream1QuadList.EMPTY;
        int[] cardsCopy =
                proxyCards.cardCount() > 0
                        ? Arrays.copyOf(
                                proxyCards.cards4(),
                                proxyCards.cardCount() * MacroCard16.INT_STRIDE)
                        : new int[0];
        boolean hasGeo = state.quadCount > 0 || cardsCopy.length > 0;
        byte[] sidecar =
                (!expandGeneralQuads && lodLevel == 1 && hasGeo)
                        ? VolumetricSidecar.extractFromLod1Grid(grid, true, false)
                        : new byte[0];
        List<MacroVoxelDownsampler.LocalBeacon> localBeacons =
                (grid.hasBeaconEmitter && snapshot != null && descriptors != null && lodLevel == 1)
                        ? HorizonBeaconStream2Emitter.extractLocalBeacons(
                                snapshot,
                                grid.haloStates,
                                descriptors,
                                VclodV5Codec.MAX_PAGE_BEACONS)
                        : List.of();
        return new MacroVoxelDownsampler.DownsampledSection(
                lodLevel,
                Arrays.copyOf(scratch.quads, state.quadCount * 2),
                state.quadCount,
                interner.copyFullPalette(),
                interner.count(),
                maxEmit,
                uniformLight,
                grid.visibilityMask,
                generalQuads,
                cardsCopy,
                sidecar,
                localBeacons);
    }

    private static void emitDirectionSlices(
            EmitState st,
            MacroCellAggregator.MacroCellGridSoa grid,
            int d,
            BiomePaletteInterner interner,
            long[] s0Mask,
            boolean offloadP0GlassToStream1) {
        QuadDirection dir = ALL_DIRS[d];
        boolean isTop = dir == QuadDirection.UP;
        boolean isSideFace = d == 0 || d == 1 || d == 4 || d == 5;
        int dim = st.activeDim,
                sliceLen = dim * dim,
                dx = DIR_DX[d],
                dy = DIR_DY[d],
                dz = DIR_DZ[d];
        for (int slice = 0; slice < dim; slice++) {
            Arrays.fill(s0Mask, 0, sliceLen, 0L);
            boolean anyS0 = false;
            for (int v = 0; v < dim; v++) {
                for (int u = 0; u < dim; u++) {
                    int x = coordX(d, slice, u, v),
                            y = coordY(d, slice, u, v),
                            z = coordZ(d, slice, u, v);
                    int idx = grid.index(x, y, z);
                    if (!grid.isSolid(idx)
                            || (offloadP0GlassToStream1 && grid.isGlass(idx))
                            || isFaceOccluded(st, grid, idx, d, x, y, z, dx, dy, dz)) {
                        continue;
                    }
                    int sampledLight = st.accumulateLight(grid, idx, d, x, y, z, dx, dy, dz, isTop);
                    int matId = grid.faceMat(idx, d);
                    boolean biomeTint = grid.isFaceTinted(idx, d);
                    if (isSideFace
                            && st.lodLevel >= 2
                            && MacroCellAggregator.shouldReplaceRimmedSoilSideWithBottom(
                                    grid, idx, matId)) {
                        matId = grid.faceMat(idx, 3);
                        biomeTint = grid.isFaceTinted(idx, 3);
                    }
                    int faceArgb = isTop ? grid.topArgb[idx] : grid.sideArgb[idx];
                    int drop4 = grid.topDrop4(idx);
                    boolean isWater = grid.isFluid(idx) && grid.isTranslucentFluid(idx);
                    int biomeIdx = biomeTint ? interner.intern(faceArgb, isWater) : 0;
                    int facePorosityAo = resolveFacePorosityAo(st, grid, idx, d, x, y, z, dim);
                    s0Mask[v * dim + u] =
                            packS0Key(
                                    matId,
                                    biomeIdx,
                                    facePorosityAo,
                                    biomeTint,
                                    isTop && grid.isFloraSplatted(idx),
                                    drop4,
                                    grid.isFluidInset(idx),
                                    sampledLight);
                    anyS0 = true;
                }
            }
            if (anyS0) {
                if ((dx != 0 || dz != 0) && isOuterBoundarySlice(d, slice, dim)) {
                    emitCliffAndShoreSkirts(st, grid, d, slice, dx, dz, s0Mask);
                }
                greedyEmitStream0(st, dir, d, slice, isSideFace, s0Mask);
            }
        }
    }

    private static int resolveFacePorosityAo(
            EmitState st,
            MacroCellAggregator.MacroCellGridSoa grid,
            int idx,
            int dir,
            int x,
            int y,
            int z,
            int dim) {
        if (grid.isCanopy(idx)) {
            if (dir == QuadDirection.DOWN.dir()) {
                return 0; // Dark underside
            }
            if (dir == QuadDirection.UP.dir()) {
                return 3; // Sunlit crown top
            }
            // Horizontal sides: shaded lower crown if canopy extends above, lit upper crown
            // otherwise.
            boolean hasCanopyAbove = (y + 1 < dim) && grid.isCanopy(grid.index(x, y + 1, z));
            return hasCanopyAbove ? 1 : 2;
        }
        // Preserve macro water seabedHue2 (packed in porosityAo2) and keep glass/emissive cells
        // unshadowed.
        if (grid.isFluid(idx) || grid.isGlass(idx) || grid.emittedLight(idx) > 0) {
            return grid.porosityAo(idx);
        }
        return computeTerrainCreaseAo2(st, grid, dir, x, y, z, dim);
    }

    private static int computeTerrainCreaseAo2(
            EmitState st,
            MacroCellAggregator.MacroCellGridSoa grid,
            int dir,
            int x,
            int y,
            int z,
            int dim) {
        if (dir == 2) {
            return computeTopFaceCreaseAo2(st, grid, x, y, z, dim);
        }
        int fx = x + DIR_DX[dir];
        int fy = y + DIR_DY[dir];
        int fz = z + DIR_DZ[dir];
        int uDx, uDy, uDz, vDx, vDy, vDz;
        if (dir < 2) {
            uDx = 0;
            uDy = 1;
            uDz = 0;
            vDx = 0;
            vDy = 0;
            vDz = 1;
        } else if (dir < 4) {
            uDx = 1;
            uDy = 0;
            uDz = 0;
            vDx = 0;
            vDy = 0;
            vDz = 1;
        } else {
            uDx = 1;
            uDy = 0;
            uDz = 0;
            vDx = 0;
            vDy = 1;
            vDz = 0;
        }
        int occ = 0;
        if (fx >= 0 && fx < dim && fy >= 0 && fy < dim && fz >= 0 && fz < dim) {
            if (isGridOrHaloTerrainAoOccluder(st, grid, fx + uDx, fy + uDy, fz + uDz, dim)) occ++;
            if (isGridOrHaloTerrainAoOccluder(st, grid, fx - uDx, fy - uDy, fz - uDz, dim)) occ++;
            if (isGridOrHaloTerrainAoOccluder(st, grid, fx + vDx, fy + vDy, fz + vDz, dim)) occ++;
            if (isGridOrHaloTerrainAoOccluder(st, grid, fx - vDx, fy - vDy, fz - vDz, dim)) occ++;
        } else if (st.snapshot != null
                && st.haloStates != null
                && st.descriptors != null
                && st.isNeighborResident(dir)) {
            int half = st.cellDim >>> 1;
            int bx = DIR_DX[dir] > 0 ? 16 : (DIR_DX[dir] < 0 ? -1 : x * st.cellDim + half);
            int by = DIR_DY[dir] > 0 ? 16 : (DIR_DY[dir] < 0 ? -1 : y * st.cellDim + half);
            int bz = DIR_DZ[dir] > 0 ? 16 : (DIR_DZ[dir] < 0 ? -1 : z * st.cellDim + half);
            int step = st.cellDim;
            if (isHaloTerrainAoOccluder(st, bx + uDx * step, by + uDy * step, bz + uDz * step, dir))
                occ++;
            if (isHaloTerrainAoOccluder(st, bx - uDx * step, by - uDy * step, bz - uDz * step, dir))
                occ++;
            if (isHaloTerrainAoOccluder(st, bx + vDx * step, by + vDy * step, bz + vDz * step, dir))
                occ++;
            if (isHaloTerrainAoOccluder(st, bx - vDx * step, by - vDy * step, bz - vDz * step, dir))
                occ++;
        }
        if (occ == 0) {
            return 3; // ao = 1.00 (open flat surface / crest)
        }
        return occ <= 2 ? 2 : 1; // ao = 0.80 (ledge/valley crease) or 0.60 (deep concave corner)
    }

    /**
     * Translation-invariant {@code +Y} terrain crease AO: compares effective top elevation ({@code
     * (y + 1) * 16 - topDrop4}) against each cardinal neighbor so gentle 1 m slopes never produce
     * {@code worldY mod 2^L} parity dark rows while real >=1-cell cliff/valley walls retain crease
     * AO.
     */
    private static int computeTopFaceCreaseAo2(
            EmitState st, MacroCellAggregator.MacroCellGridSoa grid, int x, int y, int z, int dim) {
        int selfIdx = grid.index(x, y, z);
        int selfTop16 = ((y + 1) << 4) - grid.topDrop4(selfIdx);
        int occ = 0;
        if (isTopNeighborCliffWall(st, grid, x + 1, y, z, dim, selfTop16)) occ++;
        if (isTopNeighborCliffWall(st, grid, x - 1, y, z, dim, selfTop16)) occ++;
        if (isTopNeighborCliffWall(st, grid, x, y, z + 1, dim, selfTop16)) occ++;
        if (isTopNeighborCliffWall(st, grid, x, y, z - 1, dim, selfTop16)) occ++;
        if (occ == 0) {
            return 3;
        }
        return occ <= 2 ? 2 : 1;
    }

    private static boolean isTopNeighborCliffWall(
            EmitState st,
            MacroCellAggregator.MacroCellGridSoa grid,
            int nx,
            int y,
            int nz,
            int dim,
            int selfTop16) {
        if (nx >= 0 && nx < dim && nz >= 0 && nz < dim) {
            if (y + 1 < dim && isGridTerrainAoOccluder(grid, nx, y + 1, nz, dim)) {
                int nbTop16 = ((y + 2) << 4) - grid.topDrop4(grid.index(nx, y + 1, nz));
                return nbTop16 - selfTop16 >= 16;
            }
            if (y + 1 == dim
                    && st.snapshot != null
                    && st.haloStates != null
                    && st.descriptors != null
                    && st.isNeighborResident(2)) {
                int half = st.cellDim >>> 1;
                if (isHaloOpaqueAt(st, nx * st.cellDim + half, 16, nz * st.cellDim + half)) {
                    return ((y + 2) << 4) - selfTop16 >= 16;
                }
            }
            if (isGridTerrainAoOccluder(grid, nx, y, nz, dim)) {
                int nbTop16 = ((y + 1) << 4) - grid.topDrop4(grid.index(nx, y, nz));
                return nbTop16 - selfTop16 >= 16;
            }
            return false;
        }
        if (st.snapshot == null || st.haloStates == null || st.descriptors == null) {
            return false;
        }
        int dir = nx >= dim ? 0 : (nx < 0 ? 1 : (nz >= dim ? 4 : 5));
        if (!st.isNeighborResident(dir)) {
            return false;
        }
        int half = st.cellDim >>> 1;
        int lx = nx >= dim ? 16 : (nx < 0 ? -1 : nx * st.cellDim + half);
        int lz = nz >= dim ? 16 : (nz < 0 ? -1 : nz * st.cellDim + half);
        int probeLy = ((selfTop16 * st.cellDim) >>> 4) + st.cellDim - 1;
        return probeLy >= 0 && probeLy <= 15 && isHaloOpaqueAt(st, lx, probeLy, lz);
    }

    private static boolean isGridOrHaloTerrainAoOccluder(
            EmitState st,
            MacroCellAggregator.MacroCellGridSoa grid,
            int nx,
            int ny,
            int nz,
            int dim) {
        if (nx >= 0 && nx < dim && ny >= 0 && ny < dim && nz >= 0 && nz < dim) {
            return isGridTerrainAoOccluder(grid, nx, ny, nz, dim);
        }
        if (st.snapshot == null || st.haloStates == null || st.descriptors == null) {
            return false;
        }
        int oobAxes =
                (nx < 0 || nx >= dim ? 1 : 0)
                        + (ny < 0 || ny >= dim ? 1 : 0)
                        + (nz < 0 || nz >= dim ? 1 : 0);
        if (oobAxes != 1) {
            return false;
        }
        int dir =
                nx >= dim ? 0 : (nx < 0 ? 1 : (ny >= dim ? 2 : (ny < 0 ? 3 : (nz >= dim ? 4 : 5))));
        if (!st.isNeighborResident(dir)) {
            return false;
        }
        int half = st.cellDim >>> 1;
        int lx = nx >= dim ? 16 : (nx < 0 ? -1 : nx * st.cellDim + half);
        int ly = ny >= dim ? 16 : (ny < 0 ? -1 : ny * st.cellDim + half);
        int lz = nz >= dim ? 16 : (nz < 0 ? -1 : nz * st.cellDim + half);
        return isHaloOpaqueAt(st, lx, ly, lz);
    }

    private static boolean isHaloOpaqueAt(EmitState st, int lx, int ly, int lz) {
        int sid =
                st.haloStates[
                        (ly + 1) * VoxelSectionSnapshot.HALO_SLICE
                                + (lz + 1) * VoxelSectionSnapshot.HALO_DIM
                                + (lx + 1)];
        return sid > 0 && BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(st.descriptors.flags(sid));
    }

    private static boolean isGridTerrainAoOccluder(
            MacroCellAggregator.MacroCellGridSoa grid, int nx, int ny, int nz, int dim) {
        if (nx < 0 || nx >= dim || ny < 0 || ny >= dim || nz < 0 || nz >= dim) {
            return false;
        }
        int ni = grid.index(nx, ny, nz);
        return grid.isSolid(ni) && !grid.isFluid(ni) && !grid.isGlass(ni);
    }

    private static boolean isHaloTerrainAoOccluder(EmitState st, int lx, int ly, int lz, int dir) {
        // Stay strictly within the populated cardinal boundary slab (tangent coordinates in
        // [0..15]).
        boolean inSlab =
                switch (dir) {
                    case 0, 1 -> ly >= 0 && ly <= 15 && lz >= 0 && lz <= 15;
                    case 2, 3 -> lx >= 0 && lx <= 15 && lz >= 0 && lz <= 15;
                    default -> lx >= 0 && lx <= 15 && ly >= 0 && ly <= 15;
                };
        if (!inSlab) {
            return false;
        }
        return isHaloOpaqueAt(st, lx, ly, lz);
    }

    private static void greedyEmitStream0(
            EmitState st, QuadDirection dir, int d, int slice, boolean isSideFace, long[] mask) {
        st.activeEmitDir = dir;
        st.activeEmitD = d;
        st.activeEmitSlice = slice;
        PlanarGreedyMergeKernel.mergeLongGrid(
                mask, st.activeDim, isSideFace ? DROP4_NO_VERTICAL_MASK : 0L, st);
    }

    private static int integerDropBlocks(MacroCellAggregator.MacroCellGridSoa grid, int idx) {
        return (grid.topDrop4(idx) * grid.cellDim) >>> 4;
    }

    private static boolean isFaceOccluded(
            EmitState st,
            MacroCellAggregator.MacroCellGridSoa grid,
            int selfIdx,
            int dir,
            int x,
            int y,
            int z,
            int dx,
            int dy,
            int dz) {
        int selfDrop4 = grid.topDrop4(selfIdx);
        int selfDrop = integerDropBlocks(grid, selfIdx);
        if (dy > 0 && (selfDrop4 > 0 || selfDrop > 0)) {
            return false;
        }
        int nx = x + dx, ny = y + dy, nz = z + dz;
        boolean selfFluid = grid.isFluid(selfIdx);
        boolean selfTransFluid = grid.isTranslucentFluid(selfIdx);
        boolean selfGlass = grid.isGlass(selfIdx);
        boolean selfTrans = selfTransFluid || selfGlass;
        if (nx >= 0
                && nx < st.activeDim
                && ny >= 0
                && ny < st.activeDim
                && nz >= 0
                && nz < st.activeDim) {
            int nbIdx = grid.index(nx, ny, nz);
            if (!grid.isSolid(nbIdx)) {
                return false;
            }
            int nbDrop4 = grid.topDrop4(nbIdx);
            int nbDrop = integerDropBlocks(grid, nbIdx);
            boolean nbTransFluid = grid.isTranslucentFluid(nbIdx);
            if (dy == 0
                    && (nbDrop4 > selfDrop4
                            || nbDrop > selfDrop
                            || (selfFluid
                                    && nbTransFluid
                                    && !grid.isFluidInset(selfIdx)
                                    && grid.isFluidInset(nbIdx)))) {
                return false;
            }
            if (dy < 0 && nbDrop4 > 0) {
                return false;
            }
            boolean nbGlass = grid.isGlass(nbIdx);
            boolean nbTrans = nbTransFluid || nbGlass;
            return selfTrans
                    ? (!nbTrans || (selfTransFluid == nbTransFluid && selfGlass == nbGlass))
                    : !nbTrans;
        }
        if (st.snapshot == null) {
            if (selfFluid && dy == 0) {
                return st.boundaryOracle == null
                        || st.boundaryOracle.isOuterFluidFaceOccluded(dir, x, y, z, selfDrop4);
            }
            return st.boundaryOracle != null
                    && st.boundaryOracle.isOuterSolidFaceOccluded(dir, x, y, z);
        }
        if (dy == 0 && !st.isNeighborResident(dir)) {
            if (selfFluid) {
                return true;
            }
            // Deep completely-dark subterranean sections (zero skylight anywhere in [0..15]^3 or
            // top halo y=16)
            // never emit synthetic horizontal chunk-border walls into unloaded neighbors
            // (eliminates unilateral
            // W/N unload-rim walls and L2 16 m checkerboard poisoning).
            if (!selfGlass && st.hasAuthoritativeSkyLight && st.sectionMaxSky() == 0) {
                return true;
            }
        }
        int nbOct = st.snapshot.neighborOctantFullOpaque8(dir);
        if (nbOct >= 0) {
            if (isNeighborOctantOpaque(nbOct, dir, x, y, z, st.cellDim)) {
                return true;
            }
            if (!selfFluid && !selfGlass) {
                return false;
            }
            return st.isNeighborResident(dir)
                    && st.descriptors != null
                    && isHaloOccluded(
                            st.snapshot,
                            st.haloStates,
                            st.descriptors,
                            selfFluid,
                            selfGlass,
                            selfDrop,
                            x,
                            y,
                            z,
                            dx,
                            dy,
                            dz,
                            st.cellDim);
        }
        if (st.descriptors == null) {
            return false;
        }
        return isHaloOccluded(
                st.snapshot,
                st.haloStates,
                st.descriptors,
                selfFluid,
                selfGlass,
                selfDrop,
                x,
                y,
                z,
                dx,
                dy,
                dz,
                st.cellDim);
    }

    private static boolean isNeighborOctantOpaque(
            int octMask, int dir, int mx, int my, int mz, int cellDim) {
        int ox = dir == 0 ? 0 : (dir == 1 ? 1 : ((mx * cellDim) >>> 3) & 1);
        int oy = dir == 2 ? 0 : (dir == 3 ? 1 : ((my * cellDim) >>> 3) & 1);
        int oz = dir == 4 ? 0 : (dir == 5 ? 1 : ((mz * cellDim) >>> 3) & 1);
        return ((octMask >>> ((oy << 2) | (oz << 1) | ox)) & 1) != 0;
    }

    private static boolean isOuterSolidOccluded(EmitState st, int d, int x, int y, int z) {
        if (st.snapshot == null) {
            return st.boundaryOracle != null
                    && st.boundaryOracle.isOuterSolidFaceOccluded(d, x, y, z);
        }
        int nbOct = st.snapshot.neighborOctantFullOpaque8(d);
        if (nbOct >= 0) {
            return isNeighborOctantOpaque(nbOct, d, x, y, z, st.cellDim);
        }
        return st.isNeighborResident(d)
                && st.descriptors != null
                && isHaloOccluded(
                        st.snapshot,
                        st.haloStates,
                        st.descriptors,
                        false,
                        false,
                        0,
                        x,
                        y,
                        z,
                        DIR_DX[d],
                        DIR_DY[d],
                        DIR_DZ[d],
                        st.cellDim);
    }

    private static boolean isFloorBelowOpaque(EmitState st, int x, int z) {
        if (st.snapshot == null) {
            return false;
        }
        int downOct = st.snapshot.neighborOctantFullOpaque8(QuadDirection.DOWN.dir());
        if (downOct >= 0) {
            return isNeighborOctantOpaque(downOct, QuadDirection.DOWN.dir(), x, 0, z, st.cellDim);
        }
        return st.isNeighborResident(QuadDirection.DOWN.dir())
                && st.descriptors != null
                && isHaloOccluded(
                        st.snapshot,
                        st.haloStates,
                        st.descriptors,
                        false,
                        false,
                        0,
                        x,
                        0,
                        z,
                        0,
                        -1,
                        0,
                        st.cellDim);
    }

    private static boolean isOuterBoundarySlice(int d, int slice, int dim) {
        return switch (d) {
            case 0, 4 -> slice == dim - 1;
            case 1, 5 -> slice == 0;
            default -> false;
        };
    }

    private static boolean isSolidFloorTerrainSupport(int sid, BlockStateDescriptorTable desc) {
        if (sid <= 0 || desc == null) {
            return false;
        }
        long flags = desc.flags(sid);
        return BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                || (BlockStateFlagBit.BLOCKS_MOTION.isSet(flags)
                        && !BlockStateFlagBit.FLUID.isSet(flags)
                        && !BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)
                        && !BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                        && desc.opaqueRatio(sid) >= 0.45f);
    }

    private static boolean hasHaloSolidBelow(EmitState st, int d, int x, int z) {
        if (st.snapshot == null || st.descriptors == null) {
            return false;
        }
        int x0 = x * st.cellDim;
        int z0 = z * st.cellDim;
        int xEnd = x0 + st.cellDim - 1;
        int zEnd = z0 + st.cellDim - 1;
        int solidTotal = 0;
        int outerEdgeSolid = 0;
        for (int lz = z0; lz <= zEnd; lz++) {
            int rowBase = (lz + 1) * VoxelSectionSnapshot.HALO_DIM + 1;
            for (int lx = x0; lx <= xEnd; lx++) {
                int sid =
                        st.haloStates != null
                                ? st.haloStates[rowBase + lx]
                                : st.snapshot.blockStateId(lx, -1, lz);
                if (isSolidFloorTerrainSupport(sid, st.descriptors)) {
                    solidTotal++;
                    boolean onOuterEdge =
                            switch (d) {
                                case 0 -> lx == xEnd;
                                case 1 -> lx == x0;
                                case 4 -> lz == zEnd;
                                case 5 -> lz == z0;
                                default -> false;
                            };
                    if (onOuterEdge) {
                        outerEdgeSolid++;
                    }
                }
            }
        }
        return solidTotal * 2 >= st.cellDim * st.cellDim && outerEdgeSolid * 2 >= st.cellDim;
    }

    private static boolean isLowerSectionFaceCulledOrCollapsed(
            EmitState st, int d, int x, int z, long s0Key) {
        if (st.snapshot == null || isFloorBelowOpaque(st, x, z)) {
            return false;
        }
        if (st.hasAuthoritativeSkyLight && ((s0Key >>> 36) & 0xFL) == 0L) {
            return false;
        }
        return !st.isNeighborResident(QuadDirection.DOWN.dir()) || hasHaloSolidBelow(st, d, x, z);
    }

    private static void emitCliffAndShoreSkirts(
            EmitState st,
            MacroCellAggregator.MacroCellGridSoa grid,
            int d,
            int slice,
            int dx,
            int dz,
            long[] s0Mask) {
        int dim = st.activeDim;
        for (int v = 0; v < dim; v++) {
            for (int u = 0; u < dim; u++) {
                long key = s0Mask[v * dim + u];
                if (key == 0L) {
                    continue;
                }
                int x = coordX(d, slice, u, v), z = coordZ(d, slice, u, v);
                int topIdx = grid.index(x, v, z);
                boolean selfFloorSolid =
                        !grid.isFluid(topIdx)
                                && !grid.isCanopy(topIdx)
                                && (grid.isTerrainSolid(topIdx)
                                        || grid.hasBoundarySolidAnchor(topIdx));
                if (!selfFloorSolid) {
                    continue;
                }
                if (v == 0) {
                    if (!isOuterSolidOccluded(st, d, x, 0, z)
                            && isLowerSectionFaceCulledOrCollapsed(st, d, x, z, key)) {
                        s0Mask[u] = key | KEY_FLOOR_SKIRT_DOWN;
                    }
                    continue;
                }
                if (s0Mask[(v - 1) * dim + u] != 0L) {
                    continue;
                }
                boolean topExposed = (v == dim - 1);
                if (!topExposed) {
                    int aboveIdx = grid.index(x, v + 1, z);
                    topExposed =
                            !grid.isSolid(aboveIdx)
                                    || grid.isFluid(aboveIdx)
                                    || grid.topDrop4(topIdx) > 0;
                }
                if (!topExposed) {
                    continue;
                }
                int ix = x - dx, iz = z - dz;
                for (int step = 1; step <= 2; step++) {
                    int tv = v - step;
                    if (tv < 0) {
                        break;
                    }
                    int belowIdx = grid.index(x, tv, z);
                    if (grid.isTerrainSolid(belowIdx) || isOuterSolidOccluded(st, d, x, tv, z)) {
                        break;
                    }
                    boolean hasInteriorSupport =
                            ix >= 0
                                    && ix < dim
                                    && iz >= 0
                                    && iz < dim
                                    && grid.isTerrainSolid(grid.index(ix, tv, iz));
                    if (!hasInteriorSupport && !grid.isFluid(belowIdx)) {
                        break;
                    }
                    if (s0Mask[tv * dim + u] == 0L) {
                        long skirtKey = key & ~0x0000_0000_F800_0000L;
                        if (tv == 0 && isLowerSectionFaceCulledOrCollapsed(st, d, x, z, key)) {
                            skirtKey |= KEY_FLOOR_SKIRT_DOWN;
                        }
                        s0Mask[tv * dim + u] = skirtKey;
                    }
                }
            }
        }
    }

    private static boolean isHaloOccluded(
            VoxelSectionView snap,
            int[] halo,
            BlockStateDescriptorTable desc,
            boolean selfFluid,
            boolean selfGlass,
            int topDrop3,
            int mx,
            int my,
            int mz,
            int dx,
            int dy,
            int dz,
            int cellDim) {
        int x0 = dx > 0 ? 16 : (dx < 0 ? -1 : mx * cellDim),
                x1 = dx != 0 ? x0 : mx * cellDim + cellDim - 1;
        int y0 = dy > 0 ? 16 : (dy < 0 ? -1 : my * cellDim);
        int y1 = dy != 0 ? y0 : Math.max(y0, my * cellDim + cellDim - 1 - topDrop3);
        int z0 = dz > 0 ? 16 : (dz < 0 ? -1 : mz * cellDim),
                z1 = dz != 0 ? z0 : mz * cellDim + cellDim - 1;
        boolean sawFluid = false;
        boolean allOpaqueOrMatch = true;
        for (int ly = y0; ly <= y1; ly++) {
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int lz = z0; lz <= z1; lz++) {
                int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                for (int lx = x0; lx <= x1; lx++) {
                    int sid = halo != null ? halo[rowBase + lx + 1] : snap.blockStateId(lx, ly, lz);
                    if (sid <= 0) {
                        allOpaqueOrMatch = false;
                        continue;
                    }
                    long flags = desc.flags(sid);
                    boolean isFluid = BlockStateFlagBit.FLUID.isSet(flags);
                    if (isFluid) {
                        sawFluid = true;
                    }
                    boolean occ =
                            BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                                    || (selfFluid && isFluid)
                                    || (selfGlass && BlockStateFlagBit.GLASS_SHELL.isSet(flags));
                    if (!occ) {
                        allOpaqueOrMatch = false;
                    }
                }
            }
        }
        return allOpaqueOrMatch || (selfFluid && dy == 0 && sawFluid);
    }

    private static final class EmitState implements PlanarGreedyMergeKernel.LongRectConsumer {
        final int lodLevel, activeDim, cellDim;
        final VoxelSectionView snapshot;
        final int[] haloStates;
        final BlockStateDescriptorTable descriptors;
        final MesherScratch scratch;
        final CrossNodeBoundaryOracle boundaryOracle;
        int quadCount;
        QuadDirection activeEmitDir;
        int activeEmitD;
        int activeEmitSlice;
        final int residentCardinalMask;
        final boolean hasAuthoritativeSkyLight;
        int cachedSectionMaxSky = -1;
        long skySum, skyWeight, blkSum, blkWeight;
        boolean hasExposedWaterTop;
        int maxWaterTopSky;

        EmitState(
                int lodLevel,
                int activeDim,
                int cellDim,
                VoxelSectionView snapshot,
                int[] haloStates,
                BlockStateDescriptorTable descriptors,
                MesherScratch scratch,
                CrossNodeBoundaryOracle boundaryOracle) {
            this.lodLevel = lodLevel;
            this.activeDim = activeDim;
            this.cellDim = cellDim;
            this.snapshot = snapshot;
            this.haloStates = haloStates;
            this.descriptors = descriptors;
            this.scratch = scratch;
            this.boundaryOracle = boundaryOracle;
            this.residentCardinalMask = snapshot != null ? snapshot.residentCardinalMask() : 0x3F;
            this.hasAuthoritativeSkyLight = snapshot != null && snapshot.hasAuthoritativeSkyLight();
        }

        @Override
        public void accept(int u, int v, int w, int h, long key) {
            int d = activeEmitD;
            int slice = activeEmitSlice;
            int porosityAo2 = (int) ((key >>> 24) & 3L);
            int sampledLight = (int) ((key >>> 32) & 0xFFL);
            int word0 =
                    QuadData.packWord0Raw(
                            coordX(d, slice, u, v),
                            coordY(d, slice, u, v),
                            coordZ(d, slice, u, v),
                            w,
                            h,
                            activeEmitDir.dir(),
                            sampledLight,
                            ((key >>> 26) & 1L) != 0L);
            int word1 =
                    QuadData.packWord1Raw(
                            (int) (key & 0xFFFFL),
                            ((key >>> 41) & 1L) != 0L,
                            ((key >>> 27) & 1L) != 0L,
                            (int) ((key >>> 28) & 0xFL),
                            porosityAo2,
                            (int) ((key >>> 16) & 0xFFL));
            emitS0(word0, word1);
        }

        boolean isNeighborResident(int d) {
            return (residentCardinalMask & (1 << d)) != 0;
        }

        int sectionMaxSky() {
            if (cachedSectionMaxSky < 0) {
                cachedSectionMaxSky =
                        (snapshot != null && hasAuthoritativeSkyLight)
                                ? snapshot.maxSkyLightWithTopHalo()
                                : 0;
            }
            return cachedSectionMaxSky;
        }

        void emitS0(int word0, int word1) {
            if ((quadCount + 1) * 2 > scratch.quads.length) {
                scratch.quads = Arrays.copyOf(scratch.quads, scratch.quads.length * 2);
            }
            scratch.quads[quadCount * 2] = word0;
            scratch.quads[quadCount * 2 + 1] = word1;
            quadCount++;
        }

        int accumulateLight(
                MacroCellAggregator.MacroCellGridSoa grid,
                int idx,
                int d,
                int mx,
                int my,
                int mz,
                int dx,
                int dy,
                int dz,
                boolean isTop) {
            if (snapshot == null) {
                int sky =
                        grid.hasFaceSky4(idx, d)
                                ? grid.faceSky4(idx, d)
                                : Math.clamp(Math.round(grid.skyVis[idx] * 15.0f), 0, 15);
                int selfEmit = grid.emittedLight(idx) & 0xF;
                int blk =
                        grid.hasFaceBlk4(idx, d)
                                ? grid.faceBlk4(idx, d)
                                : Math.max(selfEmit, grid.haloBlkLight(idx) & 0xF);
                return (sky << 4) | blk;
            }
            int dropBlocks = integerDropBlocks(grid, idx);
            int x0 =
                    dx > 0
                            ? Math.min(16, (mx + 1) * cellDim)
                            : (dx < 0 ? Math.max(-1, mx * cellDim - 1) : mx * cellDim);
            int x1 = dx != 0 ? x0 : mx * cellDim + cellDim - 1;
            int y0 =
                    dy > 0
                            ? Math.clamp((my + 1) * cellDim - dropBlocks, -1, 16)
                            : (dy < 0 ? Math.max(-1, my * cellDim - 1) : my * cellDim);
            int y1 =
                    dy != 0
                            ? y0
                            : Math.max(y0, my * cellDim + Math.max(0, cellDim - 1 - dropBlocks));
            int z0 =
                    dz > 0
                            ? Math.min(16, (mz + 1) * cellDim)
                            : (dz < 0 ? Math.max(-1, mz * cellDim - 1) : mz * cellDim);
            int z1 = dz != 0 ? z0 : mz * cellDim + cellDim - 1;
            boolean exteriorHorizontal =
                    (dx > 0 && (mx + 1) * cellDim > 15)
                            || (dx < 0 && mx * cellDim - 1 < 0)
                            || (dz > 0 && (mz + 1) * cellDim > 15)
                            || (dz < 0 && mz * cellDim - 1 < 0);
            boolean unloadedNeighbor = exteriorHorizontal && !isNeighborResident(d);
            int sL = 0, bL = 0;
            boolean sampledValid = false;
            if (!unloadedNeighbor) {
                int sampled = sampleFaceSliceLight(x0, x1, y0, y1, z0, z1);
                if (sampled < 0 && dy > 0 && y0 < 16) {
                    sampled = sampleFaceSliceLight(x0, x1, y0 + 1, y0 + 1, z0, z1);
                }
                if (sampled >= 0) {
                    sL = (sampled >>> 4) & 0xF;
                    bL = sampled & 0xF;
                    sampledValid = true;
                } else if (dy == 0 && grid.isFluid(idx)) {
                    sL = Math.max(sL, grid.exposedWaterTopSky(idx));
                }
            }
            // Unloaded neighbor halos hold block=0 and packedLight=0x00, turning outer rim walls
            // pitch black.
            // Fall back to the interior boundary column and sunlit section ceiling while keeping
            // closed dark caves dark.
            if (unloadedNeighbor
                    || (dy == 0
                            && exteriorHorizontal
                            && sL == 0
                            && bL == 0
                            && sectionMaxSky() > 0)) {
                int sxMid =
                        dx > 0
                                ? (mx + 1) * cellDim
                                : (dx < 0 ? mx * cellDim - 1 : mx * cellDim + (cellDim >> 1));
                int syMid = my * cellDim + (cellDim >> 1);
                int szMid =
                        dz > 0
                                ? (mz + 1) * cellDim
                                : (dz < 0 ? mz * cellDim - 1 : mz * cellDim + (cellDim >> 1));
                int inX = Math.clamp(sxMid, 0, 15);
                int inZ = Math.clamp(szMid, 0, 15);
                int maxProbeY = Math.min(16, (my + 1) * cellDim);
                for (int iy = Math.max(0, syMid); iy <= maxProbeY; iy++) {
                    int colL = snapshot.packedLight(inX, iy, inZ);
                    sL = Math.max(sL, (colL >>> 4) & 0xF);
                    bL = Math.max(bL, colL & 0xF);
                }
                if (grid.isFluid(idx)) {
                    sL = Math.max(sL, grid.exposedWaterTopSky(idx));
                }
                if (sL == 0 && unloadedNeighbor && hasAuthoritativeSkyLight) {
                    int maxSky = sectionMaxSky();
                    if (maxSky > 0) {
                        boolean submerged =
                                !grid.isFluid(idx) && isSubmergedBelowFluid(grid, mx, my, mz);
                        if (submerged) {
                            sL = Math.max(sL, 2);
                        } else if (grid.isFluid(idx)
                                || !isBuriedOpaqueColumnToSectionTop(grid, mx, my, mz)) {
                            sL = Math.max(10, maxSky - 1);
                        }
                    }
                }
            }
            int selfEmit = grid.emittedLight(idx) & 0xF;
            int aboveFixtureEmit =
                    (isTop && grid.emissiveClusterCount(idx) > 0)
                            ? (grid.haloBlkLight(idx) & 0xF)
                            : 0;
            bL =
                    sampledValid
                            ? Math.max(bL, Math.max(selfEmit, aboveFixtureEmit))
                            : Math.max(bL, Math.max(selfEmit, grid.haloBlkLight(idx) & 0xF));
            if (isTop && grid.isFluid(idx)) {
                if (!sampledValid) {
                    sL = Math.max(sL, grid.exposedWaterTopSky(idx));
                }
                hasExposedWaterTop = true;
                maxWaterTopSky = Math.max(maxWaterTopSky, sL);
            }
            if (!(lodLevel == 1 && grid.isGlass(idx))) {
                int w = isTop ? 2 : 1;
                if (sL > 0) {
                    skySum += (long) sL * w;
                    skyWeight += w;
                }
                if (bL > 0) {
                    blkSum += (long) bL * w;
                    blkWeight += w;
                }
            }
            return (sL << 4) | bL;
        }

        private boolean isBuriedOpaqueColumnToSectionTop(
                MacroCellAggregator.MacroCellGridSoa grid, int mx, int my, int mz) {
            for (int y = my + 1; y < activeDim; y++) {
                int aboveIdx = grid.index(mx, y, mz);
                if (!grid.isSolid(aboveIdx)
                        || grid.isFluid(aboveIdx)
                        || grid.isGlass(aboveIdx)
                        || grid.isCanopy(aboveIdx)) {
                    return false;
                }
            }
            if (snapshot == null || descriptors == null) {
                return false;
            }
            int x0 = mx * cellDim;
            int z0 = mz * cellDim;
            for (int lz = z0; lz < z0 + cellDim; lz++) {
                int rowBase =
                        17 * VoxelSectionSnapshot.HALO_SLICE
                                + (lz + 1) * VoxelSectionSnapshot.HALO_DIM
                                + 1;
                for (int lx = x0; lx < x0 + cellDim; lx++) {
                    int topSid =
                            haloStates != null
                                    ? haloStates[rowBase + lx]
                                    : snapshot.blockStateId(lx, 16, lz);
                    if (topSid <= 0
                            || !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(
                                    descriptors.flags(topSid))) {
                        return false;
                    }
                }
            }
            return true;
        }

        private boolean isSubmergedBelowFluid(
                MacroCellAggregator.MacroCellGridSoa grid, int mx, int my, int mz) {
            for (int y = my + 1; y < activeDim; y++) {
                int aboveIdx = grid.index(mx, y, mz);
                if (grid.isFluid(aboveIdx)) {
                    return true;
                }
                if (!grid.isSolid(aboveIdx)) {
                    return false;
                }
            }
            if (snapshot != null && descriptors != null) {
                int lx = Math.clamp(mx * cellDim + (cellDim >>> 1), 0, 15);
                int lz = Math.clamp(mz * cellDim + (cellDim >>> 1), 0, 15);
                int topSid =
                        haloStates != null
                                ? haloStates[
                                        17 * VoxelSectionSnapshot.HALO_SLICE
                                                + (lz + 1) * VoxelSectionSnapshot.HALO_DIM
                                                + (lx + 1)]
                                : snapshot.blockStateId(lx, 16, lz);
                return topSid > 0 && BlockStateFlagBit.FLUID.isSet(descriptors.flags(topSid));
            }
            return false;
        }

        private int sampleFaceSliceLight(int x0, int x1, int y0, int y1, int z0, int z1) {
            int sSum = 0;
            int bSum = 0;
            int bMax = 0;
            int count = 0;
            int[] halo = this.haloStates;
            for (int ly = y0; ly <= y1; ly++) {
                int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
                for (int lz = z0; lz <= z1; lz++) {
                    int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                    for (int lx = x0; lx <= x1; lx++) {
                        int sid =
                                halo != null
                                        ? halo[rowBase + lx + 1]
                                        : snapshot.blockStateId(lx, ly, lz);
                        if (sid > 0
                                && descriptors != null
                                && BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(
                                        descriptors.flags(sid))) {
                            continue;
                        }
                        int packedL = snapshot.packedLight(lx, ly, lz);
                        if (descriptors == null && packedL == 0) {
                            continue;
                        }
                        sSum += (packedL >>> 4) & 0xF;
                        int blk = packedL & 0xF;
                        bSum += blk;
                        if (blk > bMax) {
                            bMax = blk;
                        }
                        count++;
                    }
                }
            }
            if (count == 0) {
                return -1;
            }
            int sL = Math.clamp((sSum + (count >> 1)) / count, 0, 15);
            int bAvg = Math.clamp((bSum + (count >> 1)) / count, 0, 15);
            int bL = bMax > 2 ? Math.max(bAvg, bMax - 1) : bAvg;
            return (sL << 4) | bL;
        }

        byte resolveUniformLight(int maxEmit, int maxHalo) {
            int maxBlkFloor = Math.max(maxEmit & 0xF, maxHalo & 0xF);
            if (snapshot == null) {
                int blk =
                        blkWeight > 0L
                                ? Math.clamp((int) Math.round((double) blkSum / blkWeight), 0, 15)
                                : maxBlkFloor;
                return (byte) (0xF0 | (Math.max(blk, maxBlkFloor) & 0xF));
            }
            int sky =
                    skyWeight > 0L
                            ? Math.clamp((int) Math.round((double) skySum / skyWeight), 1, 15)
                            : 0;
            if ((lodLevel >= 1 || skyWeight == 0L) && hasExposedWaterTop) {
                sky = Math.max(sky, maxWaterTopSky);
            }
            if (sky == 0 && skyWeight == 0L && hasAuthoritativeSkyLight) {
                sky = sectionMaxSky();
            }
            int blk =
                    blkWeight > 0L
                            ? Math.clamp((int) Math.round((double) blkSum / blkWeight), 0, 15)
                            : 0;
            return (byte) ((sky << 4) | (Math.max(blk, maxBlkFloor) & 0xF));
        }
    }

    private static int coordX(int d, int s, int u, int v) {
        return d < 2 ? s : u;
    }

    private static int coordY(int d, int s, int u, int v) {
        return (d == 2 || d == 3) ? s : v;
    }

    private static int coordZ(int d, int s, int u, int v) {
        return d < 2 ? u : ((d == 2 || d == 3) ? v : s);
    }

    private static long packS0Key(
            int matId,
            int biomeIdx,
            int ao,
            boolean tint,
            boolean flora,
            int drop4,
            boolean fluidInset,
            int sampledLight) {
        return (1L << 40)
                | (fluidInset ? KEY_MACRO_FLUID_INSET : 0L)
                | (matId & 0xFFFFL)
                | ((biomeIdx & 0xFFL) << 16)
                | ((ao & 3L) << 24)
                | (tint ? (1L << 26) : 0L)
                | (flora ? (1L << 27) : 0L)
                | ((drop4 & 0xFL) << 28)
                | ((sampledLight & 0xFFL) << 32);
    }
}
