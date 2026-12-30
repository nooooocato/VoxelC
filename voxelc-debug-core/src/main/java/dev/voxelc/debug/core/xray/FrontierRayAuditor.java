package dev.voxelc.debug.core.xray;

import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Map;

/**
 * Pure-Java 2D DDA frontier ray auditor backing {@link FrameVramAuditAnalyzer}.
 *
 * <p>Determines whether a sky cluster's unprojected rays cleanly exit into genuinely virgin /
 * server-ungenerated space within the supplied column-existence scan envelope, while strictly
 * refusing to waive:
 *
 * <ul>
 *   <li>inside-RD or active-trail ({@code inActiveTrail == true}) missing columns;
 *   <li>persisted or RAM-loaded {@code .vclod5} columns ({@code hasVclodData == true}) missing from
 *       VRAM;
 *   <li>far-ring {@code LOD 2/3} gaps falling beyond the supplied column scan envelope where {@code
 *       info == null} cannot prove virgin absence.
 * </ul>
 */
final class FrontierRayAuditor {

    private static final int MAX_FRONTIER_CHEB_CAP = 64;

    private FrontierRayAuditor() {}

    record Context(
            double[] invCamRelVp,
            double camX,
            double camY,
            double camZ,
            int camCx,
            int camCz,
            int vanillaRdChunks,
            double surfaceFloorY,
            int explicitScanRadius,
            int frontierScanMaxCheb,
            int maxVramCheb,
            double strictMoatRadiusBlocks,
            Map<Long, FrameVramAuditAnalyzer.ColumnAuditInfo> colByKey,
            Map<Long, Integer> colMinLod,
            Map<Long, Integer> colMaxSy) {}

    static Context buildContext(
            double[] invCamRelVp,
            FrameVramAuditAnalyzer.AuditInput input,
            int anchorCx,
            int anchorCz,
            Map<Long, FrameVramAuditAnalyzer.ColumnAuditInfo> colByKey,
            Map<Long, Integer> colMinLod,
            Map<Long, Integer> colMaxSy,
            double strictMoatRadiusBlocks) {
        double minLiveSurfaceY = Double.POSITIVE_INFINITY;
        int maxSuppliedColCheb = 0;
        for (FrameVramAuditAnalyzer.ColumnAuditInfo c : input.columns()) {
            int cheb = Math.max(Math.abs(c.chunkX() - anchorCx), Math.abs(c.chunkZ() - anchorCz));
            if (cheb > maxSuppliedColCheb) {
                maxSuppliedColCheb = cheb;
            }
            if (c.liveLoaded()
                    && c.topNonAirSy() != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                minLiveSurfaceY = Math.min(minLiveSurfaceY, c.topNonAirSy() * 16.0);
            }
        }
        int maxVramCheb = 0;
        for (long colKey : colMinLod.keySet()) {
            int cheb =
                    Math.max(
                            Math.abs(PackedNodeKey.originSectionX(colKey) - anchorCx),
                            Math.abs(PackedNodeKey.originSectionZ(colKey) - anchorCz));
            if (cheb > maxVramCheb) {
                maxVramCheb = cheb;
            }
        }
        double surfaceFloorY =
                Double.isFinite(minLiveSurfaceY)
                        ? Math.min(56.0, minLiveSurfaceY)
                        : Math.min(56.0, input.camY() - 16.0);
        int rd = Math.max(1, input.vanillaRdChunks());
        int explicitScanRadius = input.columnScanRadius();
        int frontierScanMaxCheb =
                explicitScanRadius > 0
                        ? Math.min(explicitScanRadius, MAX_FRONTIER_CHEB_CAP)
                        : Math.min(Math.max(rd + 2, maxSuppliedColCheb), MAX_FRONTIER_CHEB_CAP);
        return new Context(
                invCamRelVp,
                input.camX(),
                input.camY(),
                input.camZ(),
                anchorCx,
                anchorCz,
                rd,
                surfaceFloorY,
                explicitScanRadius,
                frontierScanMaxCheb,
                maxVramCheb,
                strictMoatRadiusBlocks,
                colByKey,
                colMinLod,
                colMaxSy);
    }

    static boolean isUnloadedVirginFrontierWindow(
            Context ctx, int[] clusterPixels, int pixelCount, int w, int h) {
        if (ctx == null || pixelCount <= 0) {
            return false;
        }
        int step = Math.max(1, pixelCount / 36);
        for (int i = 0; i < pixelCount; i += step) {
            int idx = clusterPixels[i];
            if (!isRayExitingToVirginFrontier(ctx, w, h, idx % w, idx / w)) {
                return false;
            }
        }
        int lastIdx = clusterPixels[pixelCount - 1];
        return isRayExitingToVirginFrontier(ctx, w, h, lastIdx % w, lastIdx / w);
    }

    private static boolean isRayExitingToVirginFrontier(
            Context ctx, int w, int h, int px, int screenY) {
        int gpuY = GpuScreenHomographyMath.screenYToGpuY(screenY, h);
        GpuScreenHomographyMath.Ray3D ray =
                GpuScreenHomographyMath.unprojectPixelRayFromInverse(
                        ctx.invCamRelVp(), w, h, px, gpuY);
        double dx = ray.dirX();
        double dy = ray.dirY();
        double dz = ray.dirZ();
        double horizLen = Math.hypot(dx, dz);
        boolean undersideCam = ctx.camY() < -64.0;
        if (undersideCam && dy <= 0.0) {
            // Rays below bedrock pointing horizontal or downward stay strictly in sub-bedrock void.
            return true;
        }
        boolean undersideUpRay = undersideCam && dy > 0.0;
        if (horizLen < 1e-5) {
            if (undersideUpRay) {
                int eyeCx = Math.floorDiv((int) Math.floor(ctx.camX()), 16);
                int eyeCz = Math.floorDiv((int) Math.floor(ctx.camZ()), 16);
                long ck = PackedNodeKey.columnKey(0, eyeCx, eyeCz);
                FrameVramAuditAnalyzer.ColumnAuditInfo info = ctx.colByKey().get(ck);
                return info != null
                        && !info.liveLoaded()
                        && !info.hasVclodData()
                        && !info.inActiveTrail()
                        && ctx.colMinLod().get(ck) == null;
            }
            return dy > 0.0;
        }
        int rd = ctx.vanillaRdChunks();
        int frontierScanMaxCheb = ctx.frontierScanMaxCheb();
        double maxReachBlocks =
                (ctx.explicitScanRadius() > 0
                                ? Math.max(1, frontierScanMaxCheb - 1)
                                : (frontierScanMaxCheb + 2))
                        * 16.0;
        double tEnd;
        if (undersideUpRay) {
            double tBedrock = (-64.0 - ctx.camY()) / dy;
            if (!Double.isFinite(tBedrock) || tBedrock * horizLen >= maxReachBlocks) {
                // Shallow upward ray stays strictly below y=-64 across the entire scan envelope.
                return true;
            }
            double tTop = (ctx.surfaceFloorY() + 32.0 - ctx.camY()) / dy;
            tEnd =
                    (Double.isFinite(tTop) && tTop > 0.0)
                            ? Math.min(tTop, maxReachBlocks / horizLen)
                            : (maxReachBlocks / horizLen);
        } else if (dy < -0.02) {
            double tGround = (ctx.surfaceFloorY() - ctx.camY()) / dy;
            if (!Double.isFinite(tGround) || tGround <= 0.0) {
                return false;
            }
            tEnd = Math.min(tGround, maxReachBlocks / horizLen);
        } else {
            tEnd = maxReachBlocks / horizLen;
        }

        int cx = Math.floorDiv((int) Math.floor(ctx.camX()), 16);
        int cz = Math.floorDiv((int) Math.floor(ctx.camZ()), 16);
        int stepX = dx >= 0.0 ? 1 : -1;
        int stepZ = dz >= 0.0 ? 1 : -1;
        double tDeltaX = Math.abs(dx) > 1e-9 ? 16.0 / Math.abs(dx) : Double.POSITIVE_INFINITY;
        double tDeltaZ = Math.abs(dz) > 1e-9 ? 16.0 / Math.abs(dz) : Double.POSITIVE_INFINITY;
        double nextBoundaryX = stepX > 0 ? (cx + 1) * 16.0 : cx * 16.0;
        double nextBoundaryZ = stepZ > 0 ? (cz + 1) * 16.0 : cz * 16.0;
        double tMaxX =
                Math.abs(dx) > 1e-9 ? (nextBoundaryX - ctx.camX()) / dx : Double.POSITIVE_INFINITY;
        double tMaxZ =
                Math.abs(dz) > 1e-9 ? (nextBoundaryZ - ctx.camZ()) / dz : Double.POSITIVE_INFINITY;

        double tPrev = 0.0;
        boolean enteredVirgin = false;
        boolean groundHitInVirgin = false;
        for (int iter = 0; iter < 192 && tPrev < tEnd; iter++) {
            double tNext = Math.min(Math.min(tMaxX, tMaxZ), tEnd);
            double yEnter = ctx.camY() + dy * tPrev;
            double yExit = ctx.camY() + dy * tNext;
            double minRayY = Math.min(yEnter, yExit);
            double maxRayY = Math.max(yEnter, yExit);
            int dcx = cx - ctx.camCx();
            int dcz = cz - ctx.camCz();
            int cheb = Math.max(Math.abs(dcx), Math.abs(dcz));
            long colKey = PackedNodeKey.columnKey(0, cx, cz);
            FrameVramAuditAnalyzer.ColumnAuditInfo info = ctx.colByKey().get(colKey);
            Integer vramLod = ctx.colMinLod().get(colKey);

            boolean outsideInnerLive =
                    cheb > rd || (cheb == rd && (dcx * dcx + dcz * dcz) > rd * rd);
            boolean clientUnloadedVirgin =
                    info != null
                            && !info.liveLoaded()
                            && !info.hasVclodData()
                            && !info.inActiveTrail()
                            && vramLod == null;
            boolean infoAllowsVirgin =
                    info != null
                            ? (!info.liveLoaded() && !info.hasVclodData() && !info.inActiveTrail())
                            : (ctx.explicitScanRadius() > 0
                                    ? cheb <= frontierScanMaxCheb
                                    : (cheb <= frontierScanMaxCheb
                                            || (cheb > ctx.maxVramCheb()
                                                    && (enteredVirgin
                                                            || cheb <= frontierScanMaxCheb + 1))));
            boolean coarseVramOverlapsVerifiedVirgin =
                    ctx.explicitScanRadius() > 0
                            && cheb <= frontierScanMaxCheb
                            && vramLod != null
                            && vramLod >= 2;
            boolean isTrulyVirgin =
                    infoAllowsVirgin && (vramLod == null || coarseVramOverlapsVerifiedVirgin);

            if (undersideUpRay) {
                if (maxRayY >= -64.0) {
                    if (info != null
                            && (info.liveLoaded() || info.hasVclodData() || info.inActiveTrail())) {
                        double colTopY = Double.POSITIVE_INFINITY;
                        if (info.liveLoaded()
                                && info.topNonAirSy()
                                        != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                            colTopY = (info.topNonAirSy() + 1) * 16.0;
                        } else if (vramLod != null) {
                            Integer vramMaxSy = ctx.colMaxSy().get(colKey);
                            if (vramMaxSy != null) {
                                colTopY = (vramMaxSy + 1) * 16.0;
                            }
                        }
                        if (vramLod == null) {
                            return false;
                        }
                        if (!enteredVirgin) {
                            // Grazing the outer bedrock step from below (yEnter < -64, yExit near
                            // -64) can step into adjacent virgin sky; piercing deeply above -62
                            // inside a loaded column without reaching virgin is a real hole.
                            if (yEnter >= -62.0 || yExit >= -56.0) {
                                return false;
                            }
                        } else if (minRayY < colTopY) {
                            return false;
                        }
                    } else if (clientUnloadedVirgin || (outsideInnerLive && isTrulyVirgin)) {
                        enteredVirgin = true;
                    } else if (!enteredVirgin) {
                        return false;
                    }
                }
            } else {
                if (info != null) {
                    if (info.liveLoaded()) {
                        if (info.topNonAirSy()
                                != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                            Integer vramMaxSy = ctx.colMaxSy().get(colKey);
                            boolean macroEdgeCoversColumn =
                                    outsideInnerLive
                                            && vramLod != null
                                            && vramLod >= 1
                                            && vramMaxSy != null
                                            && vramMaxSy >= info.topNonAirSy() - 1;
                            if (vramLod == null
                                    || vramMaxSy == null
                                    || (!macroEdgeCoversColumn && vramMaxSy < info.topNonAirSy())) {
                                return false;
                            }
                        }
                        if (minRayY < ctx.surfaceFloorY() && !enteredVirgin) {
                            return false;
                        }
                    } else if (info.hasVclodData()) {
                        if (vramLod == null) {
                            return false;
                        }
                    } else if (info.inActiveTrail()) {
                        return false;
                    }
                }

                if (clientUnloadedVirgin || (outsideInnerLive && isTrulyVirgin)) {
                    if (!enteredVirgin) {
                        int enterLimit =
                                ctx.explicitScanRadius() > 0
                                        ? frontierScanMaxCheb
                                        : (cheb > ctx.maxVramCheb()
                                                ? frontierScanMaxCheb + 1
                                                : frontierScanMaxCheb);
                        if (cheb > enterLimit
                                || maxRayY < ctx.surfaceFloorY()
                                || (ctx.strictMoatRadiusBlocks() > 0.0
                                        && tPrev * horizLen <= ctx.strictMoatRadiusBlocks())) {
                            return false;
                        }
                        enteredVirgin = true;
                    }
                    if (minRayY <= Math.max(64.0, ctx.surfaceFloorY() + 16.0)
                            && (ctx.strictMoatRadiusBlocks() <= 0.0
                                    || tNext * horizLen > ctx.strictMoatRadiusBlocks())) {
                        groundHitInVirgin = true;
                    }
                    if (tNext >= tEnd - 1e-4) {
                        if (ctx.strictMoatRadiusBlocks() > 0.0
                                && tNext * horizLen <= ctx.strictMoatRadiusBlocks()) {
                            return false;
                        }
                        groundHitInVirgin = true;
                    }
                } else if (tNext >= tEnd - 1e-4 && dy < -0.02 && !groundHitInVirgin) {
                    return false;
                }
            }

            tPrev = tNext;
            if (tMaxX <= tMaxZ) {
                tMaxX += tDeltaX;
                cx += stepX;
            } else {
                tMaxZ += tDeltaZ;
                cz += stepZ;
            }
        }
        if (undersideUpRay) {
            return enteredVirgin;
        }
        return enteredVirgin && (dy >= -0.02 || groundHitInVirgin);
    }
}
