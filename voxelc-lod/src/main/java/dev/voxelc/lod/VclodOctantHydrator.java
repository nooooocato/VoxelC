package dev.voxelc.lod;

import dev.voxelc.lod.VclodV5Codec.PageNodeEntry;
import dev.voxelc.lod.VclodV5Codec.RolledUpStream0;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-JDK volumetric octant hydration, {@link VolumetricSidecar} stamping, cross-node boundary
 * occlusion masks, and Porter-Duff {@code 2×2×2} / {@code fine1m -> 2m} folding helpers extracted
 * from {@link VclodV5Codec}.
 */
final class VclodOctantHydrator {

    private VclodOctantHydrator() {}

    static final class RollupScratch {
        final MacroCellAggregator.MacroCellGridSoa childGrid =
                new MacroCellAggregator.MacroCellGridSoa(4096);
        final MacroCellAggregator.MacroCellGridSoa parentGrid =
                new MacroCellAggregator.MacroCellGridSoa(4096);
        final boolean[] opaqueCells = new boolean[4096];
        final boolean[] fromSidecar = new boolean[4096];
        final boolean[] quadSkyStamped = new boolean[4096];
        final int[] quadBestDrop = new int[4096];
        final boolean[] quadAuthTop = new boolean[4096];
        final long[] foldExposedOuterMask6 = new long[6];
        final MacroSectionMesher.CrossNodeBoundaryOracle foldBoundaryOracle =
                new MacroSectionMesher.CrossNodeBoundaryOracle() {
                    @Override
                    public boolean isOuterFluidFaceOccluded(
                            int dir, int x, int y, int z, int selfDrop4) {
                        return isFoldedOuterFaceOccluded(foldExposedOuterMask6, dir, x, y, z);
                    }

                    @Override
                    public boolean isOuterSolidFaceOccluded(int dir, int x, int y, int z) {
                        return isFoldedOuterFaceOccluded(foldExposedOuterMask6, dir, x, y, z);
                    }
                };
        final long[] scSolid = new long[8];
        final long[] scFluid = new long[8];
        final long[] scOptMask = new long[8];
        final long[] scDropped = new long[8];
        final int[] scOptWords = new int[512];
        final long[] scSolid4096 = new long[64];
        final long[] scFluid4096 = new long[64];
        final long[] scDropped16 = new long[64];
        final int[] scOptByCell512 = new int[512];
        final float[] deltaXzY2 = new float[2];
    }

    private static final ThreadLocal<RollupScratch> ROLLUP_SCRATCH =
            ThreadLocal.withInitial(RollupScratch::new);

    static RollupScratch rollupScratch() {
        return ROLLUP_SCRATCH.get();
    }

    /**
     * Zero-disk-I/O in-RAM {@code 16^3 (1 m) -> 8^3 (2 m)} folding operator executed when native
     * {@code fine1m} GPU admission falls outside its spatial/VRAM budget ({@code Track U3.1
     * FR-3.2}).
     */
    static VclodCodec.RegionEntry foldSingleFine1mTo2m(VclodCodec.RegionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (!entry.fine1m()) {
            return entry;
        }
        long canonicalKey = PackedNodeKey.stripTier(entry.sectionKey());
        int sy = PackedNodeKey.ny(canonicalKey);
        PageNodeEntry node =
                new PageNodeEntry(
                        canonicalKey,
                        (byte) 1,
                        entry.octantFullOpaque8(),
                        entry.uniformLight(),
                        entry.visibilityMask(),
                        (short) (sy << 4),
                        (short) ((sy << 4) + 15),
                        entry.packedVoxelQuads(),
                        entry.macroCards16(),
                        entry.biomePalette(),
                        entry.volumetricSidecar(),
                        true);
        PageNodeEntry folded = foldSingleFine1mPageNodeTo2m(node);
        return new VclodCodec.RegionEntry(
                canonicalKey,
                (byte) 1,
                folded.visibilityMask(),
                folded.uniformLight(),
                folded.packedVoxelQuads(),
                folded.localBiomePalette(),
                folded.macroCards16(),
                folded.nodeFullOpaque8(),
                folded.volumetricSidecar(),
                false);
    }

    /**
     * Zero-disk-I/O in-RAM {@code 16^3 (1 m) -> 8^3 (2 m)} folding operator for disk write
     * downgrading.
     */
    static PageNodeEntry foldSingleFine1mPageNodeTo2m(PageNodeEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (!entry.fine1m()) {
            return entry;
        }
        RollupScratch scratch = ROLLUP_SCRATCH.get();
        populateFoldedOuterExposedMask(entry.packedVoxelQuads(), scratch.foldExposedOuterMask6);
        PageNodeEntry[] singleEntry = new PageNodeEntry[] {entry};
        int groupCleanSolid = findFirstCleanSolidMat(singleEntry, null, scratch);
        long groupFallbackPacked =
                groupCleanSolid > 0 ? 0L : findGroupQuadFallbackPacked(singleEntry, null);
        hydrateChildNodeIntoGrid(
                entry, 1, 16, groupCleanSolid, groupFallbackPacked, 0, 0L, scratch);
        MacroCellAggregator.MacroCellGridSoa parentGrid = scratch.parentGrid;
        parentGrid.reset(1, 8, 2);
        Arrays.fill(scratch.opaqueCells, 0, 512, false);
        PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                scratch.childGrid, 1, parentGrid, 0, 0, 0, scratch.opaqueCells);
        parentGrid.visibilityMask =
                SectionVisibilityBuilder.buildFromCellOpaque(8, scratch.opaqueCells);
        MacroVoxelDownsampler.DownsampledSection meshed =
                MacroSectionMesher.emitMacroSectionSoa(
                        1,
                        parentGrid,
                        null,
                        null,
                        null,
                        0xFF79C05A,
                        0xFF59AE30,
                        false,
                        scratch.foldBoundaryOracle,
                        hasUnclippedP0Cards(entry.macroCards16(), 1));
        int[] pal = Arrays.copyOf(meshed.biomePalette(), meshed.biomePaletteCount());
        return new PageNodeEntry(
                PackedNodeKey.stripTier(entry.nodeKey()),
                (byte) 1,
                entry.nodeFullOpaque8(),
                entry.uniformLight(),
                (short) (entry.visibilityMask() | meshed.visibilityMask()),
                entry.minWorldY(),
                entry.maxWorldY(),
                meshed.packedVoxelQuads(),
                entry.macroCards16(),
                pal,
                entry.volumetricSidecar(),
                false,
                entry.deltaXzU8(),
                entry.deltaYU8(),
                entry.hasDeltaFields());
    }

    /**
     * Real {@code 2×2×2} volumetric voxel rollup across up to 8 child octants ({@code oct =
     * (oy<<2)|(oz<<1)|ox}) into a parent {@code LOD 2..4} {@code 16×16×16} super-node via {@link
     * PorterDuffPyramidRollup} and {@link MacroSectionMesher}.
     */
    static RolledUpStream0 rollupStream0Quads2x2x2(PageNodeEntry[] childOctants8, int parentLod) {
        if (childOctants8 == null || childOctants8.length != 8) {
            return new RolledUpStream0(new int[0], new int[] {0xFFFFFFFF}, (short) 0);
        }
        MacroVoxelDownsampler.DownsampledSection meshed =
                foldVolumetricOctantsViaPorterDuff(
                        childOctants8, null, Math.clamp(parentLod, 2, 4), 0, null);
        return new RolledUpStream0(
                meshed.packedVoxelQuads(),
                Arrays.copyOf(meshed.biomePalette(), meshed.biomePaletteCount()),
                meshed.visibilityMask());
    }

    static long[] buildParentBoundaryMask16(
            PageNodeEntry[] kids8, PageNodeEntry[] shift0Kids64, RollupScratch scratch) {
        long[] mask = new long[32];
        if (shift0Kids64 != null) {
            for (int ly = 0; ly < 4; ly++) {
                for (int lz = 0; lz < 4; lz++) {
                    for (int lx = 0; lx < 4; lx++) {
                        PageNodeEntry child = shift0Kids64[(ly << 4) | (lz << 2) | lx];
                        if (child != null) {
                            markChildIntoBoundaryMask16(
                                    mask, child, lx << 2, ly << 2, lz << 2, 8, scratch);
                        }
                    }
                }
            }
        }
        if (kids8 != null) {
            for (int oct = 0; oct < 8; oct++) {
                PageNodeEntry child = kids8[oct];
                if (child != null) {
                    markChildIntoBoundaryMask16(
                            mask,
                            child,
                            (oct & 1) << 3,
                            ((oct >>> 2) & 1) << 3,
                            ((oct >>> 1) & 1) << 3,
                            16,
                            scratch);
                }
            }
        }
        return mask;
    }

    private static void markChildIntoBoundaryMask16(
            long[] mask,
            PageNodeEntry child,
            int ox,
            int oy,
            int oz,
            int childDimLimit,
            RollupScratch scratch) {
        int fullOp = child.nodeFullOpaque8() & 0xFF;
        int subExtentMinus1 = (childDimLimit == 8) ? 1 : 3;
        int subShift = (childDimLimit == 8) ? 1 : 2;
        for (int b = 0; b < 8; b++) {
            if ((fullOp & (1 << b)) == 0) {
                continue;
            }
            int sx0 = ox + ((b & 1) << subShift);
            int sz0 = oz + (((b >>> 1) & 1) << subShift);
            int sy0 = oy + (((b >>> 2) & 1) << subShift);
            markBoundaryBox(
                    mask,
                    0,
                    sx0,
                    sx0 + subExtentMinus1,
                    sy0,
                    sy0 + subExtentMinus1,
                    sz0,
                    sz0 + subExtentMinus1);
        }
        boolean hasSidecar = child.volumetricSidecar().length > 0;
        boolean trackSidecarDrop8 = (childDimLimit == 8 && hasSidecar);
        boolean trackSidecarDrop16 = (childDimLimit == 16 && hasSidecar);
        if (trackSidecarDrop8) {
            Arrays.fill(scratch.scDropped, 0L);
        } else if (trackSidecarDrop16) {
            Arrays.fill(scratch.scDropped16, 0L);
        }
        boolean fine = child.fine1m();
        int[] vq = child.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int cx0 = w0 & 0xF;
            int cy0 = (w0 >>> 4) & 0xF;
            int cz0 = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            boolean hasDrop =
                    ((w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0)
                            || (((w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK) > 0);
            int spanX = (dir == 0 || dir == 1) ? 1 : w;
            int spanY = (dir == 2 || dir == 3) ? 1 : h;
            int spanZ = (dir == 0 || dir == 1) ? w : ((dir == 2 || dir == 3) ? h : 1);
            int px0 = ox + (cx0 >>> 1);
            int py0 = oy + (cy0 >>> 1);
            int pz0 = oz + (cz0 >>> 1);
            int cx1 = Math.min(childDimLimit - 1, cx0 + spanX - 1);
            int cy1 = Math.min(childDimLimit - 1, cy0 + spanY - 1);
            int cz1 = Math.min(childDimLimit - 1, cz0 + spanZ - 1);
            int py1 = oy + (cy1 >>> 1);
            boolean topRowPartial = hasDrop || (childDimLimit == 8 && (cy1 & 1) == 0);
            if (!topRowPartial) {
                markBoundaryBox(mask, 0, px0, ox + (cx1 >>> 1), py0, py1, pz0, oz + (cz1 >>> 1));
            } else {
                if (py0 < py1) {
                    markBoundaryBox(
                            mask, 0, px0, ox + (cx1 >>> 1), py0, py1 - 1, pz0, oz + (cz1 >>> 1));
                }
                markBoundaryBox(mask, 16, px0, ox + (cx1 >>> 1), py1, py1, pz0, oz + (cz1 >>> 1));
            }
            if (hasDrop && dir == 2) {
                if (trackSidecarDrop8) {
                    int sMinX = cx0 >>> (fine ? 1 : 0);
                    int sMaxX = Math.min(7, (cx0 + spanX - 1) >>> (fine ? 1 : 0));
                    int sCy = Math.min(7, cy0 >>> (fine ? 1 : 0));
                    int sMinZ = cz0 >>> (fine ? 1 : 0);
                    int sMaxZ = Math.min(7, (cz0 + spanZ - 1) >>> (fine ? 1 : 0));
                    for (int sz = sMinZ; sz <= sMaxZ; sz++) {
                        for (int sx = sMinX; sx <= sMaxX; sx++) {
                            scratch.scDropped[sCy] |= 1L << ((sz << 3) | sx);
                        }
                    }
                } else if (trackSidecarDrop16) {
                    markDroppedGrid16Rect(scratch.scDropped16, cx0, cy0, cz0, cx1, cz1);
                }
            }
        }
        if (trackSidecarDrop8 || trackSidecarDrop16) {
            markSidecarBoundarySlices(mask, child, ox, oy, oz, childDimLimit, scratch);
        }
    }

    private static void markDroppedGrid16Rect(
            long[] dropped16, int x0, int y, int z0, int x1, int z1) {
        int cy = Math.clamp(y, 0, 15);
        for (int cz = Math.max(0, z0); cz <= Math.min(15, z1); cz++) {
            int wIdx = (cy << 2) | (cz >>> 2);
            int zShift = (cz & 3) << 4;
            for (int cx = Math.max(0, x0); cx <= Math.min(15, x1); cx++) {
                dropped16[wIdx] |= 1L << (zShift | cx);
            }
        }
    }

    private static void markSidecarBoundarySlices(
            long[] mask,
            PageNodeEntry child,
            int ox,
            int oy,
            int oz,
            int childDimLimit,
            RollupScratch scratch) {
        if ((childDimLimit != 8 && childDimLimit != 16) || child.volumetricSidecar().length == 0) {
            return;
        }
        int span = childDimLimit >>> 1;
        boolean needWest = (ox == 0);
        boolean needEast = (ox == 16 - span);
        boolean needNorth = (oz == 0);
        boolean needSouth = (oz == 16 - span);
        if (!needWest && !needEast && !needNorth && !needSouth) {
            return;
        }
        if (!VolumetricSidecar.decodeInto(
                child.volumetricSidecar(),
                scratch.scSolid,
                scratch.scFluid,
                scratch.scOptMask,
                scratch.scOptWords)) {
            return;
        }
        if (childDimLimit == 16) {
            if (VolumetricSidecar.decodeExactGrid16Masks(
                    child.volumetricSidecar(), scratch.scSolid4096, scratch.scFluid4096)) {
                markExactGrid16SidecarBoundarySlices(
                        mask, ox, oy, oz, needWest, needEast, needNorth, needSouth, scratch);
            } else {
                markSummary8SidecarForGrid16Child(
                        mask, ox, oy, oz, needWest, needEast, needNorth, needSouth, scratch);
            }
            return;
        }
        for (int cy = 0; cy < 8; cy++) {
            // Only 100% opaque solid cells (not in scOptMask) or true fluid cells occlude neighbor
            // fluid faces;
            // partial canopy/flora/slope cells in scOptMask must not falsely cull adjacent water
            // cliffs.
            long occ = (scratch.scSolid[cy] & ~scratch.scOptMask[cy]) | scratch.scFluid[cy];
            if (occ == 0L) {
                continue;
            }
            int py = oy + (cy >>> 1);
            long occFull = ((cy & 1) == 1) ? (occ & ~scratch.scDropped[cy]) : 0L;
            if (occFull != 0L) {
                markSidecarSliceBits(
                        mask, 0, occFull, py, ox, oz, needWest, needEast, needNorth, needSouth);
            }
            long occDrop = occ & ~occFull;
            if (occDrop != 0L) {
                markSidecarSliceBits(
                        mask, 16, occDrop, py, ox, oz, needWest, needEast, needNorth, needSouth);
            }
        }
    }

    private static void markSidecarSliceBits(
            long[] mask,
            int baseOff,
            long occ,
            int py,
            int ox,
            int oz,
            boolean needWest,
            boolean needEast,
            boolean needNorth,
            boolean needSouth) {
        if (needEast) {
            for (int cz = 0; cz < 8; cz++) {
                if ((occ & (1L << ((cz << 3) | 7))) != 0L) {
                    int pz = oz + (cz >>> 1);
                    markFaceRect(mask, baseOff, pz, pz, py, py);
                }
            }
        }
        if (needWest) {
            for (int cz = 0; cz < 8; cz++) {
                if ((occ & (1L << (cz << 3))) != 0L) {
                    int pz = oz + (cz >>> 1);
                    markFaceRect(mask, baseOff + 4, pz, pz, py, py);
                }
            }
        }
        if (needSouth) {
            long row7 = occ >>> 56;
            if (row7 != 0L) {
                for (int cx = 0; cx < 8; cx++) {
                    if ((row7 & (1L << cx)) != 0L) {
                        int px = ox + (cx >>> 1);
                        markFaceRect(mask, baseOff + 8, px, px, py, py);
                    }
                }
            }
        }
        if (needNorth) {
            long row0 = occ & 0xFFL;
            if (row0 != 0L) {
                for (int cx = 0; cx < 8; cx++) {
                    if ((row0 & (1L << cx)) != 0L) {
                        int px = ox + (cx >>> 1);
                        markFaceRect(mask, baseOff + 12, px, px, py, py);
                    }
                }
            }
        }
    }

    private static void markExactGrid16SidecarBoundarySlices(
            long[] mask,
            int ox,
            int oy,
            int oz,
            boolean needWest,
            boolean needEast,
            boolean needNorth,
            boolean needSouth,
            RollupScratch scratch) {
        long[] solid = scratch.scSolid4096;
        long[] fluid = scratch.scFluid4096;
        long[] opt8 = scratch.scOptMask;
        long[] dropped = scratch.scDropped16;
        for (int cy = 0; cy < 16; cy++) {
            int py = oy + (cy >>> 1);
            boolean upperHalf = (cy & 1) == 1;
            long optY = opt8[cy >>> 1];
            if (needEast || needWest) {
                for (int cz = 0; cz < 16; cz++) {
                    int wIdx = (cy << 2) | (cz >>> 2);
                    int zShift = (cz & 3) << 4;
                    int pz = oz + (cz >>> 1);
                    if (needEast
                            && isExactGrid16BoundaryOccluder(
                                    solid, fluid, optY, wIdx, zShift, 15, cz)) {
                        int baseOff =
                                (upperHalf && ((dropped[wIdx] & (1L << (zShift | 15))) == 0L))
                                        ? 0
                                        : 16;
                        markFaceRect(mask, baseOff, pz, pz, py, py);
                    }
                    if (needWest
                            && isExactGrid16BoundaryOccluder(
                                    solid, fluid, optY, wIdx, zShift, 0, cz)) {
                        int baseOff =
                                (upperHalf && ((dropped[wIdx] & (1L << zShift)) == 0L)) ? 0 : 16;
                        markFaceRect(mask, baseOff + 4, pz, pz, py, py);
                    }
                }
            }
            if (needSouth) {
                int wIdx = (cy << 2) | 3;
                int zShift = 3 << 4;
                for (int cx = 0; cx < 16; cx++) {
                    if (isExactGrid16BoundaryOccluder(solid, fluid, optY, wIdx, zShift, cx, 15)) {
                        int baseOff =
                                (upperHalf && ((dropped[wIdx] & (1L << (zShift | cx))) == 0L))
                                        ? 0
                                        : 16;
                        int px = ox + (cx >>> 1);
                        markFaceRect(mask, baseOff + 8, px, px, py, py);
                    }
                }
            }
            if (needNorth) {
                int wIdx = cy << 2;
                for (int cx = 0; cx < 16; cx++) {
                    if (isExactGrid16BoundaryOccluder(solid, fluid, optY, wIdx, 0, cx, 0)) {
                        int baseOff = (upperHalf && ((dropped[wIdx] & (1L << cx)) == 0L)) ? 0 : 16;
                        int px = ox + (cx >>> 1);
                        markFaceRect(mask, baseOff + 12, px, px, py, py);
                    }
                }
            }
        }
    }

    private static boolean isExactGrid16BoundaryOccluder(
            long[] solid4096, long[] fluid4096, long optY, int wIdx, int zShift, int cx, int cz) {
        long bit16 = 1L << (zShift | cx);
        if ((fluid4096[wIdx] & bit16) != 0L) {
            return true;
        }
        if ((solid4096[wIdx] & bit16) == 0L) {
            return false;
        }
        long optBit = 1L << (((cz >>> 1) << 3) | (cx >>> 1));
        return (optY & optBit) == 0L;
    }

    private static void markSummary8SidecarForGrid16Child(
            long[] mask,
            int ox,
            int oy,
            int oz,
            boolean needWest,
            boolean needEast,
            boolean needNorth,
            boolean needSouth,
            RollupScratch scratch) {
        for (int cy = 0; cy < 8; cy++) {
            long occ = (scratch.scSolid[cy] & ~scratch.scOptMask[cy]) | scratch.scFluid[cy];
            if (occ == 0L) {
                continue;
            }
            int py = oy + cy;
            if (needEast) {
                for (int cz = 0; cz < 8; cz++) {
                    if ((occ & (1L << ((cz << 3) | 7))) != 0L) {
                        markFaceRect(mask, 0, oz + cz, oz + cz, py, py);
                    }
                }
            }
            if (needWest) {
                for (int cz = 0; cz < 8; cz++) {
                    if ((occ & (1L << (cz << 3))) != 0L) {
                        markFaceRect(mask, 4, oz + cz, oz + cz, py, py);
                    }
                }
            }
            if (needSouth) {
                long row7 = occ >>> 56;
                for (int cx = 0; cx < 8; cx++) {
                    if ((row7 & (1L << cx)) != 0L) {
                        markFaceRect(mask, 8, ox + cx, ox + cx, py, py);
                    }
                }
            }
            if (needNorth) {
                long row0 = occ & 0xFFL;
                for (int cx = 0; cx < 8; cx++) {
                    if ((row0 & (1L << cx)) != 0L) {
                        markFaceRect(mask, 12, ox + cx, ox + cx, py, py);
                    }
                }
            }
        }
    }

    private static void markBoundaryBox(
            long[] mask, int baseOff, int x0, int x1, int y0, int y1, int z0, int z1) {
        if (x1 == 15) {
            markFaceRect(mask, baseOff, z0, z1, y0, y1);
        }
        if (x0 == 0) {
            markFaceRect(mask, baseOff + 4, z0, z1, y0, y1);
        }
        if (z1 == 15) {
            markFaceRect(mask, baseOff + 8, x0, x1, y0, y1);
        }
        if (z0 == 0) {
            markFaceRect(mask, baseOff + 12, x0, x1, y0, y1);
        }
    }

    private static void markFaceRect(long[] mask, int baseWord, int u0, int u1, int y0, int y1) {
        for (int y = y0; y <= y1; y++) {
            int wordIdx = baseWord + (y >>> 2);
            int yShift = (y & 3) << 4;
            for (int u = u0; u <= u1; u++) {
                mask[wordIdx] |= 1L << (yShift + u);
            }
        }
    }

    static MacroSectionMesher.CrossNodeBoundaryOracle createSuperNodeBoundaryOracle(
            long parentKey,
            int targetShift,
            Set<Long> knownColumns,
            Map<Long, long[]> edgeMasksByKey,
            Map<Long, Byte> parentOpaqueByKey) {
        return new MacroSectionMesher.CrossNodeBoundaryOracle() {
            @Override
            public boolean isOuterFluidFaceOccluded(int dir, int x, int y, int z, int selfDrop4) {
                return isOuterSuperNodeFluidOccluded(
                        parentKey,
                        targetShift,
                        dir,
                        x,
                        y,
                        z,
                        selfDrop4,
                        knownColumns,
                        edgeMasksByKey);
            }

            @Override
            public boolean isOuterSolidFaceOccluded(int dir, int x, int y, int z) {
                return isOuterSuperNodeSolidOccluded(
                        parentKey, targetShift, dir, x, y, z, parentOpaqueByKey);
            }
        };
    }

    static boolean isOuterSuperNodeSolidOccluded(
            long parentKey,
            int targetShift,
            int dir,
            int x,
            int y,
            int z,
            Map<Long, Byte> parentOpaqueByKey) {
        if (parentOpaqueByKey == null || dir < 0 || dir >= 6) {
            return false;
        }
        int dx = dir == 0 ? 1 : (dir == 1 ? -1 : 0);
        int dy = dir == 2 ? 1 : (dir == 3 ? -1 : 0);
        int dz = dir == 4 ? 1 : (dir == 5 ? -1 : 0);
        long nbKey =
                PackedNodeKey.pack(
                        targetShift,
                        PackedNodeKey.nx(parentKey) + dx,
                        PackedNodeKey.nz(parentKey) + dz,
                        PackedNodeKey.ny(parentKey) + dy);
        int nbOp = parentOpaqueByKey.getOrDefault(nbKey, (byte) 0) & 0xFF;
        if (nbOp == 0) {
            return false;
        }
        int ox = dir == 0 ? 0 : (dir == 1 ? 1 : ((x >>> 3) & 1));
        int oy = dir == 2 ? 0 : (dir == 3 ? 1 : ((y >>> 3) & 1));
        int oz = dir == 4 ? 0 : (dir == 5 ? 1 : ((z >>> 3) & 1));
        return ((nbOp >>> ((oy << 2) | (oz << 1) | ox)) & 1) != 0;
    }

    static boolean isOuterSuperNodeFluidOccluded(
            long parentKey,
            int targetShift,
            int dir,
            int x,
            int y,
            int z,
            int selfDrop4,
            Set<Long> knownColumns,
            Map<Long, long[]> edgeMasksByKey) {
        int nbNx = PackedNodeKey.nx(parentKey) + (dir == 0 ? 1 : (dir == 1 ? -1 : 0));
        int nbNz = PackedNodeKey.nz(parentKey) + (dir == 4 ? 1 : (dir == 5 ? -1 : 0));
        long colKey = (((long) nbNx) << 32) | (nbNz & 0xFFFFFFFFL);
        if (!knownColumns.contains(colKey)) {
            return true; // Unbaked frontier / isolated tile: keep outer fluid edge free of
            // curtains.
        }
        int ny = PackedNodeKey.ny(parentKey);
        long nbKey = PackedNodeKey.pack(targetShift, nbNx, nbNz, ny);
        long[] nbMask = edgeMasksByKey.get(nbKey);
        if (nbMask == null) {
            return false; // Known column has pure air at this elevation -> keep aqueduct/waterfall
            // outer wall!
        }
        int oppBaseWord =
                switch (dir) {
                    case 0 -> 4; // self +X touches neighbor -X
                    case 1 -> 0; // self -X touches neighbor +X
                    case 4 -> 12; // self +Z touches neighbor -Z
                    case 5 -> 8; // self -Z touches neighbor +Z
                    default -> 0;
                };
        int u = (dir == 0 || dir == 1) ? z : x;
        int bitPos = ((y & 3) << 4) + u;
        int wordOff = oppBaseWord + (y >>> 2);
        if (((nbMask[wordOff] >>> bitPos) & 1L) != 0L) {
            return true;
        }
        return selfDrop4 > 0 && ((nbMask[16 + wordOff] >>> bitPos) & 1L) != 0L;
    }

    static MacroVoxelDownsampler.DownsampledSection foldVolumetricOctantsViaPorterDuff(
            PageNodeEntry[] kids8,
            PageNodeEntry[] shift0Kids64,
            int targetLod,
            int pageFluidFallbackMat,
            MacroSectionMesher.CrossNodeBoundaryOracle boundaryOracle) {
        return foldVolumetricOctantsViaPorterDuff(
                kids8, shift0Kids64, targetLod, pageFluidFallbackMat, null, boundaryOracle);
    }

    static MacroVoxelDownsampler.DownsampledSection foldVolumetricOctantsViaPorterDuff(
            PageNodeEntry[] kids8,
            PageNodeEntry[] shift0Kids64,
            int targetLod,
            int pageFluidFallbackMat,
            int[] parentCards,
            MacroSectionMesher.CrossNodeBoundaryOracle boundaryOracle) {
        int clampedLod = Math.clamp(targetLod, 2, 4);
        RollupScratch scratch = ROLLUP_SCRATCH.get();
        MacroCellAggregator.MacroCellGridSoa parentGrid = scratch.parentGrid;
        parentGrid.reset(clampedLod, 16, 1 << clampedLod);
        Arrays.fill(scratch.opaqueCells, false);

        int groupCleanSolid = findFirstCleanSolidMat(kids8, shift0Kids64, scratch);
        long groupFallbackPacked =
                groupCleanSolid > 0 ? 0L : findGroupQuadFallbackPacked(kids8, shift0Kids64);
        int groupFluidMat =
                resolveGroupFluidFallbackMat(kids8, shift0Kids64, pageFluidFallbackMat, scratch);
        if (shift0Kids64 != null) {
            for (int ly = 0; ly < 4; ly++) {
                for (int lz = 0; lz < 4; lz++) {
                    for (int lx = 0; lx < 4; lx++) {
                        PageNodeEntry s0 = shift0Kids64[(ly << 4) | (lz << 2) | lx];
                        if (s0 != null) {
                            PageNodeEntry above =
                                    (ly < 3)
                                            ? shift0Kids64[((ly + 1) << 4) | (lz << 2) | lx]
                                            : null;
                            long topMask64 = extractBottomOccupiedMask64(above, scratch);
                            hydrateChildNodeIntoGrid(
                                    s0,
                                    1,
                                    8,
                                    groupCleanSolid,
                                    groupFallbackPacked,
                                    groupFluidMat,
                                    topMask64,
                                    scratch);
                            PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                                    scratch.childGrid,
                                    clampedLod,
                                    parentGrid,
                                    lx << 2,
                                    ly << 2,
                                    lz << 2,
                                    scratch.opaqueCells,
                                    scratch.deltaXzY2);
                        }
                    }
                }
            }
        }
        if (kids8 != null) {
            for (int oct = 0; oct < 8; oct++) {
                PageNodeEntry child = kids8[oct];
                if (child != null) {
                    int childLod = Math.clamp(child.lodLevel() & 0xFF, 1, 3);
                    long topMask64 =
                            (oct < 4) ? extractBottomOccupiedMask64(kids8[oct | 4], scratch) : 0L;
                    hydrateChildNodeIntoGrid(
                            child,
                            childLod,
                            16,
                            groupCleanSolid,
                            groupFallbackPacked,
                            groupFluidMat,
                            topMask64,
                            scratch);
                    PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                            scratch.childGrid,
                            clampedLod,
                            parentGrid,
                            (oct & 1) << 3,
                            ((oct >>> 2) & 1) << 3,
                            ((oct >>> 1) & 1) << 3,
                            scratch.opaqueCells,
                            scratch.deltaXzY2);
                }
            }
        }
        parentGrid.visibilityMask =
                SectionVisibilityBuilder.buildFromCellOpaque(16, scratch.opaqueCells);
        boolean offloadP0Glass = hasUnclippedP0Cards(parentCards, clampedLod);
        return MacroSectionMesher.emitMacroSectionSoa(
                clampedLod,
                parentGrid,
                null,
                null,
                null,
                0xFF79C05A,
                0xFF59AE30,
                false,
                boundaryOracle,
                offloadP0Glass);
    }

    static boolean hasUnclippedP0Cards(int[] cards, int lodLevel) {
        if (cards == null || cards.length == 0 || (lodLevel != 1 && lodLevel != 2)) {
            return false;
        }
        int p0Count = 0;
        for (int i = 0; i + 3 < cards.length; i += MacroCard16.INT_STRIDE) {
            if (MacroCard16.unpackPrio2(cards[i + 3]) == MacroCard16.PRIO_P0_GLASS_PORTAL) {
                p0Count++;
            }
        }
        return p0Count > 0 && p0Count < MacroStream1ProxyExtractor.maxCardsForLod(lodLevel);
    }

    private static int findFirstCleanSolidMat(
            PageNodeEntry[] kids8, PageNodeEntry[] shift0Kids64, RollupScratch scratch) {
        if (shift0Kids64 != null) {
            for (PageNodeEntry c : shift0Kids64) {
                int clean = MacroPillarMaterialPolicy.findCleanSolidMatInNode(c, scratch);
                if (clean > 0) {
                    return clean;
                }
            }
        }
        if (kids8 != null) {
            for (PageNodeEntry c : kids8) {
                int clean = MacroPillarMaterialPolicy.findCleanSolidMatInNode(c, scratch);
                if (clean > 0) {
                    return clean;
                }
            }
        }
        return 0;
    }

    private static long findGroupQuadFallbackPacked(
            PageNodeEntry[] kids8, PageNodeEntry[] shift0Kids64) {
        if (shift0Kids64 != null) {
            for (PageNodeEntry c : shift0Kids64) {
                long packed = findFirstQuadFallbackPacked(c);
                if (packed != 0L) {
                    return packed;
                }
            }
        }
        if (kids8 != null) {
            for (PageNodeEntry c : kids8) {
                long packed = findFirstQuadFallbackPacked(c);
                if (packed != 0L) {
                    return packed;
                }
            }
        }
        return 0L;
    }

    /**
     * Packs {@code [63] tinted | [47:32] matId | [31:0] argb} preferring horizontal side quads over
     * caps.
     */
    private static long findFirstQuadFallbackPacked(PageNodeEntry child) {
        if (child == null) {
            return 0L;
        }
        int[] vq = child.packedVoxelQuads();
        int[] pal = child.localBiomePalette();
        long capFallback = 0L;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int matId = w1 & 0xFFFF;
            if (matId <= 0) {
                continue;
            }
            boolean tinted = (w0 & QuadData.FLAG_BIOME_TINT) != 0;
            int biomeIdx = (w1 >>> 24) & 0xFF;
            int argb =
                    (tinted && pal != null && biomeIdx > 0 && biomeIdx < pal.length)
                            ? pal[biomeIdx]
                            : 0xFFFFFFFF;
            long packed =
                    (tinted ? Long.MIN_VALUE : 0L) | (((long) matId) << 32) | (argb & 0xFFFFFFFFL);
            int dir = (w0 >>> 20) & 0x7;
            if (dir != 2 && dir != 3) {
                return packed;
            }
            if (capFallback == 0L) {
                capFallback = packed;
            }
        }
        return capFallback;
    }

    private static long findCanopyFallbackPacked(
            PageNodeEntry child, int childFluidMat, RollupScratch scratch) {
        if (child == null) {
            return 0L;
        }
        int[] vq = child.packedVoxelQuads();
        int[] pal = child.localBiomePalette();
        boolean fine = child.fine1m();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            if ((w0 & QuadData.FLAG_BIOME_TINT) == 0
                    || (w1 & (QuadData.FLAG_MACRO_FLUID_INSET | QuadData.FLAG_FLORA_SPLAT)) != 0) {
                continue;
            }
            int matId = w1 & 0xFFFF;
            if (matId <= 0 || (childFluidMat > 0 && matId == childFluidMat)) {
                continue;
            }
            int cx = (w0 & 0xF) >>> (fine ? 1 : 0);
            int cy = ((w0 >>> 4) & 0xF) >>> (fine ? 1 : 0);
            int cz = ((w0 >>> 8) & 0xF) >>> (fine ? 1 : 0);
            if (cx < 8
                    && cy < 8
                    && cz < 8
                    && sidecarRoleAt(scratch, cx, cy, cz) == VolumetricSidecar.ROLE_CANOPY) {
                int biomeIdx = (w1 >>> 24) & 0xFF;
                int argb =
                        (pal != null && biomeIdx > 0 && biomeIdx < pal.length)
                                ? pal[biomeIdx]
                                : 0xFFFFFFFF;
                if (!isWhiteRgb(argb)) {
                    return (((long) matId) << 32) | (argb & 0xFFFFFFFFL);
                }
            }
        }
        return 0L;
    }

    private static boolean isWhiteRgb(int argb) {
        return (argb & 0x00FFFFFF) == 0x00FFFFFF;
    }

    static int findFirstPageFluidMat(List<PageNodeEntry> nodes, RollupScratch scratch) {
        if (nodes == null) {
            return 0;
        }
        for (int i = 0; i < nodes.size(); i++) {
            int found = findFluidMatInNode(nodes.get(i), scratch);
            if (found > 0) {
                return found;
            }
        }
        return 0;
    }

    private static int resolveGroupFluidFallbackMat(
            PageNodeEntry[] kids8,
            PageNodeEntry[] shift0Kids64,
            int pageFluidFallbackMat,
            RollupScratch scratch) {
        if (pageFluidFallbackMat > 0) {
            return pageFluidFallbackMat;
        }
        if (shift0Kids64 != null) {
            for (PageNodeEntry c : shift0Kids64) {
                int found = findFluidMatInNode(c, scratch);
                if (found > 0) {
                    return found;
                }
            }
        }
        if (kids8 != null) {
            for (PageNodeEntry c : kids8) {
                int found = findFluidMatInNode(c, scratch);
                if (found > 0) {
                    return found;
                }
            }
        }
        return 0;
    }

    private static int findFluidMatInNode(PageNodeEntry child, RollupScratch scratch) {
        if (child == null) {
            return 0;
        }
        int[] vq = child.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w1 = vq[q + 1];
            if ((w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0) {
                int m = w1 & 0xFFFF;
                if (m > 0) {
                    return m;
                }
            }
        }
        if (child.volumetricSidecar().length == 0
                || !VolumetricSidecar.decodeInto(
                        child.volumetricSidecar(),
                        scratch.scSolid,
                        scratch.scFluid,
                        scratch.scOptMask,
                        scratch.scOptWords)) {
            return 0;
        }
        boolean fine = child.fine1m();
        int[] pal = child.localBiomePalette();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            if ((w0 & QuadData.FLAG_BIOME_TINT) == 0 || (w1 & QuadData.FLAG_FLORA_SPLAT) != 0) {
                continue;
            }
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            int biomeIdx = (w1 >>> 24) & 0xFF;
            if (biomeIdx <= 0 || biomeIdx >= pal.length || !argbWaterLike(pal[biomeIdx])) {
                continue; // Exclude grass/foliage tints; water tints are blue-dominant.
            }
            int cx = (w0 & 0xF) >>> (fine ? 1 : 0);
            int cy = ((w0 >>> 4) & 0xF) >>> (fine ? 1 : 0);
            int cz = ((w0 >>> 8) & 0xF) >>> (fine ? 1 : 0);
            if (cx < 8 && cy < 8 && cz < 8) {
                long bit = 1L << ((cz << 3) | cx);
                if ((scratch.scFluid[cy] & bit) != 0L
                        && (scratch.scSolid[cy] & scratch.scFluid[cy] & bit) != 0L
                        && isSidecarFluidRoleCell(scratch, cx, cy, cz)) {
                    int m = w1 & 0xFFFF;
                    if (m > 0) {
                        return m;
                    }
                }
            }
        }
        return 0;
    }

    private static int findFluidArgbInNode(PageNodeEntry child, int childFluidMat) {
        if (child == null) {
            return 0xFF3F76E4;
        }
        int[] pal = child.localBiomePalette();
        int[] vq = child.packedVoxelQuads();
        int anyFluidArgb = 0;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            boolean isFluidQuad =
                    (w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0
                            || (childFluidMat > 0 && (w1 & 0xFFFF) == childFluidMat);
            if (!isFluidQuad || (w0 & QuadData.FLAG_BIOME_TINT) == 0) {
                continue;
            }
            int biomeIdx = (w1 >>> 24) & 0xFF;
            if (biomeIdx > 0 && biomeIdx < pal.length) {
                if (dir == 2) {
                    return pal[biomeIdx];
                }
                if (anyFluidArgb == 0) {
                    anyFluidArgb = pal[biomeIdx];
                }
            }
        }
        if (anyFluidArgb != 0) {
            return anyFluidArgb;
        }
        if (pal != null) {
            for (int i = 1; i < pal.length; i++) {
                if (argbWaterLike(pal[i])) {
                    return pal[i];
                }
            }
        }
        return 0xFF3F76E4;
    }

    private static boolean argbWaterLike(int argb) {
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        return b > r && b >= g;
    }

    private static boolean isSidecarFluidRoleCell(
            RollupScratch scratch, int targetX, int targetY, int targetZ) {
        return sidecarRoleAt(scratch, targetX, targetY, targetZ) == VolumetricSidecar.ROLE_FLUID;
    }

    static int sidecarRoleAt(RollupScratch scratch, int targetX, int targetY, int targetZ) {
        int bitPos = (targetZ << 3) | targetX;
        long bit = 1L << bitPos;
        if ((scratch.scOptMask[targetY] & bit) == 0L) {
            return -1;
        }
        int wordIdx = 0;
        for (int cy = 0; cy < targetY; cy++) {
            wordIdx += Long.bitCount(scratch.scOptMask[cy]);
        }
        long maskBefore = (bitPos == 0) ? 0L : (scratch.scOptMask[targetY] & (bit - 1L));
        wordIdx += Long.bitCount(maskBefore);
        return VolumetricSidecar.unpackRole4(scratch.scOptWords[wordIdx]);
    }

    private static long extractBottomOccupiedMask64(PageNodeEntry above, RollupScratch scratch) {
        if (above == null) {
            return 0L;
        }
        long mask64 = 0L;
        int fullOp = above.nodeFullOpaque8() & 0xFF;
        if ((fullOp & 0x0F) != 0) {
            for (int b = 0; b < 4; b++) {
                if ((fullOp & (1 << b)) != 0) {
                    int bx = (b & 1) << 2;
                    int bz = ((b >>> 1) & 1) << 2;
                    for (int dz = 0; dz < 4; dz++) {
                        mask64 |= (0xFL << ((bz + dz) << 3) + bx);
                    }
                }
            }
        }
        if (above.volumetricSidecar().length > 0
                && VolumetricSidecar.decodeInto(
                        above.volumetricSidecar(),
                        scratch.scSolid,
                        scratch.scFluid,
                        scratch.scOptMask,
                        scratch.scOptWords)) {
            mask64 |= scratch.scSolid[0] | scratch.scFluid[0];
        }
        return mask64;
    }

    private static void hydrateChildNodeIntoGrid(
            PageNodeEntry child,
            int childLod,
            int gridDim,
            int groupCleanSolidMat,
            long groupFallbackPacked,
            int groupFluidFallbackMat,
            long topNeighborBottomMask64,
            RollupScratch scratch) {
        int totalCells = gridDim * gridDim * gridDim;
        MacroCellAggregator.MacroCellGridSoa grid = scratch.childGrid;
        int cellDim = (gridDim == 16 && child.fine1m()) ? 1 : (1 << childLod);
        grid.reset(childLod, gridDim, cellDim);
        Arrays.fill(scratch.fromSidecar, 0, totalCells, false);
        Arrays.fill(scratch.quadSkyStamped, 0, totalCells, false);
        Arrays.fill(scratch.quadBestDrop, 0, totalCells, Integer.MAX_VALUE);
        Arrays.fill(scratch.quadAuthTop, 0, totalCells, false);

        int entrySky = (child.uniformLight() >>> 4) & 0xF;
        int[] vq = child.packedVoxelQuads();
        int[] pal = child.localBiomePalette();
        int childCleanSolid = MacroPillarMaterialPolicy.findCleanSolidMatInNode(child, scratch);
        int childFallbackMat;
        int fallbackTint6;
        int fallbackArgb;
        if (childCleanSolid > 0) {
            childFallbackMat = childCleanSolid;
            fallbackTint6 = 0;
            fallbackArgb = 0xFFFFFFFF;
        } else if (groupCleanSolidMat > 0) {
            childFallbackMat = groupCleanSolidMat;
            fallbackTint6 = 0;
            fallbackArgb = 0xFFFFFFFF;
        } else {
            long packed = findFirstQuadFallbackPacked(child);
            if (packed == 0L) {
                packed = groupFallbackPacked;
            }
            int m = (int) ((packed >>> 32) & 0xFFFFL);
            if (m > 0) {
                childFallbackMat = m;
                boolean tinted = packed < 0L;
                fallbackTint6 = tinted ? 0x3F : 0;
                fallbackArgb = tinted ? (int) packed : 0xFFFFFFFF;
            } else {
                childFallbackMat = 1;
                fallbackTint6 = 0;
                fallbackArgb = 0xFFFFFFFF;
            }
        }
        int childFluidMat = findFluidMatInNode(child, scratch);
        if (childFluidMat <= 0) {
            childFluidMat = groupFluidFallbackMat;
        }
        int childWaterArgb = findFluidArgbInNode(child, childFluidMat);
        boolean downscaleFine1mTo8 = (gridDim == 8 && child.fine1m());
        int defaultFluidTopDrop4 =
                (gridDim == 8)
                        ? findDefaultExposedFluidTopDrop4(child, childFluidMat, downscaleFine1mTo8)
                        : 0;
        boolean hasSidecar =
                child.volumetricSidecar().length > 0
                        && VolumetricSidecar.decodeInto(
                                child.volumetricSidecar(),
                                scratch.scSolid,
                                scratch.scFluid,
                                scratch.scOptMask,
                                scratch.scOptWords);
        boolean hasExactGrid16 =
                gridDim == 16
                        && hasSidecar
                        && VolumetricSidecar.decodeExactGrid16Masks(
                                child.volumetricSidecar(),
                                scratch.scSolid4096,
                                scratch.scFluid4096);
        long canopyPacked =
                hasSidecar ? findCanopyFallbackPacked(child, childFluidMat, scratch) : 0L;
        int canopyMat = (int) ((canopyPacked >>> 32) & 0xFFFFL);
        int canopyArgb = canopyMat > 0 ? (int) canopyPacked : 0xFFFFFFFF;

        if (gridDim == 8 && hasSidecar) {
            stampSidecarIntoGrid(
                    grid,
                    gridDim,
                    childFallbackMat,
                    fallbackTint6,
                    fallbackArgb,
                    canopyMat,
                    canopyArgb,
                    childFluidMat,
                    childWaterArgb,
                    defaultFluidTopDrop4,
                    topNeighborBottomMask64,
                    entrySky,
                    scratch);
        } else if (hasExactGrid16) {
            stampExactGrid16IntoGrid(
                    grid,
                    childFallbackMat,
                    fallbackTint6,
                    fallbackArgb,
                    canopyMat,
                    canopyArgb,
                    childFluidMat,
                    childWaterArgb,
                    topNeighborBottomMask64,
                    entrySky,
                    scratch);
        }

        int fullOp = child.nodeFullOpaque8() & 0xFF;
        if (fullOp != 0) {
            int subSize = gridDim >>> 1;
            int subShift = (gridDim == 8) ? 2 : 3;
            int baseFlags = MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID;
            for (int b = 0; b < 8; b++) {
                if ((fullOp & (1 << b)) == 0) {
                    continue;
                }
                int sx0 = (b & 1) << subShift;
                int sz0 = ((b >>> 1) & 1) << subShift;
                int sy0 = ((b >>> 2) & 1) << subShift;
                for (int ly = 0; ly < subSize; ly++) {
                    for (int lz = 0; lz < subSize; lz++) {
                        for (int lx = 0; lx < subSize; lx++) {
                            int idx = grid.index(sx0 + lx, sy0 + ly, sz0 + lz);
                            if (grid.flags[idx] == 0) {
                                grid.setUniformMats(
                                        idx, childFallbackMat, childFallbackMat, fallbackTint6);
                                grid.setCellMetrics(
                                        idx,
                                        baseFlags,
                                        fallbackArgb,
                                        fallbackArgb,
                                        fallbackArgb,
                                        3,
                                        0,
                                        0,
                                        0,
                                        1.0f,
                                        0.0f,
                                        1.0f,
                                        1.0f,
                                        1.0f,
                                        1.0f,
                                        1.0f,
                                        1.0f,
                                        0.0f);
                            }
                        }
                    }
                }
            }
        }

        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            int cx0 = w0 & 0xF;
            int cy0 = (w0 >>> 4) & 0xF;
            int cz0 = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int matId = w1 & 0xFFFF;
            boolean biomeTint = (w0 & QuadData.FLAG_BIOME_TINT) != 0;
            if (downscaleFine1mTo8) {
                matId =
                        MacroPillarMaterialPolicy.resolveFine1mDownscaleQuadMat(
                                vq, w0, dir, matId, biomeTint, hasSidecar, scratch);
            }
            boolean floraSplat = (w1 & QuadData.FLAG_FLORA_SPLAT) != 0 && dir == 2;
            int topDrop4 = (w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK;
            boolean isFluidInset = (w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0;
            boolean isFluidMat = isFluidInset || (childFluidMat > 0 && matId == childFluidMat);
            int porosityAo = (w1 >>> QuadData.POROSITY_AO2_SHIFT) & QuadData.POROSITY_AO2_MASK;
            int blk4 = QuadData.unpackMacroBlk4(w0);
            int sky4 = QuadData.unpackMacroSky4(w0);
            int biomeIdx = (w1 >>> 24) & 0xFF;
            int argb = (biomeIdx > 0 && biomeIdx < pal.length) ? pal[biomeIdx] : 0xFFFFFFFF;
            int spanX = (dir == 0 || dir == 1) ? 1 : w;
            int spanY = (dir == 2 || dir == 3) ? 1 : h;
            int spanZ = (dir == 0 || dir == 1) ? w : ((dir == 2 || dir == 3) ? h : 1);
            int qMinX = downscaleFine1mTo8 ? (cx0 >>> 1) : cx0;
            int qMinY = downscaleFine1mTo8 ? (cy0 >>> 1) : cy0;
            int qMinZ = downscaleFine1mTo8 ? (cz0 >>> 1) : cz0;
            int maxX =
                    downscaleFine1mTo8
                            ? Math.min(gridDim, ((cx0 + spanX - 1) >>> 1) + 1)
                            : Math.min(gridDim, cx0 + spanX);
            int maxY =
                    downscaleFine1mTo8
                            ? Math.min(gridDim, ((cy0 + spanY - 1) >>> 1) + 1)
                            : Math.min(gridDim, cy0 + spanY);
            int maxZ =
                    downscaleFine1mTo8
                            ? Math.min(gridDim, ((cz0 + spanZ - 1) >>> 1) + 1)
                            : Math.min(gridDim, cz0 + spanZ);
            for (int cy = qMinY; cy < maxY; cy++) {
                int effTopDrop4 = topDrop4;
                if (downscaleFine1mTo8) {
                    int topCell1m = Math.min(cy0 + spanY - 1, (cy << 1) + 1);
                    int lowerHalfOffset = ((topCell1m & 1) == 0) ? 8 : 0;
                    effTopDrop4 = Math.min(15, lowerHalfOffset + (topDrop4 >>> 1));
                }
                for (int cz = qMinZ; cz < maxZ; cz++) {
                    for (int cx = qMinX; cx < maxX; cx++) {
                        int idx = grid.index(cx, cy, cz);
                        boolean cellIsFluid =
                                isFluidMat
                                        || (scratch.fromSidecar[idx]
                                                && grid.isFluid(idx)
                                                && biomeTint
                                                && argbWaterLike(argb)
                                                && !floraSplat);
                        stampHydratedQuadCell(
                                grid,
                                scratch,
                                idx,
                                dir,
                                matId,
                                argb,
                                biomeTint,
                                floraSplat,
                                cellIsFluid,
                                isFluidInset,
                                effTopDrop4,
                                porosityAo,
                                blk4,
                                sky4);
                    }
                }
            }
        }
        if (gridDim == 16 && hasSidecar && !hasExactGrid16) {
            stampSidecarIntoGrid(
                    grid,
                    gridDim,
                    childFallbackMat,
                    fallbackTint6,
                    fallbackArgb,
                    canopyMat,
                    canopyArgb,
                    childFluidMat,
                    childWaterArgb,
                    0,
                    0L,
                    entrySky,
                    scratch);
        }
        stampP0MacroCardsIntoGrid(child, grid, gridDim, scratch);
    }

    /**
     * Stamps Stream-1 {@code P0} glass/ice/portal {@link MacroCard16} proxies back into the
     * hydrated child grid so {@code LOD 1} offloaded ice/glass surfaces retain both their real
     * material ID and {@code (sky4, blk4)} lighting across {@code LOD 2 -> LOD 3 -> LOD 4} after
     * cards are stripped.
     */
    private static void stampP0MacroCardsIntoGrid(
            PageNodeEntry child,
            MacroCellAggregator.MacroCellGridSoa grid,
            int gridDim,
            RollupScratch scratch) {
        int[] cards = child.macroCards16();
        if (cards == null || cards.length < MacroCard16.INT_STRIDE) {
            return;
        }
        int nodeExtentQ = (16 << PackedNodeKey.nodeShift(child.nodeKey())) << 2;
        int cellQ = Math.max(1, nodeExtentQ / Math.max(1, gridDim));
        for (int i = 0; i + MacroCard16.INT_STRIDE <= cards.length; i += MacroCard16.INT_STRIDE) {
            int w0 = cards[i];
            int w1 = cards[i + 1];
            int w2 = cards[i + 2];
            int w3 = cards[i + 3];
            if (MacroCard16.unpackPrio2(w3) != 0) {
                continue;
            }
            int orient = MacroCard16.unpackOrient3(w0);
            if (orient >= 6) {
                continue;
            }
            int matId = MacroCard16.unpackRuntimeMatId16(w1, w3);
            if (matId <= 0) {
                continue;
            }
            int oxQ = MacroCard16.unpackOxQ(w0);
            int oyQ = MacroCard16.unpackOyQ(w0);
            int ozQ = MacroCard16.unpackOzQ(w0);
            int spanUQ = MacroCard16.unpackSpanUQ(w1);
            int spanVQ = MacroCard16.unpackSpanVQ(w1);
            int x0, x1, y0, y1, z0, z1;
            switch (orient) {
                case 0 -> { // +X
                    int cx = Math.clamp((oxQ - 1) / cellQ, 0, gridDim - 1);
                    x0 = cx;
                    x1 = cx;
                    z0 = Math.clamp(ozQ / cellQ, 0, gridDim - 1);
                    z1 = Math.clamp((ozQ + spanUQ - 1) / cellQ, z0, gridDim - 1);
                    y0 = Math.clamp(oyQ / cellQ, 0, gridDim - 1);
                    y1 = Math.clamp((oyQ + spanVQ - 1) / cellQ, y0, gridDim - 1);
                }
                case 1 -> { // -X
                    int cx = Math.clamp(oxQ / cellQ, 0, gridDim - 1);
                    x0 = cx;
                    x1 = cx;
                    z0 = Math.clamp(ozQ / cellQ, 0, gridDim - 1);
                    z1 = Math.clamp((ozQ + spanUQ - 1) / cellQ, z0, gridDim - 1);
                    y0 = Math.clamp(oyQ / cellQ, 0, gridDim - 1);
                    y1 = Math.clamp((oyQ + spanVQ - 1) / cellQ, y0, gridDim - 1);
                }
                case 2 -> { // +Y
                    int cy = Math.clamp((oyQ - 1) / cellQ, 0, gridDim - 1);
                    y0 = cy;
                    y1 = cy;
                    x0 = Math.clamp(oxQ / cellQ, 0, gridDim - 1);
                    x1 = Math.clamp((oxQ + spanUQ - 1) / cellQ, x0, gridDim - 1);
                    z0 = Math.clamp(ozQ / cellQ, 0, gridDim - 1);
                    z1 = Math.clamp((ozQ + spanVQ - 1) / cellQ, z0, gridDim - 1);
                }
                case 3 -> { // -Y
                    int cy = Math.clamp(oyQ / cellQ, 0, gridDim - 1);
                    y0 = cy;
                    y1 = cy;
                    x0 = Math.clamp(oxQ / cellQ, 0, gridDim - 1);
                    x1 = Math.clamp((oxQ + spanUQ - 1) / cellQ, x0, gridDim - 1);
                    z0 = Math.clamp(ozQ / cellQ, 0, gridDim - 1);
                    z1 = Math.clamp((ozQ + spanVQ - 1) / cellQ, z0, gridDim - 1);
                }
                case 4 -> { // +Z
                    int cz = Math.clamp((ozQ - 1) / cellQ, 0, gridDim - 1);
                    z0 = cz;
                    z1 = cz;
                    x0 = Math.clamp(oxQ / cellQ, 0, gridDim - 1);
                    x1 = Math.clamp((oxQ + spanUQ - 1) / cellQ, x0, gridDim - 1);
                    y0 = Math.clamp(oyQ / cellQ, 0, gridDim - 1);
                    y1 = Math.clamp((oyQ + spanVQ - 1) / cellQ, y0, gridDim - 1);
                }
                default -> { // -Z
                    int cz = Math.clamp(ozQ / cellQ, 0, gridDim - 1);
                    z0 = cz;
                    z1 = cz;
                    x0 = Math.clamp(oxQ / cellQ, 0, gridDim - 1);
                    x1 = Math.clamp((oxQ + spanUQ - 1) / cellQ, x0, gridDim - 1);
                    y0 = Math.clamp(oyQ / cellQ, 0, gridDim - 1);
                    y1 = Math.clamp((oyQ + spanVQ - 1) / cellQ, y0, gridDim - 1);
                }
            }
            int tintRgb = MacroCard16.unpackTintRgb24(w2);
            int argb = 0xFF000000 | tintRgb;
            boolean tinted = tintRgb != 0xFFFFFF;
            int sky4 = MacroCard16.unpackSky4(w3);
            int blk4 = MacroCard16.unpackBlk4(w3);
            float skyVis = sky4 / 15.0f;
            int glassFlags =
                    MacroCellAggregator.FLAG_SOLID
                            | MacroCellAggregator.FLAG_STRUCTURE
                            | MacroCellAggregator.FLAG_GLASS;
            for (int cy = y0; cy <= y1; cy++) {
                for (int cz = z0; cz <= z1; cz++) {
                    for (int cx = x0; cx <= x1; cx++) {
                        int idx = grid.index(cx, cy, cz);
                        boolean emptyCell = grid.flags[idx] == 0;
                        boolean glassCell = grid.isGlass(idx);
                        if (!emptyCell && !glassCell) {
                            continue;
                        }
                        if (emptyCell || scratch.fromSidecar[idx]) {
                            grid.setUniformMats(idx, matId, matId, tinted ? 0x3F : 0);
                            grid.flags[idx] = (short) glassFlags;
                            grid.topArgb[idx] = argb;
                            grid.sideArgb[idx] = argb;
                            grid.volumeAlbedo[idx] = argb;
                            grid.porosityAo[idx] = 3;
                            if (emptyCell) {
                                grid.opacity[idx] = 0.65f;
                                grid.alphaX[idx] = 0.65f;
                                grid.alphaY[idx] = 0.65f;
                                grid.alphaZ[idx] = 0.65f;
                                grid.volumeFill[idx] = 0.65f;
                            }
                            scratch.fromSidecar[idx] = false;
                        } else {
                            grid.setFaceMat(idx, orient, matId);
                            grid.setFaceTinted(idx, orient, tinted);
                        }
                        grid.setFaceQuadStamped(idx, orient);
                        grid.recordFaceSky4(idx, orient, sky4);
                        grid.recordFaceBlk4(idx, orient, blk4);
                        if (!scratch.quadSkyStamped[idx]) {
                            grid.skyVis[idx] = skyVis;
                            scratch.quadSkyStamped[idx] = true;
                        } else {
                            grid.skyVis[idx] = Math.max(grid.skyVis[idx], skyVis);
                        }
                        int mergedHalo = Math.max(grid.haloBlkLight[idx] & 0xF, blk4);
                        grid.haloBlkLight[idx] = (byte) mergedHalo;
                        if (mergedHalo > grid.maxHaloBlkLight) {
                            grid.maxHaloBlkLight = mergedHalo;
                        }
                    }
                }
            }
        }
    }

    private static void populateFoldedOuterExposedMask(
            int[] packedVoxelQuads, long[] exposedOuterMask6) {
        Arrays.fill(exposedOuterMask6, 0L);
        for (int q = 0; q + 1 < packedVoxelQuads.length; q += 2) {
            int w0 = packedVoxelQuads[q];
            int dir = (w0 >>> 20) & 0x7;
            if (dir >= 6) {
                continue;
            }
            int cx0 = w0 & 0xF;
            int cy0 = (w0 >>> 4) & 0xF;
            int cz0 = (w0 >>> 8) & 0xF;
            boolean onOuter2mSlice =
                    switch (dir) {
                        case 0 -> (cx0 >>> 1) == 7;
                        case 1 -> (cx0 >>> 1) == 0;
                        case 2 -> (cy0 >>> 1) == 7;
                        case 3 -> (cy0 >>> 1) == 0;
                        case 4 -> (cz0 >>> 1) == 7;
                        case 5 -> (cz0 >>> 1) == 0;
                        default -> false;
                    };
            if (!onOuter2mSlice) {
                continue;
            }
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int u0 = (dir < 2) ? cz0 : cx0;
            int v0 = (dir == 2 || dir == 3) ? cz0 : cy0;
            int u2Min = u0 >>> 1;
            int u2Max = Math.min(7, (u0 + w - 1) >>> 1);
            int v2Min = v0 >>> 1;
            int v2Max = Math.min(7, (v0 + h - 1) >>> 1);
            long mask = exposedOuterMask6[dir];
            for (int v2 = v2Min; v2 <= v2Max; v2++) {
                int rowShift = v2 << 3;
                for (int u2 = u2Min; u2 <= u2Max; u2++) {
                    mask |= 1L << (rowShift | u2);
                }
            }
            exposedOuterMask6[dir] = mask;
        }
    }

    private static boolean isFoldedOuterFaceOccluded(
            long[] exposedOuterMask6, int dir, int x, int y, int z) {
        if (dir < 0 || dir >= 6) {
            return false;
        }
        int u2 = (dir < 2) ? z : x;
        int v2 = (dir == 2 || dir == 3) ? z : y;
        if (u2 < 0 || u2 >= 8 || v2 < 0 || v2 >= 8) {
            return true;
        }
        return ((exposedOuterMask6[dir] >>> ((v2 << 3) | u2)) & 1L) == 0L;
    }

    private static int findDefaultExposedFluidTopDrop4(
            PageNodeEntry child, int childFluidMat, boolean downscaleFine1mTo8) {
        if (child == null) {
            return 0;
        }
        int[] vq = child.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            int w0 = vq[q];
            int w1 = vq[q + 1];
            int dir = (w0 >>> 20) & 0x7;
            if (dir != 2) {
                continue;
            }
            boolean isFluidQuad =
                    (w1 & QuadData.FLAG_MACRO_FLUID_INSET) != 0
                            || (childFluidMat > 0 && (w1 & 0xFFFF) == childFluidMat);
            if (!isFluidQuad) {
                continue;
            }
            int topDrop4 = (w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK;
            if (!downscaleFine1mTo8) {
                return topDrop4;
            }
            int cy0 = (w0 >>> 4) & 0xF;
            int lowerHalfOffset = ((cy0 & 1) == 0) ? 8 : 0;
            return Math.min(15, lowerHalfOffset + (topDrop4 >>> 1));
        }
        return 0;
    }

    private static void stampExactGrid16IntoGrid(
            MacroCellAggregator.MacroCellGridSoa grid,
            int fallbackMat,
            int fallbackTint6,
            int fallbackArgb,
            int canopyMat,
            int canopyArgb,
            int fluidFallbackMat,
            int waterArgb,
            long topNeighborBottomMask64,
            int entrySky,
            RollupScratch scratch) {
        long[] opt8 = scratch.scOptMask;
        int[] optWords = scratch.scOptWords;
        int[] optByCell = scratch.scOptByCell512;
        int wordCursor = 0;
        for (int py = 0; py < 8; py++) {
            int yBase = py << 6;
            long om = opt8[py];
            for (int pz = 0; pz < 8; pz++) {
                int zBase = yBase | (pz << 3);
                for (int px = 0; px < 8; px++) {
                    int bitPos = (pz << 3) | px;
                    optByCell[zBase | px] =
                            ((om & (1L << bitPos)) != 0L)
                                    ? optWords[wordCursor++]
                                    : VolumetricSidecar.DEFAULT_FULL_SOLID_WORD;
                }
            }
        }
        long[] solid4096 = scratch.scSolid4096;
        long[] fluid4096 = scratch.scFluid4096;
        for (int cy = 0; cy < 16; cy++) {
            int pyBase = (cy >>> 1) << 6;
            for (int cz = 0; cz < 16; cz++) {
                int wIdx = (cy << 2) | (cz >>> 2);
                long sWord = solid4096[wIdx];
                long fWord = fluid4096[wIdx];
                if ((sWord | fWord) == 0L) {
                    continue;
                }
                int zShift = (cz & 3) << 4;
                int pzBase = pyBase | ((cz >>> 1) << 3);
                long aboveOccWord =
                        (cy < 15)
                                ? (solid4096[((cy + 1) << 2) | (cz >>> 2)]
                                        | fluid4096[((cy + 1) << 2) | (cz >>> 2)])
                                : 0L;
                for (int cx = 0; cx < 16; cx++) {
                    long bit16 = 1L << (zShift | cx);
                    boolean isSolid = (sWord & bit16) != 0L;
                    boolean isFluid = (fWord & bit16) != 0L;
                    if (!isSolid && !isFluid) {
                        continue;
                    }
                    int word = optByCell[pzBase | (cx >>> 1)];
                    int role = VolumetricSidecar.unpackRole4(word);
                    int emit = VolumetricSidecar.unpackSelfEmit4(word);
                    int halo = VolumetricSidecar.unpackHaloBlk4(word);
                    int flags = MacroCellAggregator.FLAG_SOLID;
                    boolean fluidCell = isFluid;
                    boolean exposedWater = false;
                    boolean exposedGlass = false;
                    if (fluidCell) {
                        flags |=
                                MacroCellAggregator.FLAG_FLUID
                                        | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID;
                        if (cy < 15) {
                            exposedWater = (aboveOccWord & bit16) == 0L;
                        } else {
                            long topBit64 = 1L << (((cz >>> 1) << 3) | (cx >>> 1));
                            exposedWater = (topNeighborBottomMask64 & topBit64) == 0L;
                        }
                        if (exposedWater) {
                            flags |=
                                    MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                            | MacroCellAggregator.FLAG_FLUID_INSET;
                        }
                    } else if (role == VolumetricSidecar.ROLE_GLASS) {
                        flags |=
                                MacroCellAggregator.FLAG_STRUCTURE | MacroCellAggregator.FLAG_GLASS;
                        exposedGlass =
                                (cy < 15)
                                        ? ((aboveOccWord & bit16) == 0L)
                                        : ((topNeighborBottomMask64
                                                        & (1L << (((cz >>> 1) << 3) | (cx >>> 1))))
                                                == 0L);
                    } else if (role == VolumetricSidecar.ROLE_CANOPY) {
                        flags |= MacroCellAggregator.FLAG_CANOPY;
                    } else if (role == VolumetricSidecar.ROLE_STRUCTURE) {
                        flags |= MacroCellAggregator.FLAG_STRUCTURE;
                    } else if (role == VolumetricSidecar.ROLE_VERTICAL_LOG) {
                        flags |=
                                MacroCellAggregator.FLAG_TERRAIN_SOLID
                                        | MacroCellAggregator.FLAG_VERTICAL_LOG;
                    } else {
                        flags |=
                                MacroCellAggregator.FLAG_TERRAIN_SOLID
                                        | (role == VolumetricSidecar.ROLE_FLORA
                                                ? MacroCellAggregator.FLAG_FLORA_SPLATTED
                                                : 0);
                    }
                    float ax = VolumetricSidecar.unpackAlphaX4(word) / 15.0f;
                    float ay = VolumetricSidecar.unpackAlphaY4(word) / 15.0f;
                    float az = VolumetricSidecar.unpackAlphaZ4(word) / 15.0f;
                    float fill = VolumetricSidecar.unpackSigmaOrFill4(word) / 15.0f;
                    int effHalo = Math.max(emit, halo);
                    float sv = (exposedWater || exposedGlass) ? (entrySky / 15.0f) : 0.0f;
                    float sigma =
                            (role == VolumetricSidecar.ROLE_CANOPY)
                                    ? (float) -Math.log(Math.max(0.05, 1.0 - ay))
                                    : 0f;
                    int cellMat =
                            resolveSidecarCellMat(
                                    fluidCell, role, fallbackMat, canopyMat, fluidFallbackMat);
                    int tint6 = resolveSidecarCellTint6(fluidCell, role, fallbackTint6, canopyMat);
                    int argb =
                            resolveSidecarCellArgb(
                                    fluidCell,
                                    role,
                                    fallbackArgb,
                                    canopyMat,
                                    canopyArgb,
                                    waterArgb);
                    int cluster =
                            emit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD ? 1 : 0;
                    int idx = grid.index(cx, cy, cz);
                    grid.setUniformMats(idx, cellMat, cellMat, tint6);
                    grid.setCellMetrics(
                            idx,
                            flags,
                            argb,
                            argb,
                            argb,
                            fluidCell ? 0 : 3,
                            emit,
                            effHalo,
                            cluster,
                            0,
                            exposedWater ? entrySky : 0,
                            Math.max(fill, Math.max(ax, Math.max(ay, az))),
                            sv,
                            fluidCell ? MacroCellAggregator.DEFAULT_FLUID_ALPHA : 0f,
                            fluidCell ? 0.72f : 0f,
                            ax,
                            ay,
                            az,
                            fill,
                            sigma);
                    scratch.fromSidecar[idx] = true;
                }
            }
        }
    }

    private static int resolveSidecarCellMat(
            boolean fluidCell, int role, int fallbackMat, int canopyMat, int fluidFallbackMat) {
        if (fluidCell) {
            return fluidFallbackMat > 0 ? fluidFallbackMat : fallbackMat;
        }
        return (role == VolumetricSidecar.ROLE_CANOPY && canopyMat > 0) ? canopyMat : fallbackMat;
    }

    private static int resolveSidecarCellTint6(
            boolean fluidCell, int role, int fallbackTint6, int canopyMat) {
        if (fluidCell || (role == VolumetricSidecar.ROLE_CANOPY && canopyMat > 0)) {
            return 0x3F;
        }
        return fallbackTint6;
    }

    private static int resolveSidecarCellArgb(
            boolean fluidCell,
            int role,
            int fallbackArgb,
            int canopyMat,
            int canopyArgb,
            int waterArgb) {
        if (fluidCell) {
            return waterArgb;
        }
        return (role == VolumetricSidecar.ROLE_CANOPY && canopyMat > 0) ? canopyArgb : fallbackArgb;
    }

    static void hydrateGridFromSidecar(
            byte[] sidecarBytes,
            MacroCellAggregator.MacroCellGridSoa grid,
            int fallbackMat,
            int waterArgb) {
        RollupScratch scratch = ROLLUP_SCRATCH.get();
        Arrays.fill(scratch.scSolid, 0L);
        Arrays.fill(scratch.scFluid, 0L);
        Arrays.fill(scratch.scOptMask, 0L);
        Arrays.fill(
                scratch.fromSidecar,
                0,
                Math.min(
                        scratch.fromSidecar.length,
                        grid.cellsPerAxis * grid.cellsPerAxis * grid.cellsPerAxis),
                false);
        if (sidecarBytes == null
                || sidecarBytes.length == 0
                || !VolumetricSidecar.decodeInto(
                        sidecarBytes,
                        scratch.scSolid,
                        scratch.scFluid,
                        scratch.scOptMask,
                        scratch.scOptWords)) {
            return;
        }
        stampSidecarIntoGrid(
                grid,
                grid.cellsPerAxis,
                fallbackMat,
                0,
                0xFFFFFFFF,
                0,
                0xFFFFFFFF,
                fallbackMat,
                waterArgb,
                0,
                0L,
                0,
                scratch);
    }

    private static void stampSidecarIntoGrid(
            MacroCellAggregator.MacroCellGridSoa grid,
            int gridDim,
            int fallbackMat,
            int fallbackTint6,
            int fallbackArgb,
            int canopyMat,
            int canopyArgb,
            int fluidFallbackMat,
            int waterArgb,
            int defaultFluidTopDrop4,
            long topNeighborBottomMask64,
            int entrySky,
            RollupScratch scratch) {
        long[] solid8 = scratch.scSolid;
        long[] fluid8 = scratch.scFluid;
        long[] opt8 = scratch.scOptMask;
        int[] optWords = scratch.scOptWords;
        int wordCursor = 0;
        for (int cy = 0; cy < 8; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    int bitPos = (cz << 3) | cx;
                    long bit = 1L << bitPos;
                    boolean hasOpt = (opt8[cy] & bit) != 0L;
                    int word =
                            hasOpt
                                    ? optWords[wordCursor++]
                                    : VolumetricSidecar.DEFAULT_FULL_SOLID_WORD;
                    boolean isSolid = (solid8[cy] & bit) != 0L;
                    boolean isFluid = (fluid8[cy] & bit) != 0L;
                    int role = VolumetricSidecar.unpackRole4(word);
                    int emit = VolumetricSidecar.unpackSelfEmit4(word);
                    int halo = VolumetricSidecar.unpackHaloBlk4(word);
                    if (!isSolid
                            && !isFluid
                            && emit < MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD) {
                        continue;
                    }
                    int flags = MacroCellAggregator.FLAG_SOLID;
                    boolean exposedWater = false;
                    boolean exposedGlass = false;
                    boolean fluidCell = isFluid || role == VolumetricSidecar.ROLE_FLUID;
                    if (fluidCell) {
                        flags |=
                                MacroCellAggregator.FLAG_FLUID
                                        | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID;
                        exposedWater =
                                (cy == 7)
                                        ? ((topNeighborBottomMask64 & bit) == 0L)
                                        : (((solid8[cy + 1] | fluid8[cy + 1]) & bit) == 0L);
                        if (exposedWater) {
                            flags |=
                                    MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                            | MacroCellAggregator.FLAG_FLUID_INSET;
                        }
                        long occLayer = solid8[cy] | fluid8[cy];
                        boolean sideAir =
                                (cx < 7 && (occLayer & (1L << ((cz << 3) | (cx + 1)))) == 0L)
                                        || (cx > 0
                                                && (occLayer & (1L << ((cz << 3) | (cx - 1))))
                                                        == 0L)
                                        || (cz < 7
                                                && (occLayer & (1L << (((cz + 1) << 3) | cx)))
                                                        == 0L)
                                        || (cz > 0
                                                && (occLayer & (1L << (((cz - 1) << 3) | cx)))
                                                        == 0L);
                        if (sideAir) {
                            flags |= MacroCellAggregator.FLAG_FLUID_SIDE_EXPOSED;
                        }
                    } else if (role == VolumetricSidecar.ROLE_GLASS) {
                        flags |=
                                MacroCellAggregator.FLAG_STRUCTURE | MacroCellAggregator.FLAG_GLASS;
                        exposedGlass =
                                (cy == 7)
                                        ? ((topNeighborBottomMask64 & bit) == 0L)
                                        : (((solid8[cy + 1] | fluid8[cy + 1]) & bit) == 0L);
                    } else if (role == VolumetricSidecar.ROLE_CANOPY) {
                        flags |= MacroCellAggregator.FLAG_CANOPY;
                    } else if (role == VolumetricSidecar.ROLE_STRUCTURE) {
                        flags |= MacroCellAggregator.FLAG_STRUCTURE;
                    } else if (role == VolumetricSidecar.ROLE_VERTICAL_LOG) {
                        flags |=
                                MacroCellAggregator.FLAG_TERRAIN_SOLID
                                        | MacroCellAggregator.FLAG_VERTICAL_LOG;
                    } else {
                        flags |=
                                MacroCellAggregator.FLAG_TERRAIN_SOLID
                                        | (role == VolumetricSidecar.ROLE_FLORA
                                                ? MacroCellAggregator.FLAG_FLORA_SPLATTED
                                                : 0);
                    }
                    float ax = VolumetricSidecar.unpackAlphaX4(word) / 15.0f;
                    float ay = VolumetricSidecar.unpackAlphaY4(word) / 15.0f;
                    float az = VolumetricSidecar.unpackAlphaZ4(word) / 15.0f;
                    float fill = VolumetricSidecar.unpackSigmaOrFill4(word) / 15.0f;
                    int effHalo = Math.max(emit, halo);
                    float sv = (exposedWater || exposedGlass) ? (entrySky / 15.0f) : 0.0f;
                    float sigma =
                            (role == VolumetricSidecar.ROLE_CANOPY)
                                    ? (float) -Math.log(Math.max(0.05, 1.0 - ay))
                                    : 0f;
                    int cellMat =
                            resolveSidecarCellMat(
                                    fluidCell, role, fallbackMat, canopyMat, fluidFallbackMat);
                    int tint6 = resolveSidecarCellTint6(fluidCell, role, fallbackTint6, canopyMat);
                    int argb =
                            resolveSidecarCellArgb(
                                    fluidCell,
                                    role,
                                    fallbackArgb,
                                    canopyMat,
                                    canopyArgb,
                                    waterArgb);
                    int cluster =
                            emit >= MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD ? 1 : 0;
                    if (gridDim == 8) {
                        int idx = grid.index(cx, cy, cz);
                        int sidecarDrop4 = (fluidCell && exposedWater) ? defaultFluidTopDrop4 : 0;
                        grid.setUniformMats(idx, cellMat, cellMat, tint6);
                        grid.setCellMetrics(
                                idx,
                                flags,
                                argb,
                                argb,
                                argb,
                                fluidCell ? 0 : 3,
                                emit,
                                effHalo,
                                cluster,
                                sidecarDrop4,
                                exposedWater ? entrySky : 0,
                                Math.max(fill, Math.max(ax, Math.max(ay, az))),
                                sv,
                                fluidCell ? MacroCellAggregator.DEFAULT_FLUID_ALPHA : 0f,
                                fluidCell ? 0.72f : 0f,
                                ax,
                                ay,
                                az,
                                fill,
                                sigma);
                        scratch.fromSidecar[idx] = true;
                    } else {
                        int bx = cx << 1;
                        int by = cy << 1;
                        int bz = cz << 1;
                        for (int dy = 0; dy < 2; dy++) {
                            for (int dz = 0; dz < 2; dz++) {
                                for (int dx = 0; dx < 2; dx++) {
                                    int idx = grid.index(bx + dx, by + dy, bz + dz);
                                    if (grid.flags[idx] != 0) {
                                        grid.alphaX[idx] = ax;
                                        grid.alphaY[idx] = ay;
                                        grid.alphaZ[idx] = az;
                                        grid.volumeFill[idx] = fill;
                                        grid.sigmaTotal[idx] = sigma;
                                        grid.haloBlkLight[idx] =
                                                (byte)
                                                        Math.max(
                                                                grid.haloBlkLight[idx] & 0xF,
                                                                effHalo);
                                        if (effHalo > grid.maxHaloBlkLight) {
                                            grid.maxHaloBlkLight = effHalo;
                                        }
                                        grid.flags[idx] |=
                                                (short)
                                                        (flags
                                                                & (MacroCellAggregator
                                                                                .FLAG_STRUCTURE
                                                                        | MacroCellAggregator
                                                                                .FLAG_GLASS
                                                                        | MacroCellAggregator
                                                                                .FLAG_CANOPY
                                                                        | MacroCellAggregator
                                                                                .FLAG_VERTICAL_LOG));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static void stampHydratedQuadCell(
            MacroCellAggregator.MacroCellGridSoa grid,
            RollupScratch scratch,
            int idx,
            int dir,
            int matId,
            int argb,
            boolean biomeTint,
            boolean floraSplat,
            boolean isFluid,
            boolean isFluidInset,
            int topDrop4,
            int porosityAo,
            int blk4,
            int sky4) {
        float skyVis = sky4 / 15.0f;
        boolean sideExposedFluid = isFluid && (dir == 0 || dir == 1 || dir == 4 || dir == 5);
        int roleMask =
                isFluid
                        ? (MacroCellAggregator.FLAG_FLUID
                                | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                                | (isFluidInset
                                        ? (MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                                | MacroCellAggregator.FLAG_FLUID_INSET)
                                        : 0)
                                | (sideExposedFluid
                                        ? MacroCellAggregator.FLAG_FLUID_SIDE_EXPOSED
                                        : 0))
                        : MacroCellAggregator.FLAG_TERRAIN_SOLID;
        int dropScore = (topDrop4 << 1) + (isFluid ? 1 : 0);
        int prevFlags = grid.flags[idx];
        boolean hasSidecarVol = scratch.fromSidecar[idx];
        if (prevFlags == 0) {
            int f =
                    MacroCellAggregator.FLAG_SOLID
                            | roleMask
                            | (floraSplat ? MacroCellAggregator.FLAG_FLORA_SPLATTED : 0);
            if (isFluid) {
                grid.setUniformMats(idx, matId, matId, biomeTint ? 0x3F : 0);
            } else {
                grid.setUniformMats(idx, 0, 0, 0);
                grid.setFaceMat(idx, dir, matId);
                grid.setFaceTinted(idx, dir, biomeTint);
            }
            grid.setFaceQuadStamped(idx, dir);
            int inferredSelfEmit =
                    blk4 >= MacroVoxelDownsampler.NIGHT_EMISSIVE_MAX_THRESHOLD ? blk4 : 0;
            grid.setCellMetrics(
                    idx,
                    f,
                    argb,
                    argb,
                    argb,
                    porosityAo,
                    inferredSelfEmit,
                    blk4,
                    inferredSelfEmit > 0 ? 1 : 0,
                    topDrop4,
                    isFluid ? sky4 : 0,
                    1.0f,
                    skyVis,
                    isFluid ? MacroCellAggregator.DEFAULT_FLUID_ALPHA : 0f,
                    isFluid ? 0.72f : 0f,
                    1.0f,
                    1.0f,
                    1.0f,
                    1.0f,
                    0.0f);
            grid.recordFaceSky4(idx, dir, sky4);
            grid.recordFaceBlk4(idx, dir, blk4);
            scratch.quadBestDrop[idx] = dropScore;
            scratch.quadAuthTop[idx] = (dir == 2);
            scratch.quadSkyStamped[idx] = true;
            return;
        }
        int preserveFlags =
                hasSidecarVol
                        ? (prevFlags
                                & (MacroCellAggregator.FLAG_STRUCTURE
                                        | MacroCellAggregator.FLAG_GLASS
                                        | MacroCellAggregator.FLAG_CANOPY
                                        | MacroCellAggregator.FLAG_VERTICAL_LOG))
                        : 0;
        boolean prevIsFluid = (prevFlags & MacroCellAggregator.FLAG_FLUID) != 0;
        if (dir == 2) {
            boolean replaceTop =
                    !scratch.quadAuthTop[idx]
                            || dropScore < scratch.quadBestDrop[idx]
                            || (dropScore == scratch.quadBestDrop[idx] && prevIsFluid && !isFluid);
            if (replaceTop) {
                if (isFluid) {
                    if (!scratch.quadAuthTop[idx]
                            && scratch.quadBestDrop[idx] == Integer.MAX_VALUE) {
                        grid.setUniformMats(idx, matId, matId, biomeTint ? 0x3F : 0);
                    } else {
                        grid.setFaceMat(idx, 2, matId);
                        grid.setFaceTinted(idx, 2, biomeTint);
                        if (biomeTint) {
                            for (int sd = 0; sd < 6; sd++) {
                                if (sd != 2 && sd != 3) {
                                    grid.setFaceMat(idx, sd, matId);
                                    grid.setFaceTinted(idx, sd, true);
                                }
                            }
                        }
                    }
                    if (biomeTint) {
                        grid.sideArgb[idx] = argb;
                    }
                } else {
                    grid.setFaceMat(idx, 2, matId);
                    grid.setFaceTinted(idx, 2, biomeTint);
                }
                grid.setFaceQuadStamped(idx, 2);
                int cleared =
                        prevFlags
                                & ~(MacroCellAggregator.FLAG_FLUID
                                        | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                                        | MacroCellAggregator.FLAG_FLUID_INSET
                                        | MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                        | MacroCellAggregator.FLAG_FLUID_SIDE_EXPOSED
                                        | MacroCellAggregator.FLAG_TERRAIN_SOLID
                                        | MacroCellAggregator.FLAG_FLORA_SPLATTED);
                int keepSideExposed =
                        isFluid ? (prevFlags & MacroCellAggregator.FLAG_FLUID_SIDE_EXPOSED) : 0;
                grid.flags[idx] =
                        (short)
                                (cleared
                                        | preserveFlags
                                        | roleMask
                                        | keepSideExposed
                                        | (floraSplat
                                                ? MacroCellAggregator.FLAG_FLORA_SPLATTED
                                                : 0));
                if (!biomeTint || !isWhiteRgb(argb) || isWhiteRgb(grid.topArgb[idx])) {
                    grid.topArgb[idx] = argb;
                }
                grid.topDrop4[idx] = (byte) (topDrop4 & 0xF);
                grid.porosityAo[idx] = (byte) (porosityAo & 0xFF);
                if (isFluid) {
                    grid.exposedWaterTopSky[idx] = (byte) sky4;
                }
                scratch.quadBestDrop[idx] = dropScore;
                scratch.quadAuthTop[idx] = true;
            }
        } else {
            if (!isFluid || prevIsFluid) {
                if (isFluid
                        && !scratch.quadAuthTop[idx]
                        && scratch.quadBestDrop[idx] == Integer.MAX_VALUE) {
                    grid.setUniformMats(idx, matId, matId, biomeTint ? 0x3F : 0);
                } else {
                    grid.setFaceMat(idx, dir, matId);
                    grid.setFaceTinted(idx, dir, biomeTint);
                }
                grid.setFaceQuadStamped(idx, dir);
                if (sideExposedFluid) {
                    grid.flags[idx] |= (short) MacroCellAggregator.FLAG_FLUID_SIDE_EXPOSED;
                }
                if (biomeTint) {
                    if (!isWhiteRgb(argb) || isWhiteRgb(grid.sideArgb[idx])) {
                        grid.sideArgb[idx] = argb;
                    }
                    if (!isWhiteRgb(argb) && isWhiteRgb(grid.topArgb[idx])) {
                        grid.topArgb[idx] = argb;
                    }
                } else if (dir != 3 && (grid.faceTintMask(idx) & 0b111011) == 0) {
                    grid.sideArgb[idx] = argb;
                }
            }
            boolean prevExposedWater =
                    prevIsFluid && (prevFlags & MacroCellAggregator.FLAG_EXPOSED_WATER_TOP) != 0;
            if (!scratch.quadAuthTop[idx]
                    && dropScore < scratch.quadBestDrop[idx]
                    && !(prevExposedWater && !isFluid)) {
                int cleared =
                        (grid.flags[idx] & 0xFFFF)
                                & ~(MacroCellAggregator.FLAG_FLUID
                                        | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                                        | MacroCellAggregator.FLAG_FLUID_INSET
                                        | MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                        | MacroCellAggregator.FLAG_TERRAIN_SOLID);
                grid.flags[idx] = (short) (cleared | preserveFlags | roleMask);
                grid.topDrop4[idx] = (byte) (topDrop4 & 0xF);
                scratch.quadBestDrop[idx] = dropScore;
            }
            if (!scratch.quadAuthTop[idx]) {
                grid.porosityAo[idx] = (byte) Math.max(grid.porosityAo[idx] & 0xFF, porosityAo);
            }
        }
        grid.recordFaceSky4(idx, dir, sky4);
        grid.recordFaceBlk4(idx, dir, blk4);
        int mergedHalo = Math.max(grid.haloBlkLight[idx] & 0xF, blk4 & 0xF);
        grid.haloBlkLight[idx] = (byte) mergedHalo;
        if (mergedHalo > grid.maxHaloBlkLight) {
            grid.maxHaloBlkLight = mergedHalo;
        }
        if (!hasSidecarVol && blk4 >= MacroVoxelDownsampler.NIGHT_EMISSIVE_MAX_THRESHOLD) {
            int mergedEmit = Math.max(grid.emittedLight[idx] & 0xF, blk4 & 0xF);
            grid.emittedLight[idx] = (byte) mergedEmit;
            if (mergedEmit > grid.maxEmittedLight) {
                grid.maxEmittedLight = mergedEmit;
            }
        }
        if (!scratch.quadSkyStamped[idx]) {
            grid.skyVis[idx] = skyVis;
            scratch.quadSkyStamped[idx] = true;
        } else {
            grid.skyVis[idx] = Math.max(grid.skyVis[idx], skyVis);
        }
    }
}
