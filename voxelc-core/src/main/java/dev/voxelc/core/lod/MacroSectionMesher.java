package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.Objects;

/**
 * Full-level {@code LOD 1..3} greedy macro-section mesher operating directly on flat primitive
 * {@link MacroCellAggregator.MacroCellGridSoa} with thread-local scratch buffers (zero per-cell
 * boxing, canonical 6-direction Stream-0 {@link QuadData} quads + {@code LOD 1} Stream-1 translucent
 * water/glass sheets).
 */
public final class MacroSectionMesher {

    private static final int[] DIR_DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DIR_DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DIR_DZ = {0, 0, 0, 0, 1, -1};
    private static final QuadDirection[] ALL_DIRS = QuadDirection.values();

    private static final ThreadLocal<MesherScratch> SCRATCH = ThreadLocal.withInitial(MesherScratch::new);

    private static final class MesherScratch {
        final long[] s0Mask = new long[256];
        final long[] s1Mask = new long[256];
        final float[] uvScratch = new float[4];
        int[] quads = new int[512];
    }

    private MacroSectionMesher() {
    }

    /** Emits greedy Stream-0 quads from a pre-populated {@code 16×16×16} macro grid (unit tests). */
    public static MacroVoxelDownsampler.DownsampledSection emitMacroQuads(
            int lodLevel, MacroVoxelDownsampler.MacroCell[] cells16x16x16) {
        Objects.requireNonNull(cells16x16x16, "cells16x16x16");
        if (cells16x16x16.length != 4096) {
            throw new IllegalArgumentException("Expected 4096 macro cells, got " + cells16x16x16.length);
        }
        int lod = Math.clamp(lodLevel, 1, 3);
        MacroCellAggregator.MacroCellGridSoa soa = new MacroCellAggregator.MacroCellGridSoa(4096);
        soa.reset(lod, 16, 1 << lod);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    MacroVoxelDownsampler.MacroCell c = cells16x16x16[(y << 8) | (z << 4) | x];
                    if (c == null) {
                        continue;
                    }
                    int f = (c.solid() ? MacroCellAggregator.FLAG_SOLID : 0)
                            | (c.topBiomeTinted() ? MacroCellAggregator.FLAG_TOP_TINTED : 0)
                            | (c.sideBiomeTinted() ? MacroCellAggregator.FLAG_SIDE_TINTED : 0)
                            | (c.floraSplatted() ? MacroCellAggregator.FLAG_FLORA_SPLATTED : 0)
                            | (c.isFluid() ? MacroCellAggregator.FLAG_FLUID : 0)
                            | (c.isTranslucentFluid() ? MacroCellAggregator.FLAG_TRANSLUCENT_FLUID : 0)
                            | (c.isGlass() ? MacroCellAggregator.FLAG_GLASS : 0);
                    soa.setCell(soa.index(x, y, z), f, c.materialId(), c.sideMaterialId(),
                            c.topArgb(), c.sideArgb(), c.volumeAlbedoArgb(), c.porosityAo(), c.emittedLight(),
                            c.topDrop4(), 0, c.opacity(), c.skyVis(), 0f, 0f);
                }
            }
        }
        return emitMacroSectionSoa(lod, soa, null, null, null);
    }

    static MacroVoxelDownsampler.DownsampledSection emitMacroSectionSoa(
            int lodLevel, MacroCellAggregator.MacroCellGridSoa grid,
            VoxelSectionSnapshot snapshot, BlockStateDescriptorTable descriptors,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        Objects.requireNonNull(grid, "grid");
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        int[] paletteCount = {1};
        int maxEmit = grid.maxEmittedLight;

        MesherScratch scratch = SCRATCH.get();
        EmitState state = new EmitState(
                lodLevel, grid.cellsPerAxis, grid.cellDim, snapshot, descriptors, uvLookup, scratch);
        long[] s0Mask = scratch.s0Mask;
        long[] s1Mask = (lodLevel == 1) ? scratch.s1Mask : null;
        for (int d = 0; d < 6; d++) {
            emitDirectionSlices(state, grid, d, palette, paletteCount, s0Mask, s1Mask);
        }

        byte uniformLight = state.resolveUniformLight(maxEmit);
        Stream1QuadList generalQuads = state.stream1Builder != null
                ? state.stream1Builder.build() : Stream1QuadList.EMPTY;
        return new MacroVoxelDownsampler.DownsampledSection(
                lodLevel, Arrays.copyOf(scratch.quads, state.quadCount * 2), state.quadCount,
                palette, paletteCount[0], maxEmit, uniformLight, grid.visibilityMask, generalQuads);
    }

    private static void emitDirectionSlices(
            EmitState st, MacroCellAggregator.MacroCellGridSoa grid, int d,
            int[] palette, int[] paletteCount, long[] s0Mask, long[] s1Mask) {
        QuadDirection dir = ALL_DIRS[d];
        boolean isTop = dir == QuadDirection.UP, isBottom = dir == QuadDirection.DOWN;
        int dim = st.activeDim, sliceLen = dim * dim, dx = DIR_DX[d], dy = DIR_DY[d], dz = DIR_DZ[d];
        for (int slice = 0; slice < dim; slice++) {
            Arrays.fill(s0Mask, 0, sliceLen, 0L);
            if (s1Mask != null) {
                Arrays.fill(s1Mask, 0, sliceLen, 0L);
            }
            boolean anyS0 = false, anyS1 = false;
            for (int v = 0; v < dim; v++) {
                for (int u = 0; u < dim; u++) {
                    int x = coordX(d, slice, u, v), y = coordY(d, slice, u, v), z = coordZ(d, slice, u, v);
                    int idx = grid.index(x, y, z);
                    if (!grid.isSolid(idx) || isFaceOccluded(st, grid, idx, d, x, y, z, dx, dy, dz)) {
                        continue;
                    }
                    int sampledLight = st.accumulateLight(grid, idx, d, x, y, z, dx, dy, dz, isTop);
                    boolean routeStream1 = st.lodLevel == 1
                            && (grid.isTranslucentFluid(idx) || grid.isGlass(idx));
                    int matId = isTop ? grid.topMat[idx] : grid.sideMat[idx];
                    int faceArgb = isTop ? grid.topArgb[idx] : grid.sideArgb[idx];
                    int drop4 = grid.topDrop4(idx);
                    if (routeStream1 && s1Mask != null) {
                        s1Mask[v * dim + u] = packS1Key(matId, drop4, grid.isFluid(idx), faceArgb, sampledLight);
                        anyS1 = true;
                    } else {
                        boolean biomeTint = isTop ? grid.isTopTinted(idx) : (!isBottom && grid.isSideTinted(idx));
                        int biomeIdx = biomeTint ? internColor(palette, paletteCount, faceArgb) : 0;
                        s0Mask[v * dim + u] = packS0Key(matId, biomeIdx, grid.porosityAo(idx),
                                biomeTint, isTop && grid.isFloraSplatted(idx), drop4, sampledLight);
                        anyS0 = true;
                    }
                }
            }
            if (anyS0) {
                if ((dx != 0 || dz != 0) && isOuterBoundarySlice(d, slice, dim) && st.isNeighborResident(d)) {
                    emitCliffAndShoreSkirts(st, grid, d, slice, dx, dy, dz, s0Mask);
                }
                greedyEmitStream0(st, dir, d, slice, s0Mask);
            }
            if (anyS1 && s1Mask != null) {
                greedyEmitStream1(st, dir, d, slice, s1Mask);
            }
        }
    }

    private static void greedyEmitStream0(EmitState st, QuadDirection dir, int d, int slice, long[] mask) {
        int dim = st.activeDim;
        for (int v = 0; v < dim; v++) {
            for (int u = 0; u < dim; u++) {
                long key = mask[v * dim + u];
                if (key == 0L) {
                    continue;
                }
                int wh = scanAndClearRect(mask, dim, u, v, key);
                int w = wh >>> 8, h = wh & 0xFF;
                int porosityAo2 = (int) ((key >>> 24) & 3L);
                int sampledLight = (int) ((key >>> 32) & 0xFFL);
                int word0 = QuadData.packWord0Raw(
                        coordX(d, slice, u, v), coordY(d, slice, u, v), coordZ(d, slice, u, v),
                        w, h, dir.dir(), sampledLight, ((key >>> 26) & 1L) != 0L);
                int word1 = QuadData.packWord1Raw(
                        (int) (key & 0xFFFFL), false, ((key >>> 27) & 1L) != 0L,
                        (int) ((key >>> 28) & 0xFL), porosityAo2, (int) ((key >>> 16) & 0xFFL));
                st.emitS0(word0, word1);
            }
        }
    }

    private static void greedyEmitStream1(EmitState st, QuadDirection dir, int d, int slice, long[] mask) {
        int dim = st.activeDim;
        float[] uv = st.scratch.uvScratch;
        for (int v = 0; v < dim; v++) {
            for (int u = 0; u < dim; u++) {
                long key = mask[v * dim + u];
                if (key == 0L) {
                    continue;
                }
                int wh = scanAndClearRect(mask, dim, u, v, key);
                int w = wh >>> 8, h = wh & 0xFF;
                int matId = (int) (key & 0xFFFFL);
                int drop4 = (int) ((key >>> 16) & 0xFL);
                boolean isFluid = ((key >>> 20) & 1L) != 0L;
                int rgb24 = (int) ((key >>> 21) & 0xFFFFFFL);
                int lightByte = (int) ((key >>> 45) & 0xFFL);
                if (st.uvLookup == null || !st.uvLookup.resolveAtlasUv(matId, uv)) {
                    uv[0] = 0f;
                    uv[1] = 0f;
                    uv[2] = 1f;
                    uv[3] = 1f;
                }
                st.emitS1(buildStream1Quad(dir, coordX(d, slice, u, v), coordY(d, slice, u, v),
                        coordZ(d, slice, u, v), w, h, st.cellDim, drop4, isFluid, rgb24, lightByte, uv));
            }
        }
    }

    private static int scanAndClearRect(long[] mask, int dim, int u, int v, long key) {
        int w = 1;
        while (u + w < dim && mask[v * dim + u + w] == key) {
            w++;
        }
        int h = 1;
        outer:
        while (v + h < dim) {
            for (int du = 0; du < w; du++) {
                if (mask[(v + h) * dim + u + du] != key) {
                    break outer;
                }
            }
            h++;
        }
        for (int dv = 0; dv < h; dv++) {
            Arrays.fill(mask, (v + dv) * dim + u, (v + dv) * dim + u + w, 0L);
        }
        return (w << 8) | h;
    }

    private static GeneralQuadLayout.GeneralQuad buildStream1Quad(
            QuadDirection dir, int cx, int cy, int cz, int w, int h, int cellDim,
            int drop4, boolean isFluid, int rgb24, int lightByte, float[] uv) {
        float ox = cx * cellDim, oy = cy * cellDim, oz = cz * cellDim;
        float wu = w * cellDim, hv = h * cellDim;
        float drop = (drop4 & 7) + ((drop4 & 8) != 0 ? 0.125f : 0.0f);
        float u0 = uv[0], v0 = uv[1], du = uv[2] - uv[0], dv = uv[3] - uv[1];
        float px = ox, py = oy, pz = oz, eux = 0, euy = 0, euz = 0, evx = 0, evy = 0, evz = 0;
        float uo = u0, vo = v0, uau = du, uav = 0, vau = 0, vav = dv;
        int tileU = Math.max(1, Math.round(wu)), tileV = Math.max(1, Math.round(hv));
        float spanY = Math.max(0.125f, hv - drop);
        switch (dir) {
            case UP -> { py = oy + cellDim - drop; euz = hv; evx = wu; uau = 0; uav = dv; vau = du; vav = 0;
                tileU = Math.max(1, Math.round(hv)); tileV = Math.max(1, Math.round(wu)); }
            case DOWN -> { eux = wu; evz = hv; }
            case EAST -> { px = ox + cellDim; pz = oz + wu; euz = -wu; evy = spanY; vo = uv[3]; vav = -dv;
                tileV = Math.max(1, Math.round(spanY)); }
            case WEST -> { euz = wu; evy = spanY; vo = uv[3]; vav = -dv; tileV = Math.max(1, Math.round(spanY)); }
            case SOUTH -> { pz = oz + cellDim; eux = wu; evy = spanY; vo = uv[3]; vav = -dv;
                tileV = Math.max(1, Math.round(spanY)); }
            case NORTH -> { px = ox + wu; eux = -wu; evy = spanY; vo = uv[3]; vav = -dv;
                tileV = Math.max(1, Math.round(spanY)); }
        }
        int packedRgba = 0xFF000000 | ((rgb24 & 0xFF) << 16) | (rgb24 & 0xFF00) | ((rgb24 >>> 16) & 0xFF);
        int meta = GeneralQuadLayout.packMeta(GeneralQuadLayout.LAYER_TRANSLUCENT, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                isFluid && dir == QuadDirection.UP, false, false, false, dir.dir(), false, false, false, 0);
        int sky = (lightByte >>> 4) & 0xF;
        int blk = lightByte & 0xF;
        int packedLight = (sky << 8) | blk;
        int tileSpan = (Math.min(255, tileU) & 0xFF) | ((Math.min(255, tileV) & 0xFF) << 8);
        return new GeneralQuadLayout.GeneralQuad(px, py, pz, meta, eux, euy, euz, packedRgba,
                evx, evy, evz, packedLight, uo, vo, uau, uav, vau, vav, tileSpan, 0);
    }

    private static boolean isFaceOccluded(
            EmitState st, MacroCellAggregator.MacroCellGridSoa grid, int selfIdx,
            int dir, int x, int y, int z, int dx, int dy, int dz) {
        int selfDrop = grid.topDrop4(selfIdx) & 7;
        if (dy > 0 && selfDrop > 0) {
            return false;
        }
        int nx = x + dx, ny = y + dy, nz = z + dz;
        boolean selfFluid = grid.isFluid(selfIdx);
        boolean selfTransFluid = grid.isTranslucentFluid(selfIdx);
        boolean selfGlass = grid.isGlass(selfIdx);
        boolean selfTrans = (st.lodLevel == 1 || st.topHaloHasFluid) && (selfTransFluid || selfGlass);
        if (nx >= 0 && nx < st.activeDim && ny >= 0 && ny < st.activeDim && nz >= 0 && nz < st.activeDim) {
            int nbIdx = grid.index(nx, ny, nz);
            if (!grid.isSolid(nbIdx)) {
                return false;
            }
            int nbDrop4 = grid.topDrop4(nbIdx);
            int nbDrop = nbDrop4 & 7;
            if (dy == 0 && (nbDrop > selfDrop || (!selfFluid && (nbDrop4 & 8) != 0))) {
                return false;
            }
            if (dy < 0 && nbDrop > 0) {
                return false;
            }
            boolean nbTransFluid = grid.isTranslucentFluid(nbIdx);
            boolean nbGlass = grid.isGlass(nbIdx);
            boolean nbTrans = (st.lodLevel == 1 || st.topHaloHasFluid) && (nbTransFluid || nbGlass);
            return selfTrans
                    ? (!nbTrans || (selfTransFluid == nbTransFluid && selfGlass == nbGlass))
                    : !nbTrans;
        }
        if (st.snapshot == null || st.descriptors == null) {
            return false;
        }
        return isHaloOccluded(st.snapshot, st.descriptors, selfFluid, selfGlass,
                selfDrop, x, y, z, dx, dy, dz, st.cellDim);
    }

    private static boolean isOuterBoundarySlice(int d, int slice, int dim) {
        return switch (d) {
            case 0, 4 -> slice == dim - 1;
            case 1, 5 -> slice == 0;
            default -> false;
        };
    }

    private static void emitCliffAndShoreSkirts(
            EmitState st, MacroCellAggregator.MacroCellGridSoa grid, int d, int slice,
            int dx, int dy, int dz, long[] s0Mask) {
        int dim = st.activeDim;
        for (int v = 1; v < dim; v++) {
            for (int u = 0; u < dim; u++) {
                long key = s0Mask[v * dim + u];
                if (key == 0L || s0Mask[(v - 1) * dim + u] != 0L) {
                    continue;
                }
                int x = coordX(d, slice, u, v), z = coordZ(d, slice, u, v);
                int topIdx = grid.index(x, v, z);
                if (!grid.isTerrainSolid(topIdx)) {
                    continue;
                }
                boolean topExposed = (v == dim - 1);
                if (!topExposed) {
                    int aboveIdx = grid.index(x, v + 1, z);
                    topExposed = !grid.isSolid(aboveIdx) || grid.isFluid(aboveIdx);
                }
                if (!topExposed) {
                    continue;
                }
                int belowIdx = grid.index(x, v - 1, z);
                if (grid.isTerrainSolid(belowIdx)) {
                    continue;
                }
                if (st.snapshot != null && st.descriptors != null
                        && isHaloOccluded(st.snapshot, st.descriptors, false, false, 0, x, v - 1, z, dx, dy, dz, st.cellDim)) {
                    continue;
                }
                // Clear topDrop4 (bits [31:28]) and floraSplat (bit 27) while keeping sampledLight [39:32] and sentinel bit 40.
                s0Mask[(v - 1) * dim + u] = key & ~0x0000_0000_F800_0000L;
            }
        }
    }

    private static boolean isHaloOccluded(
            VoxelSectionSnapshot snap, BlockStateDescriptorTable desc, boolean selfFluid, boolean selfGlass,
            int topDrop3, int mx, int my, int mz, int dx, int dy, int dz, int cellDim) {
        int x0 = dx > 0 ? 16 : (dx < 0 ? -1 : mx * cellDim), x1 = dx != 0 ? x0 : mx * cellDim + cellDim - 1;
        int y0 = dy > 0 ? 16 : (dy < 0 ? -1 : my * cellDim);
        int y1 = dy != 0 ? y0 : Math.max(y0, my * cellDim + cellDim - 1 - topDrop3);
        int z0 = dz > 0 ? 16 : (dz < 0 ? -1 : mz * cellDim), z1 = dz != 0 ? z0 : mz * cellDim + cellDim - 1;
        for (int ly = y0; ly <= y1; ly++) {
            for (int lz = z0; lz <= z1; lz++) {
                for (int lx = x0; lx <= x1; lx++) {
                    int sid = snap.blockStateId(lx, ly, lz);
                    if (sid <= 0) {
                        return false;
                    }
                    int flags = desc.flags(sid);
                    boolean occ = BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                            || (selfFluid && BlockStateFlagBit.FLUID.isSet(flags))
                            || (selfGlass && BlockStateFlagBit.GLASS_SHELL.isSet(flags));
                    if (!occ) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static final class EmitState {
        final int lodLevel, activeDim, cellDim;
        final VoxelSectionSnapshot snapshot;
        final BlockStateDescriptorTable descriptors;
        final MacroVoxelDownsampler.MaterialUvLookup uvLookup;
        final MesherScratch scratch;
        int quadCount;
        Stream1QuadList.Builder stream1Builder;
        final int residentCardinalMask;
        final boolean hasAuthoritativeSkyLight;
        final boolean topHaloHasFluid;
        int cachedSectionMaxSky = -1;
        long skySum, skyWeight, blkSum, blkWeight;
        boolean hasExposedWaterTop;
        int maxWaterTopSky;

        EmitState(int lodLevel, int activeDim, int cellDim, VoxelSectionSnapshot snapshot,
                  BlockStateDescriptorTable descriptors, MacroVoxelDownsampler.MaterialUvLookup uvLookup,
                  MesherScratch scratch) {
            this.lodLevel = lodLevel;
            this.activeDim = activeDim;
            this.cellDim = cellDim;
            this.snapshot = snapshot;
            this.descriptors = descriptors;
            this.uvLookup = uvLookup;
            this.scratch = scratch;
            this.residentCardinalMask = snapshot != null ? snapshot.residentCardinalMask() : 0x3F;
            this.hasAuthoritativeSkyLight = snapshot != null && snapshot.hasAuthoritativeSkyLight();
            this.topHaloHasFluid = lodLevel >= 2 && hasTopHaloFluid(snapshot, descriptors);
        }

        private static boolean hasTopHaloFluid(VoxelSectionSnapshot snap, BlockStateDescriptorTable desc) {
            if (snap == null || desc == null) {
                return false;
            }
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int sid = snap.blockStateId(lx, 16, lz);
                    if (sid > 0 && BlockStateFlagBit.FLUID.isSet(desc.flags(sid))) {
                        return true;
                    }
                }
            }
            return false;
        }

        boolean isNeighborResident(int d) {
            return (residentCardinalMask & (1 << d)) != 0;
        }

        int sectionMaxSky() {
            if (cachedSectionMaxSky < 0) {
                cachedSectionMaxSky = (snapshot != null && hasAuthoritativeSkyLight)
                        ? snapshot.maxSkyLightWithTopHalo() : 0;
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

        void emitS1(GeneralQuadLayout.GeneralQuad q) {
            if (stream1Builder == null) {
                stream1Builder = Stream1QuadList.builder();
            }
            stream1Builder.add(q, StaticGeneralLodSidecarLayout.EMPTY);
        }

        int accumulateLight(MacroCellAggregator.MacroCellGridSoa grid, int idx, int d,
                            int mx, int my, int mz, int dx, int dy, int dz, boolean isTop) {
            if (snapshot == null) {
                return 0xF0;
            }
            int half = cellDim >> 1;
            int sx = dx > 0 ? (mx + 1) * cellDim : (dx < 0 ? mx * cellDim - 1 : mx * cellDim + half);
            int sy = dy > 0 ? (my + 1) * cellDim - (grid.topDrop4(idx) & 7)
                    : (dy < 0 ? my * cellDim - 1 : my * cellDim + half);
            int sz = dz > 0 ? (mz + 1) * cellDim : (dz < 0 ? mz * cellDim - 1 : mz * cellDim + half);
            int clx = Math.clamp(sx, -1, 16);
            int cly = Math.clamp(sy, -1, 16);
            int clz = Math.clamp(sz, -1, 16);
            boolean exteriorHorizontal = sx < 0 || sx > 15 || sz < 0 || sz > 15;
            boolean unloadedNeighbor = exteriorHorizontal && !isNeighborResident(d);
            int sL = 0, bL = 0;
            if (!unloadedNeighbor) {
                int packedL = snapshot.packedLight(clx, cly, clz);
                sL = (packedL >>> 4) & 0xF;
                bL = packedL & 0xF;
                if (dy == 0 && sL == 0 && bL == 0) {
                    int syTop = Math.clamp(my * cellDim + Math.max(0, cellDim - 1 - (grid.topDrop4(idx) & 7)), -1, 16);
                    if (syTop != cly) {
                        int topPackedL = snapshot.packedLight(clx, syTop, clz);
                        sL = (topPackedL >>> 4) & 0xF;
                        bL = topPackedL & 0xF;
                    }
                    if (sL == 0 && bL == 0 && grid.isFluid(idx)) {
                        sL = Math.max(sL, grid.exposedWaterTopSky(idx));
                    }
                }
            }
            // Unloaded neighbor halos hold block=0 and packedLight=0x00, turning outer rim walls pitch black.
            // Fall back to the interior boundary column and sunlit section ceiling while keeping closed dark caves dark.
            if (unloadedNeighbor || (dy == 0 && exteriorHorizontal && sL == 0 && bL == 0 && sectionMaxSky() > 0)) {
                int inX = Math.clamp(sx, 0, 15);
                int inZ = Math.clamp(sz, 0, 15);
                int maxProbeY = Math.min(16, (my + 1) * cellDim);
                for (int iy = Math.max(0, sy); iy <= maxProbeY; iy++) {
                    int colL = snapshot.packedLight(inX, iy, inZ);
                    sL = Math.max(sL, (colL >>> 4) & 0xF);
                    bL = Math.max(bL, colL & 0xF);
                }
                if (grid.isFluid(idx)) {
                    sL = Math.max(sL, grid.exposedWaterTopSky(idx));
                }
                if (sL == 0 && unloadedNeighbor && hasAuthoritativeSkyLight) {
                    int maxSky = sectionMaxSky();
                    sL = maxSky > 0 ? Math.max(10, maxSky - 1) : 10;
                }
            }
            bL = Math.max(bL, grid.emittedLight(idx));
            if (isTop && grid.isFluid(idx)) {
                int aboveSky = (snapshot.packedLight(
                        clx, Math.clamp(sy + 1, -1, 16), clz) >>> 4) & 0xF;
                sL = Math.max(sL, Math.max(aboveSky, grid.exposedWaterTopSky(idx)));
                hasExposedWaterTop = true;
                maxWaterTopSky = Math.max(maxWaterTopSky, sL);
            }
            if (!(lodLevel == 1 && (grid.isTranslucentFluid(idx) || grid.isGlass(idx)))) {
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

        byte resolveUniformLight(int maxEmit) {
            if (snapshot == null) {
                return (byte) (0xF0 | (maxEmit & 0xF));
            }
            int sky = skyWeight > 0L ? Math.clamp((int) Math.round((double) skySum / skyWeight), 1, 15) : 0;
            if ((lodLevel >= 2 || skyWeight == 0L) && hasExposedWaterTop) {
                sky = Math.max(sky, maxWaterTopSky);
            }
            int blk = blkWeight > 0L ? Math.clamp((int) Math.round((double) blkSum / blkWeight), 0, 15) : 0;
            return (byte) ((sky << 4) | (Math.max(blk, maxEmit & 0xF) & 0xF));
        }
    }

    private static int coordX(int d, int s, int u, int v) { return d < 2 ? s : u; }
    private static int coordY(int d, int s, int u, int v) { return (d == 2 || d == 3) ? s : v; }
    private static int coordZ(int d, int s, int u, int v) { return d < 2 ? u : ((d == 2 || d == 3) ? v : s); }

    private static long packS0Key(
            int matId, int biomeIdx, int ao, boolean tint, boolean flora, int drop4, int sampledLight) {
        return (1L << 40) | (matId & 0xFFFFL) | ((biomeIdx & 0xFFL) << 16) | ((ao & 3L) << 24)
                | (tint ? (1L << 26) : 0L) | (flora ? (1L << 27) : 0L) | ((drop4 & 0xFL) << 28)
                | ((sampledLight & 0xFFL) << 32);
    }

    private static long packS1Key(int matId, int drop4, boolean fluid, int argb, int lightByte) {
        return (1L << 53) | (matId & 0xFFFFL) | ((drop4 & 0xFL) << 16) | (fluid ? (1L << 20) : 0L)
                | ((argb & 0xFFFFFFL) << 21) | ((lightByte & 0xFFL) << 45);
    }

    private static int internColor(int[] palette, int[] countBox, int argb) {
        int count = countBox[0];
        for (int i = 0; i < count; i++) {
            if (palette[i] == argb) {
                return i;
            }
        }
        if (count < palette.length) {
            palette[count] = argb;
            countBox[0] = count + 1;
            return count;
        }
        return count - 1;
    }
}
