package dev.voxelc.debug.core.probe;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Pure-Java zero-MC-dependency temporal rendering oscilloscope evaluating {@code abaFlicker}, exact
 * zero-parallax 2D homography {@code rotationalHole}, {@code flash}, and {@code steadyRef} directly
 * over mapped or heap {@link ByteBuffer}s without intermediate {@code byte[]} copies.
 */
public final class TemporalOscilloscope {

    private static final float Z_EPS = 1e-6f;
    private static final int ABA_CLUSTER_MIN_PX = 64;
    private static final int ROT_HOLE_MIN_PX = 32;
    private static final int ABA_LUMA_SPIKE = 24;
    private static final int ABA_LUMA_RETURN = 8;
    private static final int MAX_PATCH_FLASH_FRAMES = 8;
    private static final double PATCH_FLASH_MIN_AREA_FRAC = 0.02;
    private static final int FLASH_GRID_DIM = 10;
    private static final int FLASH_GRID_TILES = FLASH_GRID_DIM * FLASH_GRID_DIM;
    private static final int FLASH_GRID_MIN_TILES = 2; // >= 2% of 100 tiles
    private static final double PATCH_FLASH_LUMA_JUMP = 0.25;
    private static final double PATCH_FLASH_ANCHOR_TOL = 0.06;

    private TemporalOscilloscope() {}

    /**
     * Per-frame scalar telemetry captured alongside each burst frame (includes Stage-2 reserved
     * fields).
     */
    public record FrameMeta(
            long frameIndex,
            long gameTick,
            boolean uploadedThisFrame,
            int terrainPendingCount,
            float yawDeg,
            float pitchDeg,
            float fovDeg,
            double posX,
            double posY,
            double posZ,
            float stage2Reserved0,
            float stage2Reserved1) {}

    /**
     * Zero-copy view into one burst frame's color ({@code colorBpp} 4=RGBA8 or 8=RGBA16F) and R32F
     * depth planes.
     */
    public record FrameSample(
            int burstIndex,
            int width,
            int height,
            ByteBuffer colorBuf,
            int colorOffset,
            int colorBpp,
            ByteBuffer depthBuf,
            int depthOffset,
            boolean bottomUp,
            FrameMeta meta) {
        /** Convenience constructor for top-down 4-byte {@code RGBA8} color buffers (L0 tests). */
        public FrameSample(
                int burstIndex,
                int width,
                int height,
                ByteBuffer colorBuf,
                int colorOffset,
                ByteBuffer depthBuf,
                int depthOffset,
                FrameMeta meta) {
            this(
                    burstIndex,
                    width,
                    height,
                    colorBuf,
                    colorOffset,
                    4,
                    depthBuf,
                    depthOffset,
                    false,
                    meta);
        }

        /** Convenience constructor for GPU {@code bottomUp} color/depth slabs. */
        public FrameSample(
                int burstIndex,
                int width,
                int height,
                ByteBuffer colorBuf,
                int colorOffset,
                int colorBpp,
                ByteBuffer depthBuf,
                int depthOffset,
                FrameMeta meta) {
            this(
                    burstIndex,
                    width,
                    height,
                    colorBuf,
                    colorOffset,
                    colorBpp,
                    depthBuf,
                    depthOffset,
                    true,
                    meta);
        }
    }

    /** Aggregated temporal probe verdict and deterministic frame-statistics digest. */
    public record Report(
            boolean passed,
            int frameCount,
            int abaFlickerCount,
            int rotationalHoleCount,
            int flashCount,
            double steadyRefMae,
            int framesToConverge,
            List<Integer> flaggedFrames,
            String statsHash,
            String summary) {}

    /**
     * Evaluates all enabled oracles in {@code spec} over {@code frames} and optional {@code
     * steadyRefs}.
     */
    public static Report evaluate(
            ProbeSpec spec, List<FrameSample> frames, List<FrameSample> steadyRefs) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(frames, "frames");
        if (frames.isEmpty()) {
            return new Report(false, 0, 0, 0, 0, 0.0, -1, List.of(), "", "empty_burst");
        }
        TreeSet<Integer> flagged = new TreeSet<>();
        StringBuilder rotDiag = new StringBuilder();
        StringBuilder abaDiag = new StringBuilder();
        StringBuilder flashDiag = new StringBuilder();
        int aba =
                spec.hasOracle(ProbeSpec.ORACLE_ABA_FLICKER)
                        ? evalAbaFlicker(frames, flagged, abaDiag)
                        : 0;
        int rot =
                spec.hasOracle(ProbeSpec.ORACLE_ROTATIONAL_HOLE)
                        ? evalRotationalHole(frames, flagged, rotDiag)
                        : 0;
        int flash =
                spec.hasOracle(ProbeSpec.ORACLE_FLASH) ? evalFlash(frames, flagged, flashDiag) : 0;
        double[] steadyRes =
                spec.hasOracle(ProbeSpec.ORACLE_STEADY_REF)
                        ? evalSteadyRef(frames, steadyRefs, flagged)
                        : new double[] {0.0, 0.0};
        boolean passed = flagged.isEmpty() && aba == 0 && rot == 0 && flash == 0;
        String hash = computeStatsHash(frames);
        String summary =
                "passed="
                        + passed
                        + " aba="
                        + aba
                        + " rotHole="
                        + rot
                        + " flash="
                        + flash
                        + " steadyMae="
                        + String.format(Locale.ROOT, "%.4f", steadyRes[0])
                        + " convergeFrame="
                        + (int) steadyRes[1]
                        + (abaDiag.isEmpty() ? "" : " " + abaDiag)
                        + (rotDiag.isEmpty() ? "" : " " + rotDiag)
                        + (flashDiag.isEmpty() ? "" : " " + flashDiag);
        return new Report(
                passed,
                frames.size(),
                aba,
                rot,
                flash,
                steadyRes[0],
                (int) steadyRes[1],
                List.copyOf(flagged),
                hash,
                summary);
    }

    private static int evalAbaFlicker(
            List<FrameSample> frames, TreeSet<Integer> flagged, StringBuilder diag) {
        int n = frames.size();
        int total = 0;
        int[] bbox = new int[4];
        for (int k = 1; k < n - 1; k++) {
            FrameSample prev = frames.get(k - 1);
            FrameSample cur = frames.get(k);
            FrameSample next = frames.get(k + 1);
            FrameSample next2 = (k + 2 < n) ? frames.get(k + 2) : null;
            boolean rotating =
                    isRotating(prev.meta(), cur.meta()) || isRotating(cur.meta(), next.meta());
            boolean translating =
                    isTranslating(prev.meta(), cur.meta())
                            || isTranslating(cur.meta(), next.meta());
            int hits;
            String mode;
            if (!rotating && !translating) {
                hits = evalStationaryAba(prev, cur, next, next2);
                mode = "stat";
            } else if (!translating) {
                hits = evalRotationalDepthDropout(prev, cur, next, bbox);
                mode = "rotDrop";
            } else {
                hits = evalFlightTileDropout(prev, cur, next);
                mode = "flight";
            }
            if (hits > 0) {
                total += hits;
                flagged.add(k);
                if (diag != null && diag.isEmpty()) {
                    diag.append(
                            String.format(
                                    Locale.ROOT,
                                    "firstAba[%s,k=%d,px=%d,x=%d..%d,y=%d..%d,yaw=%.2f->%.2f->%.2f,pos=(%.2f,%.2f,%.2f)->(%.2f,%.2f,%.2f)]",
                                    mode,
                                    k,
                                    hits,
                                    bbox[0],
                                    bbox[1],
                                    bbox[2],
                                    bbox[3],
                                    prev.meta().yawDeg(),
                                    cur.meta().yawDeg(),
                                    next.meta().yawDeg(),
                                    prev.meta().posX(),
                                    prev.meta().posY(),
                                    prev.meta().posZ(),
                                    next.meta().posX(),
                                    next.meta().posY(),
                                    next.meta().posZ()));
                }
            }
        }
        return total;
    }

    private static int evalStationaryAba(
            FrameSample prev, FrameSample cur, FrameSample next, FrameSample next2) {
        int pxCount = cur.width() * cur.height();
        boolean sameTick =
                prev.meta().gameTick() == cur.meta().gameTick()
                        && cur.meta().gameTick() == next.meta().gameTick();
        int dropPx = 0;
        int blinkPx = 0;
        for (int p = 0; p < pxCount; p++) {
            float z0 = depthAt(prev, p);
            float z1 = depthAt(cur, p);
            float z2 = depthAt(next, p);
            if (z0 > Z_EPS
                    && z1 <= Z_EPS
                    && (z2 > Z_EPS || (next2 != null && depthAt(next2, p) > Z_EPS))) {
                dropPx++;
            } else if (sameTick) {
                int l0 = lumaAt(prev, p);
                int l1 = lumaAt(cur, p);
                int l2 = lumaAt(next, p);
                if (Math.abs(l1 - l0) >= ABA_LUMA_SPIKE && Math.abs(l2 - l0) <= ABA_LUMA_RETURN) {
                    blinkPx++;
                }
            }
        }
        return (dropPx >= ABA_CLUSTER_MIN_PX ? dropPx : 0)
                + (blinkPx >= ABA_CLUSTER_MIN_PX ? blinkPx : 0);
    }

    private static int evalRotationalDepthDropout(
            FrameSample prev, FrameSample cur, FrameSample next, int[] bbox) {
        int w = cur.width(), h = cur.height();
        double focal =
                (h * 0.5) / Math.tan(Math.toRadians(Math.max(10f, cur.meta().fovDeg())) * 0.5);
        double cx = w * 0.5, cy = h * 0.5;
        double[] bc = cameraBasis(cur.meta().yawDeg(), cur.meta().pitchDeg());
        double[] bp = cameraBasis(prev.meta().yawDeg(), prev.meta().pitchDeg());
        double[] bn = cameraBasis(next.meta().yawDeg(), next.meta().pitchDeg());
        int drops = 0;
        int minX = w, maxX = -1, minY = h, maxY = -1;
        for (int bufY = 0; bufY < h; bufY++) {
            int scrY = cur.bottomUp() ? (h - 1 - bufY) : bufY;
            double yn = -(scrY + 0.5 - cy) / focal;
            int row = bufY * w;
            for (int x = 0; x < w; x++) {
                if (depthAt(cur, row + x) > Z_EPS || !isEmpty3x3(cur, x, bufY)) {
                    continue;
                }
                double xn = (x + 0.5 - cx) / focal;
                double wx = bc[6] + xn * bc[0] + yn * bc[3];
                double wy = bc[7] + xn * bc[1] + yn * bc[4];
                double wz = bc[8] + xn * bc[2] + yn * bc[5];
                if (projectsToSolid3x3(prev, bp, wx, wy, wz, cx, cy, w, h)
                        && projectsToSolid3x3(next, bn, wx, wy, wz, cx, cy, w, h)) {
                    drops++;
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (scrY < minY) minY = scrY;
                    if (scrY > maxY) maxY = scrY;
                }
            }
        }
        if (bbox != null && bbox.length >= 4) {
            bbox[0] = minX;
            bbox[1] = maxX;
            bbox[2] = minY;
            bbox[3] = maxY;
        }
        return drops >= ABA_CLUSTER_MIN_PX ? drops : 0;
    }

    /**
     * Open-sky flight tile-interior dropout oracle (calibrated for high-altitude / unobstructed
     * flight; close-range parallax through narrow foreground sky gaps requires 3D reprojection in
     * Stage 2).
     */
    private static int evalFlightTileDropout(FrameSample prev, FrameSample cur, FrameSample next) {
        int w = cur.width(), h = cur.height();
        int dropPx = 0;
        for (int ty = 0; ty + 8 <= h; ty += 8) {
            for (int tx = 0; tx + 8 <= w; tx += 8) {
                boolean tileDrop = true;
                for (int dy = 0; dy < 8 && tileDrop; dy++) {
                    int row = (ty + dy) * w + tx;
                    for (int dx = 0; dx < 8; dx++) {
                        int p = row + dx;
                        if (!(depthAt(prev, p) > Z_EPS
                                && depthAt(cur, p) <= Z_EPS
                                && depthAt(next, p) > Z_EPS)) {
                            tileDrop = false;
                            break;
                        }
                    }
                }
                if (tileDrop) {
                    dropPx += 64;
                }
            }
        }
        return dropPx >= ABA_CLUSTER_MIN_PX ? dropPx : 0;
    }

    private static boolean isRotating(FrameMeta a, FrameMeta b) {
        return Math.abs(wrapDeltaDeg(b.yawDeg() - a.yawDeg())) >= 0.05f
                || Math.abs(b.pitchDeg() - a.pitchDeg()) >= 0.05f;
    }

    private static boolean isTranslating(FrameMeta a, FrameMeta b) {
        double dx = b.posX() - a.posX(), dy = b.posY() - a.posY(), dz = b.posZ() - a.posZ();
        return (dx * dx + dy * dy + dz * dz) >= 1e-4;
    }

    private static int evalRotationalHole(
            List<FrameSample> frames, TreeSet<Integer> flagged, StringBuilder diag) {
        int n = frames.size();
        int total = 0;
        int[] bbox = new int[4];
        for (int k = 0; k < n - 1; k++) {
            FrameSample cur = frames.get(k);
            FrameSample next1 = frames.get(k + 1);
            float dYaw = wrapDeltaDeg(next1.meta().yawDeg() - cur.meta().yawDeg());
            float dPitch = next1.meta().pitchDeg() - cur.meta().pitchDeg();
            if (Math.abs(dYaw) < 0.05f && Math.abs(dPitch) < 0.05f) {
                continue;
            }
            int holes = countLeadingEdgeHoles(frames, k, dYaw, dPitch, bbox);
            if (holes >= ROT_HOLE_MIN_PX) {
                total += holes;
                flagged.add(k);
                if (diag != null && diag.isEmpty()) {
                    diag.append(
                            String.format(
                                    Locale.ROOT,
                                    "firstHole[k=%d,px=%d,x=%d..%d,y=%d..%d,yaw=%.2f->%.2f,pitch=%.2f,fov=%.2f,pos=(%.2f,%.2f,%.2f)->(%.2f,%.2f,%.2f),pend=%d->%d]",
                                    k,
                                    holes,
                                    bbox[0],
                                    bbox[1],
                                    bbox[2],
                                    bbox[3],
                                    cur.meta().yawDeg(),
                                    next1.meta().yawDeg(),
                                    cur.meta().pitchDeg(),
                                    cur.meta().fovDeg(),
                                    cur.meta().posX(),
                                    cur.meta().posY(),
                                    cur.meta().posZ(),
                                    next1.meta().posX(),
                                    next1.meta().posY(),
                                    next1.meta().posZ(),
                                    cur.meta().terrainPendingCount(),
                                    next1.meta().terrainPendingCount()));
                }
            }
        }
        return total;
    }

    private static int countLeadingEdgeHoles(
            List<FrameSample> frames, int k, float dYaw, float dPitch, int[] bbox) {
        FrameSample cur = frames.get(k);
        int w = cur.width();
        int h = cur.height();
        int bandW = Math.max(8, w / 5);
        int bandH = Math.max(8, h / 5);
        double focal =
                (h * 0.5) / Math.tan(Math.toRadians(Math.max(10f, cur.meta().fovDeg())) * 0.5);
        double cx = w * 0.5;
        double cy = h * 0.5;
        double[] b0 = cameraBasis(cur.meta().yawDeg(), cur.meta().pitchDeg());
        int maxM = Math.min(3, frames.size() - 1 - k);
        double[][] bm = new double[maxM][];
        for (int m = 0; m < maxM; m++) {
            FrameMeta fm = frames.get(k + 1 + m).meta();
            bm[m] = cameraBasis(fm.yawDeg(), fm.pitchDeg());
        }
        int holes = 0;
        int minX = w, maxX = -1, minY = h, maxY = -1;
        for (int bufY = 0; bufY < h; bufY++) {
            int scrY = cur.bottomUp() ? (h - 1 - bufY) : bufY;
            boolean inYBand =
                    (dPitch > 0.05f && scrY >= h - bandH) || (dPitch < -0.05f && scrY < bandH);
            double yn = -(scrY + 0.5 - cy) / focal;
            for (int x = 0; x < w; x++) {
                boolean inXBand = (dYaw > 0.05f && x >= w - bandW) || (dYaw < -0.05f && x < bandW);
                if (!inXBand && !inYBand) {
                    continue;
                }
                if (depthAt(cur, bufY * w + x) > Z_EPS || !isEmpty3x3(cur, x, bufY)) {
                    continue;
                }
                double xn = (x + 0.5 - cx) / focal;
                double wx = b0[6] + xn * b0[0] + yn * b0[3];
                double wy = b0[7] + xn * b0[1] + yn * b0[4];
                double wz = b0[8] + xn * b0[2] + yn * b0[5];
                if (reprojectsToInteriorSolid(frames, k, bm, wx, wy, wz, cx, cy, w, h)) {
                    holes++;
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (scrY < minY) minY = scrY;
                    if (scrY > maxY) maxY = scrY;
                }
            }
        }
        if (bbox != null && bbox.length >= 4) {
            bbox[0] = minX;
            bbox[1] = maxX;
            bbox[2] = minY;
            bbox[3] = maxY;
        }
        return holes;
    }

    private static boolean reprojectsToInteriorSolid(
            List<FrameSample> frames,
            int k,
            double[][] bm,
            double wx,
            double wy,
            double wz,
            double cx,
            double cy,
            int w,
            int h) {
        for (int m = 0; m < bm.length; m++) {
            if (projectsToSolidNeighborhood(
                    frames.get(k + 1 + m), bm[m], wx, wy, wz, cx, cy, w, h, 2)) {
                return true;
            }
        }
        return false;
    }

    private static boolean projectsToSolid3x3(
            FrameSample target,
            double[] b,
            double wx,
            double wy,
            double wz,
            double cx,
            double cy,
            int w,
            int h) {
        return projectsToSolidNeighborhood(target, b, wx, wy, wz, cx, cy, w, h, 1);
    }

    private static boolean projectsToSolidNeighborhood(
            FrameSample target,
            double[] b,
            double wx,
            double wy,
            double wz,
            double cx,
            double cy,
            int w,
            int h,
            int radius) {
        double zProj = wx * b[6] + wy * b[7] + wz * b[8];
        if (zProj <= 1e-5) {
            return false;
        }
        // Use the target frame's own vertical FOV (handles Minecraft GameRenderer fovModifier lerp
        // during pose lock).
        double targetFocal =
                (h * 0.5) / Math.tan(Math.toRadians(Math.max(10f, target.meta().fovDeg())) * 0.5);
        int ix = (int) Math.floor(cx + targetFocal * ((wx * b[0] + wy * b[1] + wz * b[2]) / zProj));
        int scrIy =
                (int) Math.floor(cy - targetFocal * ((wx * b[3] + wy * b[4] + wz * b[5]) / zProj));
        int bufIy = target.bottomUp() ? (h - 1 - scrIy) : scrIy;
        return ix >= radius
                && ix < w - radius
                && bufIy >= radius
                && bufIy < h - radius
                && isSolidNeighborhood(target, ix, bufIy, radius);
    }

    private static boolean isEmpty3x3(FrameSample f, int cx, int cy) {
        int w = f.width(), h = f.height();
        if (cx < 1 || cx >= w - 1 || cy < 1 || cy >= h - 1) {
            return false;
        }
        for (int dy = -1; dy <= 1; dy++) {
            int row = (cy + dy) * w;
            for (int dx = -1; dx <= 1; dx++) {
                if (depthAt(f, row + cx + dx) > Z_EPS) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isSolidNeighborhood(FrameSample f, int cx, int cy, int radius) {
        int w = f.width();
        for (int dy = -radius; dy <= radius; dy++) {
            int row = (cy + dy) * w;
            for (int dx = -radius; dx <= radius; dx++) {
                if (depthAt(f, row + cx + dx) <= Z_EPS) {
                    return false;
                }
            }
        }
        return true;
    }

    private static int evalFlash(
            List<FrameSample> frames, TreeSet<Integer> flagged, StringBuilder diag) {
        int n = frames.size();
        double[] meanLuma = new double[n];
        double[][] tileLuma = new double[n][FLASH_GRID_TILES];
        double[][] tileSolid = new double[n][FLASH_GRID_TILES];
        int flash = 0;
        for (int k = 0; k < n; k++) {
            FrameSample f = frames.get(k);
            int w = f.width();
            int h = f.height();
            int pxCount = w * h;
            long lumaSum = 0L;
            long[] tileLumaSum = new long[FLASH_GRID_TILES];
            int[] tileSolidCount = new int[FLASH_GRID_TILES];
            int[] tilePxCount = new int[FLASH_GRID_TILES];
            boolean badFloat = false;
            for (int bufY = 0; bufY < h; bufY++) {
                int scrY = f.bottomUp() ? (h - 1 - bufY) : bufY;
                int gy = Math.min(FLASH_GRID_DIM - 1, (scrY * FLASH_GRID_DIM) / Math.max(1, h));
                int row = bufY * w;
                for (int x = 0; x < w; x++) {
                    int p = row + x;
                    float z = depthAt(f, p);
                    if (!Float.isFinite(z)) {
                        badFloat = true;
                    }
                    int lum = lumaAt(f, p);
                    lumaSum += lum;
                    int gx = Math.min(FLASH_GRID_DIM - 1, (x * FLASH_GRID_DIM) / Math.max(1, w));
                    int ti = gy * FLASH_GRID_DIM + gx;
                    tileLumaSum[ti] += lum;
                    tilePxCount[ti]++;
                    if (z > Z_EPS) {
                        tileSolidCount[ti]++;
                    }
                }
            }
            meanLuma[k] = lumaSum / (255.0 * Math.max(1, pxCount));
            for (int ti = 0; ti < FLASH_GRID_TILES; ti++) {
                int cnt = Math.max(1, tilePxCount[ti]);
                tileLuma[k][ti] = tileLumaSum[ti] / (255.0 * cnt);
                tileSolid[k][ti] = (double) tileSolidCount[ti] / cnt;
            }
            if (badFloat) {
                flash++;
                flagged.add(k);
            }
        }
        if (n < 2) {
            return flash;
        }
        for (int k = 0; k < n; k++) {
            double base =
                    k == 0
                            ? meanLuma[1]
                            : (k == n - 1
                                    ? meanLuma[n - 2]
                                    : (meanLuma[k - 1] + meanLuma[k + 1]) * 0.5);
            if ((meanLuma[k] < 0.01 && base > 0.08) || Math.abs(meanLuma[k] - base) >= 0.30) {
                flash++;
                flagged.add(k);
            }
        }
        if (n >= 3) {
            flash += evalMultiFramePatchFlash(frames, tileLuma, tileSolid, flagged, diag);
        }
        return flash;
    }

    /**
     * Detects 1–8 frame localized whole-page flashes ({@code >= 2%} screen area depth drop or
     * spatial grid tile luma/coverage jump) across stationary, unfrozen yaw-sweep, and flight
     * bursts.
     */
    private static int evalMultiFramePatchFlash(
            List<FrameSample> frames,
            double[][] tileLuma,
            double[][] tileSolid,
            TreeSet<Integer> flagged,
            StringBuilder diag) {
        int n = frames.size();
        FrameSample first = frames.getFirst();
        int pxCount = Math.max(1, first.width() * first.height());
        int minDropPx =
                Math.max(ABA_CLUSTER_MIN_PX, (int) Math.ceil(PATCH_FLASH_MIN_AREA_FRAC * pxCount));

        boolean anyRot = false;
        boolean anyTrans = false;
        for (int k = 1; k < n; k++) {
            FrameMeta a = frames.get(k - 1).meta();
            FrameMeta b = frames.get(k).meta();
            if (isRotating(a, b)) {
                anyRot = true;
            }
            if (isTranslating(a, b)) {
                anyTrans = true;
            }
        }

        boolean[] patchFlagged = new boolean[n];
        int hits = 0;
        if (!anyRot && !anyTrans) {
            hits +=
                    detectStationaryMultiFrameDepthDrop(
                            frames, minDropPx, patchFlagged, flagged, diag);
        } else if (!anyTrans) {
            hits +=
                    detectRotationalMultiFramePageFlash(
                            frames, minDropPx, patchFlagged, flagged, diag);
        } else {
            hits +=
                    detectTranslatingMultiFrameTileDrop(
                            frames, minDropPx, patchFlagged, flagged, diag);
        }
        if (!anyRot) {
            hits +=
                    detectGridTileMultiFrameJump(
                            frames, tileLuma, tileSolid, patchFlagged, flagged, diag);
        }
        return hits;
    }

    private static int detectStationaryMultiFrameDepthDrop(
            List<FrameSample> frames,
            int minDropPx,
            boolean[] patchFlagged,
            TreeSet<Integer> flagged,
            StringBuilder diag) {
        int n = frames.size();
        int pxCount = frames.getFirst().width() * frames.getFirst().height();
        int[] lastSolid = new int[pxCount];
        Arrays.fill(lastSolid, -1);
        int[] dropPxPerFrame = new int[n];
        for (int k = 0; k < n; k++) {
            FrameSample f = frames.get(k);
            int limit = Math.min(pxCount, f.width() * f.height());
            for (int p = 0; p < limit; p++) {
                if (depthAt(f, p) > Z_EPS) {
                    int prevSolid = lastSolid[p];
                    if (prevSolid >= 0) {
                        int gap = k - prevSolid - 1;
                        if (gap >= 1 && gap <= MAX_PATCH_FLASH_FRAMES) {
                            for (int t = prevSolid + 1; t < k; t++) {
                                dropPxPerFrame[t]++;
                            }
                        }
                    }
                    lastSolid[p] = k;
                }
            }
        }
        int hits = 0;
        for (int k = 1; k < n - 1; k++) {
            if (dropPxPerFrame[k] >= minDropPx && !patchFlagged[k]) {
                patchFlagged[k] = true;
                flagged.add(k);
                hits++;
                if (diag != null && diag.isEmpty()) {
                    diag.append(
                            String.format(
                                    Locale.ROOT,
                                    "firstPatchFlash[statDepth,k=%d,px=%d,minPx=%d]",
                                    k,
                                    dropPxPerFrame[k],
                                    minDropPx));
                }
            }
        }
        return hits;
    }

    private static int detectRotationalMultiFramePageFlash(
            List<FrameSample> frames,
            int minDropPx,
            boolean[] patchFlagged,
            TreeSet<Integer> flagged,
            StringBuilder diag) {
        int n = frames.size();
        double[][] bases = new double[n][];
        for (int k = 0; k < n; k++) {
            FrameMeta fm = frames.get(k).meta();
            bases[k] = cameraBasis(fm.yawDeg(), fm.pitchDeg());
        }
        int hits = 0;
        for (int k = 1; k < n - 1; k++) {
            FrameSample cur = frames.get(k);
            int w = cur.width();
            int h = cur.height();
            int stride = (w > 160 || h > 160) ? 2 : 1;
            int weight = stride * stride;
            double focal =
                    (h * 0.5) / Math.tan(Math.toRadians(Math.max(10f, cur.meta().fovDeg())) * 0.5);
            double cx = w * 0.5;
            double cy = h * 0.5;
            double[] bc = bases[k];
            int minBefore = Math.max(0, k - MAX_PATCH_FLASH_FRAMES);
            int maxAfter = Math.min(n - 1, k + MAX_PATCH_FLASH_FRAMES);
            int dropPx = 0;
            int lumaJumpPx = 0;
            for (int bufY = 1; bufY < h - 1; bufY += stride) {
                int scrY = cur.bottomUp() ? (h - 1 - bufY) : bufY;
                double yn = -(scrY + 0.5 - cy) / focal;
                int row = bufY * w;
                for (int x = 1; x < w - 1; x += stride) {
                    double xn = (x + 0.5 - cx) / focal;
                    double wx = bc[6] + xn * bc[0] + yn * bc[3];
                    double wy = bc[7] + xn * bc[1] + yn * bc[4];
                    double wz = bc[8] + xn * bc[2] + yn * bc[5];
                    if (depthAt(cur, row + x) <= Z_EPS && isEmpty3x3(cur, x, bufY)) {
                        int bFound =
                                findNearestSolidReproj(
                                        frames, bases, k, minBefore, -1, wx, wy, wz, cx, cy, w, h);
                        if (bFound >= 0) {
                            int afterLimit =
                                    Math.min(maxAfter, bFound + MAX_PATCH_FLASH_FRAMES + 1);
                            int aFound =
                                    findNearestSolidReproj(
                                            frames,
                                            bases,
                                            k,
                                            afterLimit,
                                            1,
                                            wx,
                                            wy,
                                            wz,
                                            cx,
                                            cy,
                                            w,
                                            h);
                            if (aFound >= 0 && (aFound - bFound - 1) <= MAX_PATCH_FLASH_FRAMES) {
                                dropPx += weight;
                            }
                        }
                    } else if (depthAt(cur, row + x) > Z_EPS
                            && hasReprojMultiFrameLumaFlash(
                                    frames,
                                    bases,
                                    k,
                                    minBefore,
                                    maxAfter,
                                    meanLuma3x3(cur, x, bufY),
                                    wx,
                                    wy,
                                    wz,
                                    cx,
                                    cy,
                                    w,
                                    h)) {
                        lumaJumpPx += weight;
                    }
                }
            }
            int anomalyPx = Math.max(dropPx, lumaJumpPx);
            if (anomalyPx >= minDropPx && !patchFlagged[k]) {
                patchFlagged[k] = true;
                flagged.add(k);
                hits++;
                if (diag != null && diag.isEmpty()) {
                    diag.append(
                            String.format(
                                    Locale.ROOT,
                                    "firstPatchFlash[rotPage,k=%d,dropPx=%d,lumaPx=%d,minPx=%d]",
                                    k,
                                    dropPx,
                                    lumaJumpPx,
                                    minDropPx));
                }
            }
        }
        return hits;
    }

    private static int findNearestSolidReproj(
            List<FrameSample> frames,
            double[][] bases,
            int k,
            int bound,
            int step,
            double wx,
            double wy,
            double wz,
            double cx,
            double cy,
            int w,
            int h) {
        for (int j = k + step; step < 0 ? j >= bound : j <= bound; j += step) {
            if (projectsToSolid3x3(frames.get(j), bases[j], wx, wy, wz, cx, cy, w, h)) {
                return j;
            }
        }
        return -1;
    }

    private static boolean hasReprojMultiFrameLumaFlash(
            List<FrameSample> frames,
            double[][] bases,
            int k,
            int minBefore,
            int maxAfter,
            int curLuma,
            double wx,
            double wy,
            double wz,
            double cx,
            double cy,
            int w,
            int h) {
        int bAnchor = -1;
        int bLuma = -1;
        for (int j = k - 1; j >= minBefore; j--) {
            int lum =
                    sampleSingleFrameReprojLuma3x3(
                            frames.get(j), bases[j], wx, wy, wz, cx, cy, w, h);
            if (lum >= 0 && Math.abs(curLuma - lum) >= 64) {
                bAnchor = j;
                bLuma = lum;
                break;
            }
        }
        if (bAnchor < 0) {
            return false;
        }
        int afterLimit = Math.min(maxAfter, bAnchor + MAX_PATCH_FLASH_FRAMES + 1);
        for (int j = k + 1; j <= afterLimit; j++) {
            int lum =
                    sampleSingleFrameReprojLuma3x3(
                            frames.get(j), bases[j], wx, wy, wz, cx, cy, w, h);
            if (lum >= 0
                    && Math.abs(lum - bLuma) <= 16
                    && Math.abs(curLuma - ((bLuma + lum) / 2)) >= 64) {
                return true;
            }
        }
        return false;
    }

    private static int sampleSingleFrameReprojLuma3x3(
            FrameSample target,
            double[] b,
            double wx,
            double wy,
            double wz,
            double cx,
            double cy,
            int w,
            int h) {
        double zProj = wx * b[6] + wy * b[7] + wz * b[8];
        if (zProj <= 1e-5) {
            return -1;
        }
        double targetFocal =
                (h * 0.5) / Math.tan(Math.toRadians(Math.max(10f, target.meta().fovDeg())) * 0.5);
        int ix = (int) Math.floor(cx + targetFocal * ((wx * b[0] + wy * b[1] + wz * b[2]) / zProj));
        int scrIy =
                (int) Math.floor(cy - targetFocal * ((wx * b[3] + wy * b[4] + wz * b[5]) / zProj));
        int bufIy = target.bottomUp() ? (h - 1 - scrIy) : scrIy;
        if (ix >= 1
                && ix < w - 1
                && bufIy >= 1
                && bufIy < h - 1
                && isSolidNeighborhood(target, ix, bufIy, 1)) {
            return meanLuma3x3(target, ix, bufIy);
        }
        return -1;
    }

    private static int meanLuma3x3(FrameSample f, int cx, int cy) {
        int w = f.width();
        int sum = 0;
        for (int dy = -1; dy <= 1; dy++) {
            int row = (cy + dy) * w;
            for (int dx = -1; dx <= 1; dx++) {
                sum += lumaAt(f, row + cx + dx);
            }
        }
        return sum / 9;
    }

    private static int detectTranslatingMultiFrameTileDrop(
            List<FrameSample> frames,
            int minDropPx,
            boolean[] patchFlagged,
            TreeSet<Integer> flagged,
            StringBuilder diag) {
        int n = frames.size();
        int w = frames.getFirst().width();
        int h = frames.getFirst().height();
        int tilesX = w / 8;
        int tilesY = h / 8;
        int tileCount = tilesX * tilesY;
        if (tileCount <= 0) {
            return 0;
        }
        // state: 1 = all solid, -1 = all empty, 0 = mixed
        byte[][] tileState = new byte[n][tileCount];
        for (int k = 0; k < n; k++) {
            FrameSample f = frames.get(k);
            for (int ty = 0; ty < tilesY; ty++) {
                for (int tx = 0; tx < tilesX; tx++) {
                    boolean allSolid = true;
                    boolean allEmpty = true;
                    for (int dy = 0; dy < 8 && (allSolid || allEmpty); dy++) {
                        int row = (ty * 8 + dy) * w + tx * 8;
                        for (int dx = 0; dx < 8; dx++) {
                            if (depthAt(f, row + dx) > Z_EPS) {
                                allEmpty = false;
                            } else {
                                allSolid = false;
                            }
                        }
                    }
                    tileState[k][ty * tilesX + tx] = (byte) (allSolid ? 1 : (allEmpty ? -1 : 0));
                }
            }
        }
        int[] dropPxPerFrame = new int[n];
        for (int ti = 0; ti < tileCount; ti++) {
            int lastSolid = -1;
            for (int k = 0; k < n; k++) {
                if (tileState[k][ti] == 1) {
                    if (lastSolid >= 0) {
                        int gap = k - lastSolid - 1;
                        if (gap >= 1 && gap <= MAX_PATCH_FLASH_FRAMES) {
                            boolean allGapEmpty = true;
                            for (int t = lastSolid + 1; t < k; t++) {
                                if (tileState[t][ti] != -1) {
                                    allGapEmpty = false;
                                    break;
                                }
                            }
                            if (allGapEmpty) {
                                for (int t = lastSolid + 1; t < k; t++) {
                                    dropPxPerFrame[t] += 64;
                                }
                            }
                        }
                    }
                    lastSolid = k;
                }
            }
        }
        int hits = 0;
        for (int k = 1; k < n - 1; k++) {
            if (dropPxPerFrame[k] >= minDropPx && !patchFlagged[k]) {
                patchFlagged[k] = true;
                flagged.add(k);
                hits++;
                if (diag != null && diag.isEmpty()) {
                    diag.append(
                            String.format(
                                    Locale.ROOT,
                                    "firstPatchFlash[flightDepth,k=%d,px=%d,minPx=%d]",
                                    k,
                                    dropPxPerFrame[k],
                                    minDropPx));
                }
            }
        }
        return hits;
    }

    private static int detectGridTileMultiFrameJump(
            List<FrameSample> frames,
            double[][] tileLuma,
            double[][] tileSolid,
            boolean[] patchFlagged,
            TreeSet<Integer> flagged,
            StringBuilder diag) {
        int n = frames.size();
        int hits = 0;
        for (int start = 1; start < n - 1; start++) {
            int maxEnd = Math.min(n - 2, start + MAX_PATCH_FLASH_FRAMES - 1);
            for (int end = start; end <= maxEnd; end++) {
                int before = start - 1;
                int after = end + 1;
                int len = end - start + 1;
                boolean sameTick =
                        frames.get(before).meta().gameTick() == frames.get(start).meta().gameTick()
                                && frames.get(start).meta().gameTick()
                                        == frames.get(after).meta().gameTick();
                int flashedTiles = 0;
                for (int ti = 0; ti < FLASH_GRID_TILES; ti++) {
                    if (isTileCoverageOrLumaFlash(
                            tileLuma, tileSolid, before, start, end, after, len, sameTick, ti)) {
                        flashedTiles++;
                    }
                }
                if (flashedTiles >= FLASH_GRID_MIN_TILES) {
                    for (int t = start; t <= end; t++) {
                        if (!patchFlagged[t]) {
                            patchFlagged[t] = true;
                            flagged.add(t);
                            hits++;
                        }
                    }
                    if (diag != null && diag.isEmpty()) {
                        diag.append(
                                String.format(
                                        Locale.ROOT,
                                        "firstPatchFlash[grid,frames=%d..%d,tiles=%d]",
                                        start,
                                        end,
                                        flashedTiles));
                    }
                }
            }
        }
        return hits;
    }

    private static boolean isTileCoverageOrLumaFlash(
            double[][] tileLuma,
            double[][] tileSolid,
            int before,
            int start,
            int end,
            int after,
            int len,
            boolean sameTick,
            int ti) {
        double sBefore = tileSolid[before][ti];
        double sAfter = tileSolid[after][ti];
        if (sBefore >= 0.60 && sAfter >= 0.60) {
            boolean allDropped = true;
            for (int t = start; t <= end; t++) {
                if (tileSolid[t][ti] > sBefore - 0.50 || tileSolid[t][ti] > sAfter - 0.50) {
                    allDropped = false;
                    break;
                }
            }
            if (allDropped) {
                return true;
            }
        }
        double lBefore = tileLuma[before][ti];
        double lAfter = tileLuma[after][ti];
        if (Math.abs(lAfter - lBefore) > PATCH_FLASH_ANCHOR_TOL) {
            return false;
        }
        double anchor = 0.5 * (lBefore + lAfter);
        int sign = 0;
        boolean allNearBlack = anchor > 0.12;
        for (int t = start; t <= end; t++) {
            double delta = tileLuma[t][ti] - anchor;
            if (Math.abs(delta) < PATCH_FLASH_LUMA_JUMP) {
                return false;
            }
            int s = delta > 0.0 ? 1 : -1;
            if (sign == 0) {
                sign = s;
            } else if (sign != s) {
                return false;
            }
            if (tileLuma[t][ti] >= 0.02) {
                allNearBlack = false;
            }
        }
        // Guard against 1-frame cross-tick 20Hz .mcmeta animated water/lava oscillation
        return len >= 2 || sameTick || allNearBlack;
    }

    private static double[] evalSteadyRef(
            List<FrameSample> frames, List<FrameSample> steadyRefs, TreeSet<Integer> flagged) {
        if (steadyRefs == null || steadyRefs.isEmpty()) {
            return new double[] {0.0, 0.0};
        }
        FrameSample ref = steadyRefs.getLast();
        int n = frames.size();
        double[] maes = new double[n];
        double[] depthDiffs = new double[n];
        for (int k = 0; k < n; k++) {
            FrameSample f = frames.get(k);
            int pxCount = Math.min(f.width() * f.height(), ref.width() * ref.height());
            double rgbErr = 0.0;
            int dMis = 0;
            for (int p = 0; p < pxCount; p++) {
                int rgb1 = rgb8At(f, p);
                int rgb2 = rgb8At(ref, p);
                rgbErr +=
                        Math.abs(((rgb1 >>> 16) & 0xFF) - ((rgb2 >>> 16) & 0xFF))
                                + Math.abs(((rgb1 >>> 8) & 0xFF) - ((rgb2 >>> 8) & 0xFF))
                                + Math.abs((rgb1 & 0xFF) - (rgb2 & 0xFF));
                float z1 = depthAt(f, p);
                float z2 = depthAt(ref, p);
                if ((z1 > Z_EPS) != (z2 > Z_EPS) || Math.abs(z1 - z2) > 1e-3f) {
                    dMis++;
                }
            }
            maes[k] = rgbErr / (3.0 * 255.0 * Math.max(1, pxCount));
            depthDiffs[k] = (double) dMis / Math.max(1, pxCount);
        }
        int converge = -1;
        for (int k = 0; k < n; k++) {
            boolean allGood = true;
            for (int j = k; j < n; j++) {
                if (maes[j] > 0.03 || depthDiffs[j] > 0.02) {
                    allGood = false;
                    break;
                }
            }
            if (allGood) {
                converge = k;
                break;
            }
        }
        if (maes[n - 1] > 0.05 || depthDiffs[n - 1] > 0.03) {
            flagged.add(n - 1);
        }
        return new double[] {maes[n - 1], converge};
    }

    /** Returns {@code [Rx,Ry,Rz, Ux,Uy,Uz, Fx,Fy,Fz]} camera basis matching Minecraft yaw/pitch. */
    static double[] cameraBasis(float yawDeg, float pitchDeg) {
        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        double fx = -Math.sin(yaw) * Math.cos(pitch);
        double fy = -Math.sin(pitch);
        double fz = Math.cos(yaw) * Math.cos(pitch);
        double rx = -Math.cos(yaw);
        double rz = -Math.sin(yaw);
        double ux = -rz * fy;
        double uy = rz * fx - rx * fz;
        double uz = rx * fy;
        return new double[] {rx, 0.0, rz, ux, uy, uz, fx, fy, fz};
    }

    private static float wrapDeltaDeg(float d) {
        float r = (d + 180f) % 360f;
        return r < 0f ? r + 360f - 180f : r - 180f;
    }

    private static float depthAt(FrameSample f, int pixelIndex) {
        int off = f.depthOffset() + (pixelIndex << 2);
        ByteBuffer db = f.depthBuf();
        if (db.order() == ByteOrder.LITTLE_ENDIAN) {
            return db.getFloat(off);
        }
        int bits =
                (db.get(off) & 0xFF)
                        | ((db.get(off + 1) & 0xFF) << 8)
                        | ((db.get(off + 2) & 0xFF) << 16)
                        | ((db.get(off + 3) & 0xFF) << 24);
        return Float.intBitsToFloat(bits);
    }

    /**
     * Decodes pixel {@code pixelIndex} to packed {@code 0xFFRRGGBB} (supports RGBA8 and HDR
     * RGBA16F).
     */
    public static int rgb8At(FrameSample f, int pixelIndex) {
        ByteBuffer cb = f.colorBuf();
        if (f.colorBpp() == 8) {
            int off = f.colorOffset() + (pixelIndex << 3);
            int r = halfToByte(readShortLe(cb, off));
            int g = halfToByte(readShortLe(cb, off + 2));
            int b = halfToByte(readShortLe(cb, off + 4));
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        int off = f.colorOffset() + (pixelIndex << 2);
        return 0xFF000000
                | ((cb.get(off) & 0xFF) << 16)
                | ((cb.get(off + 1) & 0xFF) << 8)
                | (cb.get(off + 2) & 0xFF);
    }

    private static short readShortLe(ByteBuffer bb, int off) {
        return bb.order() == ByteOrder.LITTLE_ENDIAN
                ? bb.getShort(off)
                : (short) ((bb.get(off) & 0xFF) | ((bb.get(off + 1) & 0xFF) << 8));
    }

    private static int halfToByte(short h) {
        float v = Float.float16ToFloat(h);
        if (!Float.isFinite(v) || v <= 0f) {
            return 0;
        }
        return Math.min(255, (int) (Math.min(1f, v) * 255f + 0.5f));
    }

    private static int lumaAt(FrameSample f, int pixelIndex) {
        int rgb = rgb8At(f, pixelIndex);
        return (77 * ((rgb >>> 16) & 0xFF) + 150 * ((rgb >>> 8) & 0xFF) + 29 * (rgb & 0xFF)) >>> 8;
    }

    private static String computeStatsHash(List<FrameSample> frames) {
        long h = 0xcbf29ce484222325L;
        for (FrameSample f : frames) {
            int pxCount = f.width() * f.height();
            long lumaSum = 0L;
            int nonZeroZ = 0;
            for (int p = 0; p < pxCount; p++) {
                lumaSum += lumaAt(f, p);
                if (depthAt(f, p) > Z_EPS) {
                    nonZeroZ++;
                }
            }
            h = fnvMix(h, f.width());
            h = fnvMix(h, f.height());
            h = fnvMix(h, lumaSum);
            h = fnvMix(h, nonZeroZ);
        }
        return String.format(Locale.ROOT, "%016x", h);
    }

    private static long fnvMix(long h, long v) {
        return (h ^ v) * 0x100000001b3L;
    }
}
