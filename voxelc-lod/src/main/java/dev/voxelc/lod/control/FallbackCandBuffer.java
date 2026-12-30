package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.Arrays;
import java.util.List;

/**
 * Zero-allocation primitive scratch buffers and pure stateless column collectors for fallback
 * {@code L1_2M} root admission.
 */
final class FallbackCandBuffer {
    static final int FLAG_ROOT_RESIDENT = 1;
    static final int FLAG_PRIORITY_HANDOFF = 2;

    int[] sx = new int[64];
    int[] sz = new int[64];
    int[] y0 = new int[64];
    int[] y1 = new int[64];
    byte[] flags = new byte[64];
    long[] sortKeys = new long[64];
    int size;

    void clear() {
        size = 0;
    }

    void add(
            int colSx,
            int colSz,
            int colY0,
            int colY1,
            double distSq,
            boolean rootIsResident,
            boolean priorityHandoff) {
        int idx = size;
        if (idx == sx.length) {
            int nextCap = sx.length << 1;
            sx = Arrays.copyOf(sx, nextCap);
            sz = Arrays.copyOf(sz, nextCap);
            y0 = Arrays.copyOf(y0, nextCap);
            y1 = Arrays.copyOf(y1, nextCap);
            flags = Arrays.copyOf(flags, nextCap);
            sortKeys = Arrays.copyOf(sortKeys, nextCap);
        }
        sx[idx] = colSx;
        sz[idx] = colSz;
        y0[idx] = colY0;
        y1[idx] = colY1;
        flags[idx] =
                (byte)
                        ((rootIsResident ? FLAG_ROOT_RESIDENT : 0)
                                | (priorityHandoff ? FLAG_PRIORITY_HANDOFF : 0));
        // Non-negative IEEE-754 float bits preserve strict ascending order; bit 62 puts
        // priorityHandoff first.
        long distBits = Float.floatToRawIntBits((float) Math.max(0.0, distSq)) & 0x7FFF_FFFFL;
        sortKeys[idx] =
                (priorityHandoff ? 0L : (1L << 62)) | (distBits << 31) | (idx & 0x7FFF_FFFFL);
        size = idx + 1;
    }

    static boolean collectFallbackColumnTickets(
            int sx,
            int sz,
            int y0,
            int y1,
            int rootShift,
            boolean rootIsResident,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedUpload> stagedCommitUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            boolean[] pendingWork,
            boolean[] outTruncated,
            List<UploadTicket> colTickets) {
        if ((rootShift >= 2
                        && CutSetUrgentSplitPlanner.hasActiveSuperInHorizontalColumn(
                                sx,
                                sz,
                                camera.minSecY(),
                                camera.maxSecY(),
                                rootShift,
                                cache,
                                uploadedKeySet,
                                hideSet,
                                retireSet))
                || ColumnLodAtomicityGuard.hasColumnMacroLodConflictForFallbackL1(
                        sx,
                        sz,
                        cache,
                        plannedUploads,
                        stagedCommitUploads,
                        hideSet,
                        unhideSet,
                        retireSet)) {
            return false;
        }
        boolean colHasL0 = mask.isColumnLiveLoaded(sx, sz);
        int lastL2Ny = Integer.MIN_VALUE;
        boolean lastL2Skip = false;
        colTickets.clear();
        for (int sy = y1 - 1; sy >= y0; sy--) {
            if (colHasL0 && mask.isL0Known(sx, sy, sz)) {
                continue;
            }
            int l2Ny = sy >> 2;
            if (l2Ny != lastL2Ny) {
                lastL2Ny = l2Ny;
                lastL2Skip =
                        CutSetUrgentSplitPlanner.isCoveredByActiveSuperAncestorOrSplitL2(
                                sx,
                                sy,
                                sz,
                                rootShift,
                                cache,
                                uploadedKeySet,
                                hideSet,
                                unhideSet,
                                retireSet);
                if (!lastL2Skip && rootIsResident && rootShift >= 2) {
                    long l2Canonical = PackedNodeKey.fromSection(2, sx, sy, sz);
                    if (dataSource.hasNodeData(l2Canonical, ResidencyTier.SUPER)
                            || dataSource.isDataLoadPending(l2Canonical, ResidencyTier.SUPER)) {
                        lastL2Skip = true;
                    }
                }
            }
            if (lastL2Skip) {
                continue;
            }
            long secCanonical = PackedNodeKey.packLod0(sx, sy, sz);
            long secTiered = PackedNodeKey.withTier(secCanonical, ResidencyTier.L1_2M);
            if (cache.isResident(secTiered)
                    || CutSetMaskSolver.containsKey(uploadedKeySet, secTiered)) {
                continue;
            }
            if (cache.isInQuarantine(secTiered)
                    || (!dataSource.hasNodeData(secCanonical, ResidencyTier.L1_2M)
                            && dataSource.isDataLoadPending(secCanonical, ResidencyTier.L1_2M))) {
                pendingWork[0] = true;
                if (outTruncated != null) {
                    outTruncated[0] = true;
                }
                break;
            }
            if (!dataSource.hasNodeData(secCanonical, ResidencyTier.L1_2M)) {
                continue;
            }
            colTickets.add(
                    CutSetMaskSolver.buildNativeTicket(
                            secCanonical,
                            ResidencyTier.L1_2M,
                            1,
                            0,
                            false,
                            frameIndex,
                            dataSource));
        }
        return !colTickets.isEmpty();
    }

    static void appendMissingPriorityHandoffColumns(
            PrimitiveLongHashSet priorityHandoffCols,
            PrimitiveLongHashSet seenPrioCols,
            int rootShift,
            LodDesiredField.CameraFieldInput camera,
            double maxFallbackDistSq,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            FallbackCandBuffer out) {
        int minSecY = camera.minSecY();
        int maxSecY = camera.maxSecY();
        int rootExt = 1 << rootShift;
        int minNy = Math.floorDiv(minSecY, rootExt);
        int maxNy = Math.floorDiv(maxSecY, rootExt);
        priorityHandoffCols.forEach(colKey -> {
            if (seenPrioCols.contains(colKey)) {
                return;
            }
            int sx = ColumnEmptyMaskTable.unpackColX(colKey);
            int sz = ColumnEmptyMaskTable.unpackColZ(colKey);
            double distSq =
                    CutSetMaskSolver.nearestHorizBoxDistSq(
                            sx * 16.0, sz * 16.0, 16.0, camera.camX(), camera.camZ());
            if (distSq > maxFallbackDistSq || !dataSource.hasAnyLod1InColumn(sx, sz)) {
                return;
            }
            if (rootShift <= 0) {
                out.add(sx, sz, minSecY, maxSecY + 1, distSq, false, true);
                return;
            }
            int nx = sx >> rootShift;
            int nz = sz >> rootShift;
            for (int ny = maxNy; ny >= minNy; ny--) {
                long rootCanon = PackedNodeKey.pack(rootShift, nx, nz, ny);
                long rootTiered = PackedNodeKey.withTier(rootCanon, ResidencyTier.SUPER);
                PyramidResidencyCache.NodeEntry rootEntry = cache.entry(rootTiered);
                boolean rootIsResident = false;
                if (rootEntry != null) {
                    if ((rootEntry.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                                    || (unhideSet != null
                                            && CutSetMaskSolver.containsKey(unhideSet, rootTiered)))
                            && !CutSetMaskSolver.containsKey(hideSet, rootTiered)
                            && !CutSetMaskSolver.containsKey(retireSet, rootTiered)) {
                        continue;
                    }
                    rootIsResident = true;
                } else if (CutSetMaskSolver.containsKey(uploadedKeySet, rootTiered)) {
                    continue;
                }
                int y0 = Math.max(minSecY, ny << rootShift);
                int y1 = Math.min(maxSecY + 1, (ny + 1) << rootShift);
                if (y0 < y1) {
                    out.add(sx, sz, y0, y1, distSq, rootIsResident, true);
                }
            }
        });
    }

    static void collectUncoveredResidentRootColumns(
            int sxStart,
            int sxEnd,
            int szStart,
            int szEnd,
            int y0,
            int y1,
            int rootShift,
            LodDesiredField.CameraFieldInput camera,
            double maxFallbackDistSq,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            boolean hasPrioSet,
            PrimitiveLongHashSet seenPrioCols,
            FallbackCandBuffer out) {
        for (int bx = sxStart; bx < sxEnd; bx += 4) {
            int bxEnd = Math.min(sxEnd, bx + 4);
            for (int bz = szStart; bz < szEnd; bz += 4) {
                int bzEnd = Math.min(szEnd, bz + 4);
                int uncovY0 = Integer.MAX_VALUE;
                int uncovY1 = Integer.MIN_VALUE;
                for (int sy4 = y0 & ~3; sy4 < y1; sy4 += 4) {
                    int sliceY0 = Math.max(y0, sy4);
                    int sliceY1 = Math.min(y1, sy4 + 4);
                    if (!CutSetUrgentSplitPlanner.isCoveredByActiveSuperAncestorOrSplitL2(
                            bx,
                            sliceY0,
                            bz,
                            rootShift,
                            cache,
                            uploadedKeySet,
                            hideSet,
                            unhideSet,
                            retireSet)) {
                        if (sliceY0 < uncovY0) {
                            uncovY0 = sliceY0;
                        }
                        if (sliceY1 > uncovY1) {
                            uncovY1 = sliceY1;
                        }
                    }
                }
                if (uncovY0 >= uncovY1) {
                    continue;
                }
                int uncovSpan = uncovY1 - uncovY0;
                int uncovFullMask = uncovSpan <= 16 ? ((1 << uncovSpan) - 1) : 0;
                for (int sx = bx; sx < bxEnd; sx++) {
                    for (int sz = bz; sz < bzEnd; sz++) {
                        double distSq =
                                CutSetMaskSolver.nearestHorizBoxDistSq(
                                        sx * 16.0, sz * 16.0, 16.0, camera.camX(), camera.camZ());
                        if (distSq > maxFallbackDistSq) {
                            continue;
                        }
                        if (uncovFullMask != 0
                                && (mask.columnRangeKnownEmptyBits16(sx, sz, uncovY0, uncovSpan)
                                                & uncovFullMask)
                                        == uncovFullMask) {
                            continue;
                        }
                        if (!dataSource.hasAnyLod1InColumnYRange(sx, sz, uncovY0, uncovY1)) {
                            continue;
                        }
                        long colKey = ((long) sx << 32) | (sz & 0xFFFF_FFFFL);
                        if (hasPrioSet && seenPrioCols.contains(colKey)) {
                            continue;
                        }
                        out.add(sx, sz, uncovY0, uncovY1, distSq, true, false);
                    }
                }
            }
        }
    }
}
