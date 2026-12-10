package dev.voxelc.debug.core.probe;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure-Java L0/L2 evaluator for the 5 mandatory {@code U1-0} watertightness &amp; seam scenes
 * (submerged seafloor, cliff rims &amp; black rim walls, high-altitude fast yaw/pitch turn,
 * {@code LOD 0 <-> LOD 1} shallow-sand &amp; deep-ocean water seams, and unloaded horizon frontier).
 */
public final class WatertightSeamOracles {

    /** Maximum allowed CIE76 {@code ΔE} across {@code LOD 0 <-> LOD 1} water seams. */
    public static final double MAX_WATER_SEAM_DELTA_E = SemanticVisualOracles.B1_MAX_DELTA_E;
    /** Maximum allowed CIE76 {@code ΔE} across {@code LOD 0 <-> LOD 1} terrain/biome seams. */
    public static final double MAX_TERRAIN_SEAM_DELTA_E = 16.0;

    private WatertightSeamOracles() {
    }

    /** The 5 mandatory {@code U1} watertightness verification scenes. */
    public enum SceneKind {
        SUBMERGED_SEAFLOOR,
        CLIFF_RIMS,
        HIGH_ALTITUDE_TURN,
        LOD_WATER_SEAM,
        UNLOADED_FRONTIER
    }

    /** Cross-seam surface category for CIE76 color continuity checks. */
    public enum SeamKind {
        WATER(MAX_WATER_SEAM_DELTA_E),
        TERRAIN(MAX_TERRAIN_SEAM_DELTA_E);

        private final double maxDeltaE;

        SeamKind(double maxDeltaE) {
            this.maxDeltaE = maxDeltaE;
        }

        public double maxDeltaE() {
            return maxDeltaE;
        }
    }

    /** Per-pixel sub-horizon void and LOD-moat scan output. */
    public record VoidLeakScan(
            int interiorVoidPixels,
            int seamMoatPixels,
            int totalVoidBelowHorizonPixels
    ) {
    }

    /** Result of comparing {@code LOD 0} vs {@code LOD 1} color continuity across a seam. */
    public record CrossSeamColorResult(
            SeamKind seamKind,
            double deltaE,
            double maxAllowed,
            boolean passed,
            String detail
    ) {
    }

    /** Per-scene watertightness, rotational hole, black-rim, and cross-seam {@code ΔE} measurements. */
    public record SceneAuditSample(
            SceneKind scene,
            int renderDistanceChunks,
            int voidBelowHorizonPixels,
            int interiorSkyHolePixels,
            int seamMoatPixels,
            int blackRimSections,
            int rotationalHolePixels,
            int insideRdMacroPixels,
            double crossSeamWaterDeltaE,
            double crossSeamTerrainDeltaE,
            int terrainPixelCount
    ) {
        public SceneAuditSample {
            Objects.requireNonNull(scene, "scene");
        }
    }

    /**
     * Scans a top-down {@code pixelClass} map ({@code 0 = sky/void}, {@code 1 = LOD 0},
     * {@code 2 = LOD >= 1}) for void/sky-leak pixels enclosed below the terrain horizon or
     * trapped between far macro terrain above and near {@code LOD 0} below.
     */
    public static VoidLeakScan scanSubHorizonVoidLeaks(byte[] pixelClass, int width, int height) {
        Objects.requireNonNull(pixelClass, "pixelClass");
        if (width <= 0 || height <= 0 || pixelClass.length < width * height) {
            throw new IllegalArgumentException("Invalid dimensions or pixelClass buffer");
        }
        int total = width * height;
        boolean[] exteriorSky = new boolean[total];
        ArrayDeque<Integer> queue = new ArrayDeque<>(width * 2);

        for (int x = 0; x < width; x++) {
            if (pixelClass[x] == 0) {
                exteriorSky[x] = true;
                queue.add(x);
            }
        }
        for (int x : new int[]{0, width - 1}) {
            for (int y = 1; y < height && pixelClass[y * width + x] == 0; y++) {
                int idx = y * width + x;
                if (!exteriorSky[idx]) {
                    exteriorSky[idx] = true;
                    queue.add(idx);
                }
            }
        }

        while (!queue.isEmpty()) {
            int idx = queue.poll();
            int x = idx % width;
            int y = idx / width;
            if (x > 0 && pixelClass[idx - 1] == 0 && !exteriorSky[idx - 1]) {
                exteriorSky[idx - 1] = true;
                queue.add(idx - 1);
            }
            if (x + 1 < width && pixelClass[idx + 1] == 0 && !exteriorSky[idx + 1]) {
                exteriorSky[idx + 1] = true;
                queue.add(idx + 1);
            }
            if (y > 0 && pixelClass[idx - width] == 0 && !exteriorSky[idx - width]) {
                exteriorSky[idx - width] = true;
                queue.add(idx - width);
            }
            if (y + 1 < height && pixelClass[idx + width] == 0 && !exteriorSky[idx + width]) {
                exteriorSky[idx + width] = true;
                queue.add(idx + width);
            }
        }

        int interiorVoid = 0;
        int seamMoat = 0;
        for (int x = 0; x < width; x++) {
            int topLod0Y = -1;
            int bottomMacroAboveLod0Y = -1;
            for (int y = 0; y < height; y++) {
                byte c = pixelClass[y * width + x];
                if (c == 1 && topLod0Y < 0) {
                    topLod0Y = y;
                } else if (c == 2 && topLod0Y < 0) {
                    bottomMacroAboveLod0Y = y;
                }
            }
            for (int y = 0; y < height; y++) {
                int idx = y * width + x;
                if (pixelClass[idx] != 0) {
                    continue;
                }
                if (bottomMacroAboveLod0Y >= 0 && topLod0Y > bottomMacroAboveLod0Y
                        && y > bottomMacroAboveLod0Y && y < topLod0Y) {
                    seamMoat++;
                } else if (!exteriorSky[idx]) {
                    interiorVoid++;
                }
            }
        }
        return new VoidLeakScan(interiorVoid, seamMoat, interiorVoid + seamMoat);
    }

    /** Evaluates cross-seam CIE76 {@code ΔE} between {@code LOD 0} and {@code LOD 1} RGB triplets. */
    public static CrossSeamColorResult evaluateCrossSeamColor(
            SeamKind seamKind, float[] lod0Rgb, float[] lod1Rgb) {
        Objects.requireNonNull(seamKind, "seamKind");
        Objects.requireNonNull(lod0Rgb, "lod0Rgb");
        Objects.requireNonNull(lod1Rgb, "lod1Rgb");
        double deltaE = SemanticVisualOracles.deltaE76(lod0Rgb, lod1Rgb);
        double max = seamKind.maxDeltaE();
        boolean passed = Double.isFinite(deltaE) && deltaE <= max;
        String detail = String.format(Locale.ROOT,
                "%s deltaE=%.2f (<=%.1f)", seamKind.name(), deltaE, max);
        return new CrossSeamColorResult(seamKind, deltaE, max, passed, detail);
    }

    /**
     * Validates all 5 mandatory scenes, rejecting incomplete suites or any void/sky-leak pixel,
     * seam moat, black rim section, rotational hole, inside-RD macro leak, or cross-seam {@code ΔE} breach.
     */
    public static SemanticVisualOracles.Verdict evaluateFiveSceneSuite(List<SceneAuditSample> samples) {
        Objects.requireNonNull(samples, "samples");
        EnumSet<SceneKind> seen = EnumSet.noneOf(SceneKind.class);
        List<String> failures = new ArrayList<>();
        int totalDefects = 0;
        double maxDeltaE = 0.0;

        for (SceneAuditSample s : samples) {
            seen.add(s.scene());
            int sceneDefects = Math.max(0, s.voidBelowHorizonPixels())
                    + Math.max(0, s.interiorSkyHolePixels())
                    + Math.max(0, s.seamMoatPixels())
                    + Math.max(0, s.blackRimSections())
                    + Math.max(0, s.rotationalHolePixels())
                    + Math.max(0, s.insideRdMacroPixels());
            if (s.terrainPixelCount() <= 0) {
                sceneDefects++;
            }
            if (Double.isFinite(s.crossSeamWaterDeltaE())) {
                maxDeltaE = Math.max(maxDeltaE, s.crossSeamWaterDeltaE());
                if (s.crossSeamWaterDeltaE() > MAX_WATER_SEAM_DELTA_E) {
                    sceneDefects++;
                }
            }
            if (Double.isFinite(s.crossSeamTerrainDeltaE())) {
                maxDeltaE = Math.max(maxDeltaE, s.crossSeamTerrainDeltaE());
                if (s.crossSeamTerrainDeltaE() > MAX_TERRAIN_SEAM_DELTA_E) {
                    sceneDefects++;
                }
            }
            if (sceneDefects > 0) {
                totalDefects += sceneDefects;
                failures.add(String.format(Locale.ROOT,
                        "%s[rd=%d,void=%d,hole=%d,moat=%d,black=%d,rot=%d,inRd=%d,wDE=%.1f,tDE=%.1f,px=%d]",
                        s.scene().name(), s.renderDistanceChunks(),
                        s.voidBelowHorizonPixels(), s.interiorSkyHolePixels(), s.seamMoatPixels(),
                        s.blackRimSections(), s.rotationalHolePixels(), s.insideRdMacroPixels(),
                        s.crossSeamWaterDeltaE(), s.crossSeamTerrainDeltaE(), s.terrainPixelCount()));
            }
        }

        for (SceneKind req : SceneKind.values()) {
            if (!seen.contains(req)) {
                failures.add("MISSING_" + req.name());
                totalDefects++;
            }
        }

        boolean passed = failures.isEmpty();
        String detail = String.format(Locale.ROOT,
                "scenes=%d/5 defects=%d maxDeltaE=%.2f failures=[%s]",
                seen.size(), totalDefects, maxDeltaE, String.join("; ", failures));
        return new SemanticVisualOracles.Verdict(
                "U1_WATERTIGHT_FIVE_SCENE", passed, totalDefects, maxDeltaE, seen.size(), detail);
    }
}
