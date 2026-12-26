package dev.voxelc.adapter.world;

import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;

/**
 * Direct nibble-array light halo packer extracted from {@link CowSectionSnapshot}.
 *
 * <p>Eliminates per-voxel {@link DataLayer#get(int, int, int)} virtual/method calls and per-voxel
 * {@code Long2ObjectOpenHashMap.get()} edge lookups on the Render Thread by:
 *
 * <ul>
 *   <li>Short-circuiting all homogenous {@link DataLayer}s via {@link
 *       DataLayer#isDefinitelyHomogenous()} with zero {@code byte[2048]} allocation;
 *   <li>Unpacking vanilla/ScalableLux {@code DataLayer} backing {@code byte[2048]} arrays two
 *       nibbles per byte load ({@code lx = 0..15} rows) when {@code dl.getClass() ==
 *       DataLayer.class};
 *   <li>Caching 16-voxel edge {@link DataLayer}s in {@link FrameLightLayerCache} instead of issuing
 *       32 hash lookups per edge.
 * </ul>
 */
final class CowSectionLightHaloPacker {

    private CowSectionLightHaloPacker() {}

    static DataLayer getSkyLayerCached(
            FrameLightLayerCache lightCache,
            LayerLightEventListener skyListener,
            int cx,
            int sy,
            int cz) {
        return lightCache != null
                ? lightCache.getSkyLayerFast(skyListener, cx, sy, cz)
                : FrameLightLayerCache.getSkyLayer(skyListener, cx, sy, cz);
    }

    static DataLayer getBlockLayerCached(
            FrameLightLayerCache lightCache,
            LayerLightEventListener blockListener,
            int cx,
            int sy,
            int cz) {
        return lightCache != null
                ? lightCache.getBlockLayerFast(blockListener, cx, sy, cz)
                : FrameLightLayerCache.getBlockLayer(blockListener, cx, sy, cz);
    }

    static DataLayer findSkyLayerAbove(
            FrameLightLayerCache lightCache,
            LayerLightEventListener skyListener,
            int ncx,
            int nsy,
            int ncz,
            int maxSectionY) {
        int searchTop = Math.max(nsy, maxSectionY + 1);
        for (int upY = nsy + 1; upY <= searchTop; upY++) {
            DataLayer above = getSkyLayerCached(lightCache, skyListener, ncx, upY, ncz);
            if (above != null) {
                return above;
            }
        }
        return null;
    }

    static boolean isColumnLightReady(
            boolean hasSkyLight,
            boolean lightOnInColumn,
            int minSectionY,
            int maxSectionY,
            int topNonAirSy,
            boolean hasOccludingBlocks,
            IntFunction<DataLayer> skyLayerAtSy) {
        if (!lightOnInColumn) {
            return false;
        }
        if (!hasSkyLight || skyLayerAtSy == null) {
            return true;
        }
        int probeSy =
                topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                        ? minSectionY
                        : (topNonAirSy + 1);
        if (probeSy <= maxSectionY) {
            DataLayer skyAbove = skyLayerAtSy.apply(probeSy);
            if (skyAbove != null && skyAbove.isDefinitelyFilledWith(0)) {
                return false;
            }
        }
        if (topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                || !hasOccludingBlocks) {
            return true;
        }
        // ScalableLux race guard: lightOnInColumn can return true while all skyNibbles are still
        // INIT_STATE_NULL (getDataLayerData == null). Any column containing occluding terrain
        // blocks
        // MUST expose at least one non-null sky DataLayer in [minSectionY .. topNonAirSy] once lit.
        int topClamped = Math.min(topNonAirSy, maxSectionY);
        for (int sy = topClamped; sy >= minSectionY; sy--) {
            if (skyLayerAtSy.apply(sy) != null) {
                return true;
            }
        }
        return false;
    }

    static boolean hasUnlitSubterraneanFullSky(
            List<VclodCodec.RegionEntry> occupiedBottomUp, int levelMinSecY) {
        if (occupiedBottomUp == null || occupiedBottomUp.isEmpty()) {
            return false;
        }
        int opaqueSectionsAbove = 0;
        int fullOpaqueCapsAbove = 0;
        VclodCodec.RegionEntry floorEntry = null;
        for (int i = 0; i < occupiedBottomUp.size(); i++) {
            VclodCodec.RegionEntry e = occupiedBottomUp.get(i);
            int sy = PackedNodeKey.ny(e.sectionKey());
            if (sy == levelMinSecY) {
                floorEntry = e;
            } else if (sy > levelMinSecY && e.octantFullOpaque8() != 0) {
                opaqueSectionsAbove++;
                if ((e.octantFullOpaque8() & 0xFF) == 0xFF) {
                    fullOpaqueCapsAbove++;
                }
            }
        }
        if (floorEntry == null || opaqueSectionsAbove < 2) {
            return false;
        }
        int[] vq = floorEntry.packedVoxelQuads();
        int downCount = 0;
        int downSky15 = 0;
        int otherCount = 0;
        int otherSky15 = 0;
        for (int i = 0; i + 1 < vq.length; i += 2) {
            int w0 = vq[i];
            int dir = (w0 >>> 20) & 7;
            int y = (w0 >>> 4) & 0xF;
            boolean isFullSky = QuadData.unpackMacroSky4(w0) == 15;
            if (dir == 3 && y == 0) {
                downCount++;
                if (isFullSky) {
                    downSky15++;
                }
            } else {
                otherCount++;
                if (isFullSky) {
                    otherSky15++;
                }
            }
        }
        if (downCount > 0 && downSky15 * 2 >= downCount) {
            return true;
        }
        // Under >= 2 full 16^3 solid-opaque caps, sky=15 on subterranean sides/cave ceilings at
        // minSecY is
        // physically impossible and indicates detached-chunk or ScalableLux unlit-column sky
        // poisoning.
        return fullOpaqueCapsAbove >= 2 && otherCount > 0 && otherSky15 * 2 >= otherCount;
    }

    /**
     * Detects ScalableLux {@code SWMRNibbleArray.INIT_STATE_HIDDEN (3)} dark sections where {@code
     * getDataLayerData(pos)} returns {@code null} (matching vanilla upward-extrusion sentinel)
     * while {@code getLightValue(pos)} returns {@code 0}.
     */
    private static boolean isNullSkyLayerHiddenZero(
            LayerLightEventListener skyListener,
            DataLayer carriedSkyDl,
            int carriedUniformSky,
            int ncx,
            int nsy,
            int ncz,
            BlockPos.MutableBlockPos scratchPos) {
        if (skyListener == null) {
            return false;
        }
        int probeX = 8;
        int probeZ = 8;
        if (carriedSkyDl != null) {
            if (carriedSkyDl.isDefinitelyFilledWith(0)) {
                return false;
            }
            if ((carriedSkyDl.get(8, 0, 8) & 0xF) == 0) {
                boolean foundLit = false;
                outer:
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        if ((carriedSkyDl.get(lx, 0, lz) & 0xF) > 0) {
                            probeX = lx;
                            probeZ = lz;
                            foundLit = true;
                            break outer;
                        }
                    }
                }
                if (!foundLit) {
                    return false;
                }
            }
        } else if (carriedUniformSky == 0) {
            return false;
        }
        BlockPos.MutableBlockPos pos =
                scratchPos != null ? scratchPos : new BlockPos.MutableBlockPos();
        pos.set((ncx << 4) + probeX, (nsy << 4) + 15, (ncz << 4) + probeZ);
        return (skyListener.getLightValue(pos) & 0xF) == 0;
    }

    static void packNeighborLightIntoHalo(
            FrameLightLayerCache lightCache,
            LayerLightEventListener skyListener,
            LayerLightEventListener blockListener,
            boolean hasSkyLight,
            int ncx,
            int nsy,
            int ncz,
            int minSectionY,
            int maxSectionY,
            int dx,
            int dy,
            int dz,
            byte[] outHalo) {
        DataLayer skyDl = null;
        boolean extrudeSky = false;
        int uniformSky = 0;
        if (hasSkyLight && skyListener != null) {
            skyDl = getSkyLayerCached(lightCache, skyListener, ncx, nsy, ncz);
            if (skyDl == null) {
                if (nsy < minSectionY) {
                    uniformSky = 0;
                } else {
                    skyDl = findSkyLayerAbove(lightCache, skyListener, ncx, nsy, ncz, maxSectionY);
                    int candUniform = skyDl == null ? 15 : 0;
                    if (isNullSkyLayerHiddenZero(
                            skyListener, skyDl, candUniform, ncx, nsy, ncz, null)) {
                        skyDl = null;
                        uniformSky = 0;
                    } else if (skyDl != null) {
                        extrudeSky = true;
                    } else {
                        uniformSky = 15;
                    }
                }
            }
            if (skyDl != null && skyDl.isDefinitelyHomogenous()) {
                uniformSky = skyDl.get(0, 0, 0) & 0xF;
                skyDl = null;
            }
        }
        packNeighborLightResolved(
                lightCache,
                skyDl,
                extrudeSky,
                uniformSky,
                blockListener,
                ncx,
                nsy,
                ncz,
                dx,
                dy,
                dz,
                outHalo);
    }

    /**
     * Mutable top-down sky-light carry state for one {@code (ncx, ncz)} column across {@code dy =
     * +1..0..-1}.
     */
    static final class ColumnSkyCarry {
        boolean resolved;
        DataLayer skyDl;
        int uniformSky = 15;

        void reset() {
            resolved = false;
            skyDl = null;
            uniformSky = 15;
        }
    }

    /**
     * Packs one neighbor section {@code (dx, dy, dz)} using zero-alloc corner/edge paths and
     * top-down sky carry.
     */
    static void packColumnNeighborLight(
            FrameLightLayerCache lightCache,
            boolean hasSkyLight,
            LayerLightEventListener skyListener,
            LayerLightEventListener blockListener,
            ColumnSkyCarry carry,
            int ncx,
            int nsy,
            int ncz,
            int sx,
            int sy,
            int sz,
            int minSectionY,
            int maxSectionY,
            int dx,
            int dy,
            int dz,
            BlockPos.MutableBlockPos scratchPos,
            byte[] outHalo) {
        int manhattan = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
        if (manhattan >= 3) {
            packCornerLightFromCache(
                    lightCache,
                    hasSkyLight,
                    skyListener,
                    blockListener,
                    carry.resolved,
                    carry.skyDl,
                    carry.uniformSky,
                    ncx,
                    nsy,
                    ncz,
                    sx,
                    sy,
                    sz,
                    minSectionY,
                    dx,
                    dy,
                    dz,
                    scratchPos,
                    outHalo);
            return;
        }
        DataLayer directSky =
                (hasSkyLight && skyListener != null)
                        ? getSkyLayerCached(lightCache, skyListener, ncx, nsy, ncz)
                        : null;
        DataLayer skyDl = null;
        boolean extrudeSky = false;
        int uniformSky = 0;
        if (hasSkyLight && skyListener != null) {
            if (directSky != null) {
                skyDl = directSky;
                carry.skyDl = directSky;
                carry.resolved = true;
            } else {
                if (!carry.resolved) {
                    carry.skyDl =
                            findSkyLayerAbove(lightCache, skyListener, ncx, nsy, ncz, maxSectionY);
                    carry.uniformSky = (carry.skyDl == null && nsy >= minSectionY) ? 15 : 0;
                    carry.resolved = true;
                }
                if (nsy >= minSectionY
                        && isNullSkyLayerHiddenZero(
                                skyListener,
                                carry.skyDl,
                                carry.uniformSky,
                                ncx,
                                nsy,
                                ncz,
                                scratchPos)) {
                    carry.skyDl = null;
                    carry.uniformSky = 0;
                    skyDl = null;
                    extrudeSky = false;
                    uniformSky = 0;
                } else {
                    skyDl = carry.skyDl;
                    extrudeSky = skyDl != null;
                    uniformSky = (skyDl == null && nsy < minSectionY) ? 0 : carry.uniformSky;
                }
            }
            if (skyDl != null && skyDl.isDefinitelyHomogenous()) {
                uniformSky = skyDl.get(0, 0, 0) & 0xF;
                skyDl = null;
            }
        }
        packNeighborLightResolved(
                lightCache,
                skyDl,
                extrudeSky,
                uniformSky,
                blockListener,
                ncx,
                nsy,
                ncz,
                dx,
                dy,
                dz,
                outHalo);
    }

    /**
     * Zero-allocation single-voxel corner light lookup peeking {@link FrameLightLayerCache} first.
     */
    static void packCornerLightFromCache(
            FrameLightLayerCache lightCache,
            boolean hasSkyLight,
            LayerLightEventListener skyListener,
            LayerLightEventListener blockListener,
            boolean skyAboveResolved,
            DataLayer carriedSkyDl,
            int carriedUniformSky,
            int ncx,
            int nsy,
            int ncz,
            int sx,
            int sy,
            int sz,
            int minSectionY,
            int dx,
            int dy,
            int dz,
            BlockPos.MutableBlockPos pos,
            byte[] outHalo) {
        Object peekSky =
                (hasSkyLight && lightCache != null)
                        ? lightCache.peekSkyLayerFast(skyListener, ncx, nsy, ncz)
                        : FrameLightLayerCache.CACHE_MISS;
        Object peekBlk =
                lightCache != null
                        ? lightCache.peekBlockLayerFast(blockListener, ncx, nsy, ncz)
                        : FrameLightLayerCache.CACHE_MISS;
        boolean skyHit = peekSky != FrameLightLayerCache.CACHE_MISS;
        DataLayer cachedSky = skyHit ? (DataLayer) peekSky : null;
        boolean blkHit = peekBlk != FrameLightLayerCache.CACHE_MISS;
        DataLayer cachedBlk = blkHit ? (DataLayer) peekBlk : null;
        if (cachedBlk != null && cachedBlk.isDefinitelyFilledWith(0)) {
            cachedBlk = null;
        }
        int lx = dx < 0 ? -1 : 16;
        int ly = dy < 0 ? -1 : 16;
        int lz = dz < 0 ? -1 : 16;
        int sxLocal = lx & 15;
        int syLocal = ly & 15;
        int szLocal = lz & 15;
        int sky;
        if (!hasSkyLight || skyListener == null) {
            sky = 0;
        } else if (cachedSky != null) {
            sky = cachedSky.get(sxLocal, syLocal, szLocal) & 0xF;
        } else if (skyHit && skyAboveResolved) {
            sky =
                    carriedSkyDl != null
                            ? (carriedSkyDl.get(sxLocal, 0, szLocal) & 0xF)
                            : (nsy < minSectionY ? 0 : carriedUniformSky);
        } else if (nsy < minSectionY) {
            sky = 0;
        } else {
            pos.set((sx << 4) + lx, (sy << 4) + ly, (sz << 4) + lz);
            sky = skyListener.getLightValue(pos) & 0xF;
        }
        int blk;
        if (blockListener == null) {
            blk = 0;
        } else if (blkHit) {
            blk = cachedBlk != null ? (cachedBlk.get(sxLocal, syLocal, szLocal) & 0xF) : 0;
        } else {
            pos.set((sx << 4) + lx, (sy << 4) + ly, (sz << 4) + lz);
            blk = blockListener.getLightValue(pos) & 0xF;
        }
        int idx =
                (ly + 1) * VoxelSectionSnapshot.HALO_SLICE
                        + (lz + 1) * VoxelSectionSnapshot.HALO_DIM
                        + lx
                        + 1;
        outHalo[idx] = (byte) ((sky << 4) | blk);
    }

    static void packNeighborLightResolved(
            FrameLightLayerCache lightCache,
            DataLayer skyDl,
            boolean extrudeSky,
            int uniformSky,
            LayerLightEventListener blockListener,
            int ncx,
            int nsy,
            int ncz,
            int dx,
            int dy,
            int dz,
            byte[] outHalo) {
        int uniformBlk = 0;
        DataLayer blkDl =
                blockListener != null
                        ? getBlockLayerCached(lightCache, blockListener, ncx, nsy, ncz)
                        : null;
        if (blkDl != null && blkDl.isDefinitelyHomogenous()) {
            uniformBlk = blkDl.get(0, 0, 0) & 0xF;
            blkDl = null;
        }
        if (skyDl != null && skyDl.isDefinitelyHomogenous()) {
            uniformSky = skyDl.get(0, 0, 0) & 0xF;
            skyDl = null;
        }
        if (skyDl == null && blkDl == null && uniformSky == 0 && uniformBlk == 0) {
            return;
        }

        int lx0 = dx < 0 ? -1 : (dx > 0 ? 16 : 0);
        int lx1 = dx < 0 ? -1 : (dx > 0 ? 16 : 15);
        int ly0 = dy < 0 ? -1 : (dy > 0 ? 16 : 0);
        int ly1 = dy < 0 ? -1 : (dy > 0 ? 16 : 15);
        int lz0 = dz < 0 ? -1 : (dz > 0 ? 16 : 0);
        int lz1 = dz < 0 ? -1 : (dz > 0 ? 16 : 15);
        if (skyDl == null && blkDl == null) {
            byte val = (byte) ((uniformSky << 4) | uniformBlk);
            for (int ly = ly0; ly <= ly1; ly++) {
                int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
                for (int lz = lz0; lz <= lz1; lz++) {
                    int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                    Arrays.fill(outHalo, rowBase + lx0 + 1, rowBase + lx1 + 2, val);
                }
            }
            return;
        }

        byte[] skyBytes = directNibbleBytes(skyDl);
        byte[] blkBytes = directNibbleBytes(blkDl);
        if ((skyDl == null || skyBytes != null) && (blkDl == null || blkBytes != null)) {
            if (skyBytes != null && blkBytes == null) {
                packSkyBytesOnly(
                        skyBytes, extrudeSky, uniformBlk, lx0, lx1, ly0, ly1, lz0, lz1, outHalo);
            } else if (skyBytes == null) {
                packBlkBytesOnly(blkBytes, uniformSky, lx0, lx1, ly0, ly1, lz0, lz1, outHalo);
            } else {
                packSkyAndBlkBytes(
                        skyBytes, blkBytes, extrudeSky, lx0, lx1, ly0, ly1, lz0, lz1, outHalo);
            }
            return;
        }

        for (int ly = ly0; ly <= ly1; ly++) {
            int syLocal = ly & 15;
            int skyY = extrudeSky ? 0 : syLocal;
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int lz = lz0; lz <= lz1; lz++) {
                int szLocal = lz & 15;
                int rowBase = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM;
                for (int lx = lx0; lx <= lx1; lx++) {
                    int sxLocal = lx & 15;
                    int sky =
                            skyDl != null ? (skyDl.get(sxLocal, skyY, szLocal) & 0xF) : uniformSky;
                    int blk =
                            blkDl != null
                                    ? (blkDl.get(sxLocal, syLocal, szLocal) & 0xF)
                                    : uniformBlk;
                    outHalo[rowBase + lx + 1] = (byte) ((sky << 4) | blk);
                }
            }
        }
    }

    private static byte[] directNibbleBytes(DataLayer dl) {
        if (dl == null || dl.getClass() != DataLayer.class || dl.isDefinitelyHomogenous()) {
            return null;
        }
        byte[] raw = dl.getData();
        return raw != null && raw.length == DataLayer.SIZE ? raw : null;
    }

    private static void packSkyBytesOnly(
            byte[] skyBytes,
            boolean extrudeSky,
            int uniformBlk,
            int lx0,
            int lx1,
            int ly0,
            int ly1,
            int lz0,
            int lz1,
            byte[] outHalo) {
        if (lx0 == 0 && lx1 == 15) {
            byte fullSkyByte = (byte) (0xF0 | uniformBlk);
            byte zeroSkyByte = (byte) uniformBlk;
            for (int ly = ly0; ly <= ly1; ly++) {
                int skyYOff = (extrudeSky ? 0 : (ly & 15)) << 7;
                int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
                for (int lz = lz0; lz <= lz1; lz++) {
                    int srcBase = skyYOff | ((lz & 15) << 3);
                    int dst = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM + 1;
                    int b0 = skyBytes[srcBase] & 0xFF;
                    int b1 = skyBytes[srcBase + 1] & 0xFF;
                    int b2 = skyBytes[srcBase + 2] & 0xFF;
                    int b3 = skyBytes[srcBase + 3] & 0xFF;
                    int b4 = skyBytes[srcBase + 4] & 0xFF;
                    int b5 = skyBytes[srcBase + 5] & 0xFF;
                    int b6 = skyBytes[srcBase + 6] & 0xFF;
                    int b7 = skyBytes[srcBase + 7] & 0xFF;
                    if ((b0 | b1 | b2 | b3 | b4 | b5 | b6 | b7) == 0) {
                        if (uniformBlk != 0) {
                            Arrays.fill(outHalo, dst, dst + 16, zeroSkyByte);
                        }
                        continue;
                    }
                    if ((b0 & b1 & b2 & b3 & b4 & b5 & b6 & b7) == 0xFF) {
                        Arrays.fill(outHalo, dst, dst + 16, fullSkyByte);
                        continue;
                    }
                    outHalo[dst] = (byte) (((b0 & 0x0F) << 4) | uniformBlk);
                    outHalo[dst + 1] = (byte) ((b0 & 0xF0) | uniformBlk);
                    outHalo[dst + 2] = (byte) (((b1 & 0x0F) << 4) | uniformBlk);
                    outHalo[dst + 3] = (byte) ((b1 & 0xF0) | uniformBlk);
                    outHalo[dst + 4] = (byte) (((b2 & 0x0F) << 4) | uniformBlk);
                    outHalo[dst + 5] = (byte) ((b2 & 0xF0) | uniformBlk);
                    outHalo[dst + 6] = (byte) (((b3 & 0x0F) << 4) | uniformBlk);
                    outHalo[dst + 7] = (byte) ((b3 & 0xF0) | uniformBlk);
                    outHalo[dst + 8] = (byte) (((b4 & 0x0F) << 4) | uniformBlk);
                    outHalo[dst + 9] = (byte) ((b4 & 0xF0) | uniformBlk);
                    outHalo[dst + 10] = (byte) (((b5 & 0x0F) << 4) | uniformBlk);
                    outHalo[dst + 11] = (byte) ((b5 & 0xF0) | uniformBlk);
                    outHalo[dst + 12] = (byte) (((b6 & 0x0F) << 4) | uniformBlk);
                    outHalo[dst + 13] = (byte) ((b6 & 0xF0) | uniformBlk);
                    outHalo[dst + 14] = (byte) (((b7 & 0x0F) << 4) | uniformBlk);
                    outHalo[dst + 15] = (byte) ((b7 & 0xF0) | uniformBlk);
                }
            }
            return;
        }
        int sxLocal = lx0 & 15;
        int xByteOff = sxLocal >>> 1;
        boolean oddX = (sxLocal & 1) != 0;
        int dstX = lx0 + 1;
        for (int ly = ly0; ly <= ly1; ly++) {
            int skyYOff = ((extrudeSky ? 0 : (ly & 15)) << 7) | xByteOff;
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE + dstX;
            for (int lz = lz0; lz <= lz1; lz++) {
                int pair = skyBytes[skyYOff | ((lz & 15) << 3)] & 0xFF;
                int skyHi = oddX ? (pair & 0xF0) : ((pair & 0x0F) << 4);
                outHalo[yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM] =
                        (byte) (skyHi | uniformBlk);
            }
        }
    }

    private static void packBlkBytesOnly(
            byte[] blkBytes,
            int uniformSky,
            int lx0,
            int lx1,
            int ly0,
            int ly1,
            int lz0,
            int lz1,
            byte[] outHalo) {
        int skyHi = uniformSky << 4;
        if (lx0 == 0 && lx1 == 15) {
            byte skyByte = (byte) skyHi;
            for (int ly = ly0; ly <= ly1; ly++) {
                int blkYOff = (ly & 15) << 7;
                int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
                for (int lz = lz0; lz <= lz1; lz++) {
                    int srcBase = blkYOff | ((lz & 15) << 3);
                    int dst = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM + 1;
                    int b0 = blkBytes[srcBase];
                    int b1 = blkBytes[srcBase + 1];
                    int b2 = blkBytes[srcBase + 2];
                    int b3 = blkBytes[srcBase + 3];
                    int b4 = blkBytes[srcBase + 4];
                    int b5 = blkBytes[srcBase + 5];
                    int b6 = blkBytes[srcBase + 6];
                    int b7 = blkBytes[srcBase + 7];
                    if ((b0 | b1 | b2 | b3 | b4 | b5 | b6 | b7) == 0) {
                        if (skyByte != 0) {
                            Arrays.fill(outHalo, dst, dst + 16, skyByte);
                        }
                        continue;
                    }
                    outHalo[dst] = (byte) (skyHi | (b0 & 0x0F));
                    outHalo[dst + 1] = (byte) (skyHi | ((b0 >>> 4) & 0x0F));
                    outHalo[dst + 2] = (byte) (skyHi | (b1 & 0x0F));
                    outHalo[dst + 3] = (byte) (skyHi | ((b1 >>> 4) & 0x0F));
                    outHalo[dst + 4] = (byte) (skyHi | (b2 & 0x0F));
                    outHalo[dst + 5] = (byte) (skyHi | ((b2 >>> 4) & 0x0F));
                    outHalo[dst + 6] = (byte) (skyHi | (b3 & 0x0F));
                    outHalo[dst + 7] = (byte) (skyHi | ((b3 >>> 4) & 0x0F));
                    outHalo[dst + 8] = (byte) (skyHi | (b4 & 0x0F));
                    outHalo[dst + 9] = (byte) (skyHi | ((b4 >>> 4) & 0x0F));
                    outHalo[dst + 10] = (byte) (skyHi | (b5 & 0x0F));
                    outHalo[dst + 11] = (byte) (skyHi | ((b5 >>> 4) & 0x0F));
                    outHalo[dst + 12] = (byte) (skyHi | (b6 & 0x0F));
                    outHalo[dst + 13] = (byte) (skyHi | ((b6 >>> 4) & 0x0F));
                    outHalo[dst + 14] = (byte) (skyHi | (b7 & 0x0F));
                    outHalo[dst + 15] = (byte) (skyHi | ((b7 >>> 4) & 0x0F));
                }
            }
            return;
        }
        int sxLocal = lx0 & 15;
        int xByteOff = sxLocal >>> 1;
        boolean oddX = (sxLocal & 1) != 0;
        int dstX = lx0 + 1;
        for (int ly = ly0; ly <= ly1; ly++) {
            int blkYOff = ((ly & 15) << 7) | xByteOff;
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE + dstX;
            for (int lz = lz0; lz <= lz1; lz++) {
                int pair = blkBytes[blkYOff | ((lz & 15) << 3)] & 0xFF;
                int blk = oddX ? ((pair >>> 4) & 0x0F) : (pair & 0x0F);
                outHalo[yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM] = (byte) (skyHi | blk);
            }
        }
    }

    private static void packSkyAndBlkBytes(
            byte[] skyBytes,
            byte[] blkBytes,
            boolean extrudeSky,
            int lx0,
            int lx1,
            int ly0,
            int ly1,
            int lz0,
            int lz1,
            byte[] outHalo) {
        if (lx0 == 0 && lx1 == 15) {
            for (int ly = ly0; ly <= ly1; ly++) {
                int syLocal = ly & 15;
                int skyYOff = (extrudeSky ? 0 : syLocal) << 7;
                int blkYOff = syLocal << 7;
                int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE;
                for (int lz = lz0; lz <= lz1; lz++) {
                    int zOff = (lz & 15) << 3;
                    int skyBase = skyYOff | zOff;
                    int blkBase = blkYOff | zOff;
                    int dst = yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM + 1;
                    for (int b = 0; b < 8; b++) {
                        int sp = skyBytes[skyBase + b] & 0xFF;
                        int bp = blkBytes[blkBase + b] & 0xFF;
                        outHalo[dst] = (byte) (((sp & 0x0F) << 4) | (bp & 0x0F));
                        outHalo[dst + 1] = (byte) ((sp & 0xF0) | ((bp >>> 4) & 0x0F));
                        dst += 2;
                    }
                }
            }
            return;
        }
        int sxLocal = lx0 & 15;
        int xByteOff = sxLocal >>> 1;
        boolean oddX = (sxLocal & 1) != 0;
        int dstX = lx0 + 1;
        for (int ly = ly0; ly <= ly1; ly++) {
            int syLocal = ly & 15;
            int skyYOff = ((extrudeSky ? 0 : syLocal) << 7) | xByteOff;
            int blkYOff = (syLocal << 7) | xByteOff;
            int yBase = (ly + 1) * VoxelSectionSnapshot.HALO_SLICE + dstX;
            for (int lz = lz0; lz <= lz1; lz++) {
                int zOff = (lz & 15) << 3;
                int sp = skyBytes[skyYOff | zOff] & 0xFF;
                int bp = blkBytes[blkYOff | zOff] & 0xFF;
                int skyHi = oddX ? (sp & 0xF0) : ((sp & 0x0F) << 4);
                int blk = oddX ? ((bp >>> 4) & 0x0F) : (bp & 0x0F);
                outHalo[yBase + (lz + 1) * VoxelSectionSnapshot.HALO_DIM] = (byte) (skyHi | blk);
            }
        }
    }
}
