import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Live pixel-XRay semantic ({@code B1–B3}) and {@code P3.3} player-scenario visual oracle probes
 * extracted from {@link ProbeCommand} to keep {@code ProbeCommand} focused on orchestration,
 * watertight suites, and signed Lane-2 {@code e2a-run} verdicts.
 */
final class VisualOracleProbes {

    private VisualOracleProbes() {
    }

    static ProbeCommand.SemanticOutcome runP33VanillaRdBoundary(
            HttpClient http, int port, int liveW, int liveH) throws Exception {
        double[][] poses = {
                {95.0, 35.0, 28.0},
                {200.0, 35.0, 50.0},
                {400.0, 35.0, 72.0},
                {175.0, 145.0, 22.0}
        };
        int viewsChecked = 0;
        int macroPixels = 0;
        int macroVramCols = 0;
        int terrainPixels = 0;
        StringBuilder samples = new StringBuilder();
        for (int i = 0; i < poses.length; i++) {
            ProbeCommand.setPoseOnly(http, port, 0.5, poses[i][0], 0.5, poses[i][1], poses[i][2], true);
            ProbeCommand.waitForPendingZero(http, port, 12_000L);
            waitUntilPixelLoaded(http, port, 640, 420, liveW, liveH, 6_000L);
            String audit = ProbeCommand.runFrameAudit(http, port, "p33_rd_" + i);
            if (!audit.contains("\"ok\":true")) {
                continue;
            }
            viewsChecked++;
            terrainPixels += VoxelCDebugCli.extractInt(audit, "terrainPixelCount", 0);
            int mp = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 0);
            int vc = VoxelCDebugCli.extractInt(audit, "insideRdVramMacroColumns", 0);
            macroPixels += mp;
            macroVramCols += vc;
            if ((mp > 0 || vc > 0) && samples.length() < 300) {
                if (!samples.isEmpty()) {
                    samples.append(';');
                }
                samples.append(String.format(Locale.ROOT, "y%.0f_yaw%.0f:px=%d,vram=%d",
                        poses[i][0], poses[i][1], mp, vc));
            }
        }
        boolean passed = viewsChecked == poses.length && terrainPixels > 10_000
                && macroPixels == 0 && macroVramCols == 0;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_VANILLA_RD_BOUNDARY\",\"passed\":%s,\"viewsChecked\":%d,\"terrainPixels\":%d,"
                        + "\"insideRdMacroPixels\":%d,\"insideRdVramMacroCols\":%d,\"samples\":\"%s\"}",
                passed, viewsChecked, terrainPixels, macroPixels, macroVramCols, samples.toString());
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static void warmHorizonCorridor(HttpClient http, int port, int rdChunks, int liveW, int liveH) throws Exception {
        // Skip heavy cross-map chunkgen waypoints whenever .vclod already holds resident LOD>=1 rings along the corridor.
        boolean forestWarm = isCorridorMacroWarm(http, port, liveW, liveH, 130.0, 15.0);
        boolean cliffWarm = isCorridorMacroWarm(http, port, liveW, liveH, 175.0, 35.0);
        boolean oceanWarm = isCorridorMacroWarm(http, port, liveW, liveH, 135.0, 145.0);
        if (!forestWarm) {
            warmWaypoint(http, port, -40.0, 132.0, 160.0, 15.0, liveW, liveH);
            warmWaypoint(http, port, -70.0, 132.0, 310.0, 15.0, liveW, liveH);
            warmWaypoint(http, port, 96.0, 132.0, 310.0, 15.0, liveW, liveH);
            if (rdChunks >= 12 || liveH > 720) {
                double extDist = Math.max(rdChunks * 16.0 + 180.0, liveH > 720 ? 740.0 : 420.0);
                warmWaypoint(http, port, -extDist * 0.2588, 132.0, extDist * 0.9659, 15.0, liveW, liveH);
            }
        }
        if (!cliffWarm) {
            warmWaypoint(http, port, -170.0, 132.0, 240.0, 35.0, liveW, liveH);
            warmWaypoint(http, port, -240.0, 132.0, 40.0, 35.0, liveW, liveH);
        }
        if (!oceanWarm) {
            warmWaypoint(http, port, -95.0, 132.0, -135.0, 145.0, liveW, liveH);
            warmWaypoint(http, port, -180.0, 132.0, -250.0, 145.0, liveW, liveH);
            warmWaypoint(http, port, -240.0, 132.0, -380.0, 145.0, liveW, liveH);
            warmWaypoint(http, port, -280.0, 132.0, -210.0, 145.0, liveW, liveH);
            if (rdChunks >= 12 || liveH > 720) {
                double extDist = Math.max(rdChunks * 16.0 + 180.0, liveH > 720 ? 740.0 : 420.0);
                warmWaypoint(http, port, -extDist * 0.5736, 132.0, -extDist * 0.8192, 145.0, liveW, liveH);
            }
        }
    }

    private static boolean isCorridorMacroWarm(
            HttpClient http, int port, int liveW, int liveH, double y, double yaw) throws Exception {
        ProbeCommand.setPoseOnly(http, port, 0.5, y, 0.5, yaw, 8.0, true);
        ProbeCommand.waitForPendingZero(http, port, 4_000L);
        List<int[]> probePts;
        if (Math.abs(yaw - 15.0) < 1.0) {
            probePts = List.of(
                    new int[]{640, 520}, new int[]{640, 420}, new int[]{640, 390},
                    new int[]{640, 375}, new int[]{640, 355}, new int[]{640, 336},
                    new int[]{316, 400});
        } else if (Math.abs(yaw - 35.0) < 1.0) {
            probePts = List.of(
                    new int[]{640, 620}, new int[]{640, 520}, new int[]{900, 500},
                    new int[]{1100, 505}, new int[]{1166, 514}, new int[]{1200, 520},
                    new int[]{1166, 514});
        } else {
            probePts = List.of(
                    new int[]{640, 520}, new int[]{640, 420}, new int[]{640, 390},
                    new int[]{640, 375}, new int[]{640, 355}, new int[]{640, 336},
                    new int[]{240, 390});
        }
        List<String> xrs = ProbeCommand.inspectPixels(http, port, probePts, liveW, liveH);
        int lod0Hits = 0;
        int macroHits = 0;
        for (int i = 0; i < xrs.size(); i++) {
            String xr = xrs.get(i);
            boolean sky = xr == null || !xr.contains("\"isSky\":false");
            if (i == 6 && sky) {
                return false;
            }
            if (!sky) {
                int lod = VoxelCDebugCli.extractInt(xr, "clipmapLod", -1);
                if (lod == 0) {
                    lod0Hits++;
                } else if (lod >= 1) {
                    macroHits++;
                }
            }
        }
        return lod0Hits >= 1 && macroHits >= 2;
    }

    private static void warmWaypoint(
            HttpClient http, int port, double x, double y, double z, double yaw, int liveW, int liveH)
            throws Exception {
        ProbeCommand.setPoseOnly(http, port, x, y, z, yaw, 35.0, false);
        Thread.sleep(150L);
        ProbeCommand.waitForPendingZero(http, port, 45_000L);
        waitUntilPixelLoaded(http, port, 640, 520, liveW, liveH, 10_000L);
    }

    static ProbeCommand.SemanticOutcome runP33ZeroMoatHandoff(HttpClient http, int port) throws Exception {
        ProbeCommand.setPoseOnly(http, port, 2500.5, 140.0, 2500.5, 15.0, 16.0, false);
        CliSupport.awaitPoseDrain(http, port, 1_500L);
        ProbeCommand.setPoseOnly(http, port, 0.5, 145.0, 0.5, 15.0, 16.0, false);
        CliSupport.awaitPoseDrain(http, port, 1_500L);
        ProbeCommand.waitForPendingZero(http, port, 20_000L);
        String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int holeCount = VoxelCDebugCli.extractInt(st, "horizonHoleCount", -1);
        int horizonCols = VoxelCDebugCli.extractInt(st, "horizonColumnCount", 0);
        String audit = ProbeCommand.runFrameAudit(http, port, "p33_moat");
        int seamMoatPx = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", -1);
        int interiorHolePx = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", -1);
        int bandMissing = VoxelCDebugCli.extractInt(audit, "missingColumns", -1);
        int bandLod0 = VoxelCDebugCli.extractInt(audit, "vramLod0Columns", 0);
        int bandMacro = VoxelCDebugCli.extractInt(audit, "vramMacroColumns", 0);
        int insideRdMacroPx = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 0);
        String holeSample = "";
        if (interiorHolePx > 0 || seamMoatPx > 0) {
            int cx = VoxelCDebugCli.extractInt(audit, "centerX", -1);
            int cy = VoxelCDebugCli.extractInt(audit, "centerY", -1);
            holeSample = String.format(Locale.ROOT, "(%d,%d)", cx, cy);
        }
        boolean passed = audit.contains("\"ok\":true")
                && holeCount == 0 && horizonCols > 0
                && seamMoatPx == 0 && interiorHolePx == 0
                && bandMissing == 0 && insideRdMacroPx == 0
                && bandLod0 > 0 && bandMacro > 0;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_ZERO_MOAT_HANDOFF\",\"passed\":%s,\"horizonHoleCount\":%d,\"horizonCols\":%d,"
                        + "\"seamMoatPx\":%d,\"interiorHolePx\":%d,\"holeCenter\":\"%s\","
                        + "\"bandMissing\":%d,\"bandLod0\":%d,\"bandMacro\":%d,\"insideRdMacroPx\":%d}",
                passed, holeCount, horizonCols, seamMoatPx, interiorHolePx, holeSample,
                bandMissing, bandLod0, bandMacro, insideRdMacroPx);
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static ProbeCommand.SemanticOutcome runP33CrossLodMonotonicity(
            HttpClient http, int port, int liveW, int liveH) throws Exception {
        ProbeCommand.setPoseOnly(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, true);
        ProbeCommand.waitForPendingZero(http, port, 12_000L);
        int[] ys = {680, 560, 460, 420, 405, 390, 375, 360, 345};
        List<int[]> coords = new ArrayList<>(ys.length);
        for (int py : ys) {
            coords.add(new int[]{640, py});
        }
        List<String> xrs = ProbeCommand.inspectPixels(http, port, coords, liveW, liveH);
        boolean sawLod0 = false;
        boolean sawMacro = false;
        int skyDrops = 0;
        StringBuilder lodTrace = new StringBuilder();
        for (String xr : xrs) {
            if (xr.contains("\"isSky\":false")) {
                int lod = VoxelCDebugCli.extractInt(xr, "clipmapLod", -1);
                lodTrace.append(lod >= 0 ? lod : '?');
                if (lod == 0) {
                    sawLod0 = true;
                }
                if (lod >= 1) {
                    sawMacro = true;
                }
            } else {
                skyDrops++;
                lodTrace.append('S');
            }
        }
        boolean passed = sawLod0 && sawMacro && skyDrops == 0;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_CROSS_LOD_MONOTONICITY\",\"passed\":%s,\"skyDrops\":%d,\"lods\":\"%s\"}",
                passed, skyDrops, lodTrace.toString());
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static ProbeCommand.SemanticOutcome runP33WatertightTerrain(
            HttpClient http, int port, double r0Xz) throws Exception {
        double[] yaws = {15.0, 35.0, 145.0};
        int viewsChecked = 0;
        int totalTerrainPx = 0;
        int blackSections = 0;
        int interiorHolePx = 0;
        int seamMoatPx = 0;
        int insideRdMacroPx = 0;
        int zeroLightSurface = 0;
        int missingCols = 0;
        List<String> defectSummaries = new ArrayList<>();
        long settleMs = r0Xz >= 400.0 ? 90_000L : (r0Xz >= 200.0 ? 40_000L : 12_000L);
        for (double yaw : yaws) {
            ProbeCommand.setPoseOnly(http, port, 0.5, 175.0, 0.5, yaw, 22.0, false);
            ProbeCommand.waitForPendingZero(http, port, settleMs);
            ProbeCommand.lockPoseAndSteady(http, port, 0.5, 175.0, 0.5, yaw, 22.0, true);
            String audit = ProbeCommand.runFrameAudit(http, port, String.format(Locale.ROOT, "p33_wt_y%.0f", yaw));
            if (!audit.contains("\"ok\":true")) {
                continue;
            }
            viewsChecked++;
            totalTerrainPx += VoxelCDebugCli.extractInt(audit, "terrainPixelCount", 0);
            int bs = VoxelCDebugCli.extractInt(audit, "blackSectionCount", 0);
            int ih = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", 0);
            int sm = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", 0);
            int im = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 0);
            int zl = VoxelCDebugCli.extractInt(audit, "zeroLightSurfaceSections", 0);
            int mc = VoxelCDebugCli.extractInt(audit, "missingColumns", 0);
            blackSections += bs;
            interiorHolePx += ih;
            seamMoatPx += sm;
            insideRdMacroPx += im;
            zeroLightSurface += zl;
            missingCols += mc;
            if (bs > 0 || ih > 0 || sm > 0 || im > 0 || zl > 0 || mc > 0) {
                int defIdx = audit.indexOf("\"defects\":");
                String rawDefs = defIdx >= 0 ? audit.substring(defIdx + 10, Math.min(audit.length(), defIdx + 360)) : "";
                int holeIdx = audit.indexOf("\"holeClusters\":");
                String rawHoles = holeIdx >= 0 ? audit.substring(holeIdx + 15, Math.min(audit.length(), holeIdx + 240)) : "";
                int macIdx = audit.indexOf("\"insideRdMacroSections\":");
                String rawMac = (im > 0 && macIdx >= 0) ? audit.substring(macIdx + 24, Math.min(audit.length(), macIdx + 240)) : "";
                defectSummaries.add(String.format(Locale.ROOT,
                        "yaw%.0f[blk=%d,holePx=%d,moatPx=%d,rdMacroPx=%d,zLight=%d,miss=%d,mac=%s,holes=%s,defs=%s]",
                        yaw, bs, ih, sm, im, zl, mc, rawMac, rawHoles, rawDefs));
            }
        }
        boolean passed = viewsChecked == yaws.length && totalTerrainPx > 50_000
                && blackSections == 0 && interiorHolePx == 0 && seamMoatPx == 0
                && insideRdMacroPx == 0 && zeroLightSurface == 0 && missingCols == 0;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_WATERTIGHT_TERRAIN\",\"passed\":%s,\"viewsChecked\":%d,\"terrainPixels\":%d,"
                        + "\"blackSections\":%d,\"interiorHolePx\":%d,\"seamMoatPx\":%d,\"insideRdMacroPx\":%d,"
                        + "\"zeroLightSurface\":%d,\"missingCols\":%d,\"defects\":\"%s\"}",
                passed, viewsChecked, totalTerrainPx, blackSections, interiorHolePx, seamMoatPx,
                insideRdMacroPx, zeroLightSurface, missingCols, String.join(";", defectSummaries));
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static ProbeCommand.SemanticOutcome runP33BiomeFidelity(
            HttpClient http, int port, int liveW, int liveH, double r0Xz) throws Exception {
        ProbeCommand.setPoseOnly(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, true);
        ProbeCommand.waitForPendingZero(http, port, 20_000L);
        waitUntilMacroLoaded(http, port, 640, r0Xz > 300.0 ? 330 : 375, liveW, liveH, 12_000L);
        float[] bestLod0 = null;
        float[] bestLod0Biome = null;
        float[] bestMacro = null;
        double bestPairDeltaE = 999.0;
        List<float[]> lod0Rgbs = new ArrayList<>();
        List<float[]> lod0Biomes = new ArrayList<>();
        List<Integer> lod0Skies = new ArrayList<>();
        List<float[]> macRgbs = new ArrayList<>();
        List<float[]> macBiomes = new ArrayList<>();
        List<Integer> macSkies = new ArrayList<>();
        int[] sampleXs = {440, 540, 580, 640, 740, 840};
        List<int[]> gridCoords = new ArrayList<>(120);
        for (int py = 500; py >= 310; py -= 10) {
            for (int px : sampleXs) {
                gridCoords.add(new int[]{px, py});
            }
        }
        for (String xr : ProbeCommand.inspectPixels(http, port, gridCoords, liveW, liveH)) {
            if (!xr.contains("\"isSky\":false")) {
                continue;
            }
            int sky = VoxelCDebugCli.extractInt(xr, "skyLight", 15);
            if (sky < 11) {
                continue;
            }
            int lod = VoxelCDebugCli.extractInt(xr, "clipmapLod", -1);
            float[] rgb = extractStageColor(xr, "4_after_translucent");
            float[] biomeRgb = extractBiomeRgb(xr);
            if (rgb == null || !(rgb[1] > rgb[0] && rgb[1] >= rgb[2]) || biomeRgb == null) {
                continue;
            }
            if (lod == 0) {
                lod0Rgbs.add(rgb);
                lod0Biomes.add(biomeRgb);
                lod0Skies.add(sky);
            } else if (lod >= 1) {
                macRgbs.add(rgb);
                macBiomes.add(biomeRgb);
                macSkies.add(sky);
            }
        }
        for (int minSkyReq : new int[]{14, 11}) {
            for (int i = lod0Rgbs.size() - 1; i >= 0; i--) {
                if (lod0Skies.get(i) < minSkyReq) {
                    continue;
                }
                for (int j = 0; j < macRgbs.size(); j++) {
                    if (macSkies.get(j) < minSkyReq) {
                        continue;
                    }
                    if (ProbeCommand.deltaE76(lod0Biomes.get(i), macBiomes.get(j)) <= 18.0) {
                        double de = ProbeCommand.deltaE76(lod0Rgbs.get(i), macRgbs.get(j));
                        if (de < bestPairDeltaE) {
                            bestLod0 = lod0Rgbs.get(i);
                            bestLod0Biome = lod0Biomes.get(i);
                            bestMacro = macRgbs.get(j);
                            bestPairDeltaE = de;
                        }
                    }
                }
            }
            if (bestMacro != null) {
                break;
            }
        }
        if (bestMacro == null && !lod0Rgbs.isEmpty() && !macRgbs.isEmpty()) {
            bestLod0 = lod0Rgbs.getLast();
            bestMacro = macRgbs.getFirst();
            bestPairDeltaE = ProbeCommand.deltaE76(bestLod0, bestMacro);
        }
        boolean passed = bestLod0 != null && bestMacro != null && bestPairDeltaE <= 16.0;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_BIOME_COLOR_FIDELITY\",\"passed\":%s,\"deltaE\":%.2f,\"hasLod0\":%s,\"hasMacro\":%s,\"matchedBiome\":%s}",
                passed, bestPairDeltaE, !lod0Rgbs.isEmpty(), !macRgbs.isEmpty(), bestLod0Biome != null);
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static ProbeCommand.SemanticOutcome runP33MacroLightContrast(
            HttpClient http, int port, int liveW, int liveH) throws Exception {
        ProbeCommand.lockPoseAndSteady(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, true);
        ProbeCommand.waitForPendingZero(http, port, 12_000L);
        double minLuma = 1.0;
        double maxLuma = 0.0;
        int macroHits = 0;
        List<int[]> contrastCoords = new ArrayList<>(25);
        for (int py = 420; py >= 360; py -= 15) {
            for (int px = 440; px <= 840; px += 100) {
                contrastCoords.add(new int[]{px, py});
            }
        }
        for (String xr : ProbeCommand.inspectPixels(http, port, contrastCoords, liveW, liveH)) {
            if (!xr.contains("\"isSky\":false")) {
                continue;
            }
            int lod = VoxelCDebugCli.extractInt(xr, "clipmapLod", 0);
            float[] rgb = extractStageColor(xr, "4_after_translucent");
            if (lod >= 1 && rgb != null) {
                macroHits++;
                double lum = ProbeCommand.relativeLuma(rgb);
                minLuma = Math.min(minLuma, lum);
                maxLuma = Math.max(maxLuma, lum);
            }
        }
        double contrast = macroHits >= 2 ? (maxLuma - minLuma) : 0.0;
        boolean passed = macroHits >= 2 && contrast >= 0.08;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_MACRO_LIGHT_CONTRAST\",\"passed\":%s,\"macroHits\":%d,\"contrast\":%.3f}",
                passed, macroHits, contrast);
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static ProbeCommand.SemanticOutcome runB1OceanProbe(HttpClient http, int port, int liveW, int liveH)
            throws Exception {
        ProbeCommand.setPoseOnly(http, port, 0.5, 135.0, 0.5, 145.0, 8.0, true);
        ProbeCommand.waitForPendingZero(http, port, 15_000L);
        waitUntilPixelLoaded(http, port, 640, 405, liveW, liveH, 10_000L);
        if (liveH > 720) {
            waitUntilMacroLoaded(http, port, 640, 336, liveW, liveH, 15_000L);
        }
        int[] probeYs = {710, 665, 620, 530, 485, 465, 445, 420, 405, 390, 375, 360, 345, 338, 336, 334, 330, 328, 322, 315};
        List<int[]> oceanCoords = new ArrayList<>(probeYs.length);
        for (int py : probeYs) {
            oceanCoords.add(new int[]{640, py});
        }
        double maxDeltaY = 0.0;
        record OceanSample(int lod, float[] rgb, float[] biomeRgb) {}
        List<OceanSample> hits = new ArrayList<>();
        String[] sampleLogByLod = new String[4];
        int stream0WaterHits = 0;
        for (String xr : ProbeCommand.inspectPixels(http, port, oceanCoords, liveW, liveH)) {
            if (!xr.contains("\"isSky\":false")) {
                continue;
            }
            int lod = VoxelCDebugCli.extractInt(xr, "clipmapLod", -1);
            int streamType = VoxelCDebugCli.extractInt(xr, "streamType", -1);
            int tintType = VoxelCDebugCli.extractInt(xr, "tintType", -1);
            double gpuY = CliSupport.extractDouble(xr, "worldY", Double.NaN);
            float[] rgb = extractStageColor(xr, "4_after_translucent");
            if (lod < 0 || lod >= sampleLogByLod.length || rgb == null) {
                continue;
            }
            float[] opqRgb = extractStageColor(xr, "2_after_blit_opaque");
            boolean translucentWaterComposite = opqRgb != null
                    && (Math.abs(rgb[0] - opqRgb[0]) + Math.abs(rgb[1] - opqRgb[1]) + Math.abs(rgb[2] - opqRgb[2])) > 0.03f
                    && Double.isFinite(gpuY) && gpuY <= 63.0;
            double expectedMacroWaterY = 63.0 - ((1.0 / 9.0) + 0.001);
            boolean isOceanHit = (lod == 0 && (xr.contains("minecraft:water") || translucentWaterComposite))
                    || (lod >= 1 && tintType == 4 && Double.isFinite(gpuY) && Math.abs(gpuY - expectedMacroWaterY) <= 0.25);
            if (!isOceanHit) {
                continue;
            }
            if (streamType == 0 && tintType == 4 && Double.isFinite(gpuY)) {
                stream0WaterHits++;
                maxDeltaY = Math.max(maxDeltaY, Math.abs(gpuY - expectedMacroWaterY));
            }
            float[] biomeRgb = tintType == 4 ? extractBiomeRgb(xr) : null;
            hits.add(new OceanSample(lod, rgb, biomeRgb));
            sampleLogByLod[lod] = String.format(Locale.ROOT, "L%d(s%d,t%d,y=%.3f)", lod, streamType, tintType, gpuY);
        }
        int ringsFound = 0;
        List<String> ringLogs = new ArrayList<>();
        for (String log : sampleLogByLod) {
            if (log != null) {
                ringsFound++;
                ringLogs.add(log);
            }
        }
        double sameBiomeMaxDeltaE = 0.0;
        double crossBiomeMaxDeltaE = 0.0;
        int sameBiomeTransitions = 0;
        for (int i = 1; i < hits.size(); i++) {
            OceanSample prev = hits.get(i - 1);
            OceanSample curr = hits.get(i);
            if (prev.lod() == curr.lod()) {
                continue;
            }
            boolean distinctWaterBiome = prev.biomeRgb() != null && curr.biomeRgb() != null
                    && ProbeCommand.deltaE76(prev.biomeRgb(), curr.biomeRgb()) > 8.0;
            double de = ProbeCommand.deltaE76(prev.rgb(), curr.rgb());
            if (distinctWaterBiome) {
                crossBiomeMaxDeltaE = Math.max(crossBiomeMaxDeltaE, de);
            } else {
                sameBiomeMaxDeltaE = Math.max(sameBiomeMaxDeltaE, de);
                sameBiomeTransitions++;
            }
        }
        double maxDeltaE = sameBiomeTransitions > 0 ? sameBiomeMaxDeltaE : crossBiomeMaxDeltaE;
        boolean passed = ringsFound >= 2 && stream0WaterHits >= 1 && maxDeltaY <= 0.01 && maxDeltaE <= 12.0;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"B1\",\"passed\":%s,\"ringsFound\":%d,\"maxDeltaY\":%.4f,\"maxDeltaE\":%.2f,\"samples\":%s}",
                passed, ringsFound, maxDeltaY, maxDeltaE, VoxelCDebugCli.quote(String.join(",", ringLogs)));
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static ProbeCommand.SemanticOutcome runB2CanopyProbe(
            HttpClient http, int port, int liveW, int liveH, double r0Xz) throws Exception {
        ProbeCommand.lockPoseAndSteady(http, port, 0.5, 135.0, 0.5, 145.0, 12.0, true);
        String waterXr = ProbeCommand.inspectPixel(http, port, 640, 560, liveW, liveH);
        double waterU = CliSupport.extractDouble(waterXr, "texU", Double.NaN);
        double waterV = CliSupport.extractDouble(waterXr, "texV", Double.NaN);

        ProbeCommand.setPoseOnly(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, true);
        ProbeCommand.waitForPendingZero(http, port, 15_000L);
        waitUntilMacroLoaded(http, port, 640, r0Xz > 300.0 ? 330 : 375, liveW, liveH, 12_000L);

        int leafX = -1;
        int leafY = -1;
        String leafXr1 = "";
        int[][] candidates = {
                {640, 375}, {540, 405}, {620, 375}, {320, 405}, {320, 375},
                {640, 405}, {700, 400}, {740, 420}, {540, 390}, {640, 390}
        };
        List<String> leafXrs = ProbeCommand.inspectPixels(http, port, List.of(candidates), liveW, liveH);
        for (int i = 0; i < candidates.length && i < leafXrs.size(); i++) {
            int[] c = candidates[i];
            String xr = leafXrs.get(i);
            int lod = VoxelCDebugCli.extractInt(xr, "clipmapLod", 0);
            int tintType = VoxelCDebugCli.extractInt(xr, "tintType", -1);
            float[] rgb = extractStageColor(xr, "4_after_translucent");
            boolean green = rgb != null && rgb[1] > rgb[0] && rgb[1] > rgb[2];
            if (lod >= 1 && (xr.contains("_leaves") || tintType == 2 || (tintType == 1 && green))) {
                leafX = c[0];
                leafY = c[1];
                leafXr1 = xr;
                break;
            }
        }
        if (leafX < 0) {
            return new ProbeCommand.SemanticOutcome(false,
                    "{\"id\":\"B2\",\"passed\":false,\"error\":\"No LOD>=1 canopy leaf pixel hit\"}");
        }
        ProbeCommand.lockPoseAndSteady(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, false);
        Thread.sleep(350L);
        String leafXr2 = ProbeCommand.inspectPixel(http, port, leafX, leafY, liveW, liveH);
        float[] rgb1 = extractStageColor(leafXr1, "4_after_translucent");
        double u1 = CliSupport.extractDouble(leafXr1, "texU", Double.NaN);
        double v1 = CliSupport.extractDouble(leafXr1, "texV", Double.NaN);
        double u2 = CliSupport.extractDouble(leafXr2, "texU", Double.NaN);
        double v2 = CliSupport.extractDouble(leafXr2, "texV", Double.NaN);
        double sat = rgb1 != null ? ProbeCommand.hsvSaturation(rgb1) : 0.0;
        boolean greenDom = rgb1 != null && rgb1[1] > rgb1[0] && rgb1[1] > rgb1[2];
        boolean waterUvHit = Double.isFinite(waterU) && Double.isFinite(u1)
                && (Math.abs(u1 - waterU) + Math.abs(v1 - waterV) < 0.008);
        double uvJump = (Double.isFinite(u1) && Double.isFinite(u2)) ? Math.hypot(u2 - u1, v2 - v1) : 1.0;

        ProbeCommand.lockPoseAndSteady(http, port, 128.0, 265.0, 8.0, 0.0, 30.0, false);
        safeCommand(http, port, "forceload add 112 0 143 15");
        safeCommand(http, port, "fill 112 260 0 143 260 15 minecraft:grass_block");
        safeCommand(http, port, "fill 128 261 0 143 261 15 minecraft:short_grass");
        ProbeCommand.waitForPendingZero(http, port, 10_000L);
        double deckOffset = r0Xz + 128.0;
        double camX = 128.0;
        double camZ = 8.0 - deckOffset;
        double camY = 260.0 + deckOffset * 0.45;
        double pitchDeg = Math.toDegrees(Math.atan2(deckOffset * 0.45, deckOffset));
        int offsetPx = Math.max(8, (int) Math.round(7.5 * 514.13 / Math.hypot(deckOffset, deckOffset * 0.45)));
        int barePx = 640 + offsetPx;
        int floraPx = 640 - offsetPx;
        ProbeCommand.setPoseOnly(http, port, camX, camY, camZ, 0.0, pitchDeg, false);
        ProbeCommand.waitForPendingZero(http, port, 10_000L);
        waitUntilPixelMinY(http, port, barePx, 360, liveW, liveH, 259.0, 10_000L);
        waitUntilMacroLoaded(http, port, barePx, 360, liveW, liveH, 12_000L);
        waitUntilPixelMinY(http, port, floraPx, 360, liveW, liveH, 259.0, 8_000L);
        ProbeCommand.setPoseOnly(http, port, camX, camY, camZ, 0.0, pitchDeg, true);
        ProbeCommand.waitForPendingZero(http, port, 10_000L);
        List<String> deckXrs = ProbeCommand.inspectPixels(
                http, port, List.of(new int[]{barePx, 360}, new int[]{floraPx, 360}), liveW, liveH);
        String bareXr = deckXrs.get(0);
        String floraXr = deckXrs.get(1);
        float[] bareRgb = extractStageColor(bareXr, "4_after_translucent");
        float[] floraRgb = extractStageColor(floraXr, "4_after_translucent");
        double bareY = CliSupport.extractDouble(bareXr, "worldY", Double.NaN);
        double floraY = CliSupport.extractDouble(floraXr, "worldY", Double.NaN);
        int bareLod = VoxelCDebugCli.extractInt(bareXr, "clipmapLod", -1);
        int floraLod = VoxelCDebugCli.extractInt(floraXr, "clipmapLod", -1);
        double topLumaDelta = (bareRgb != null && floraRgb != null)
                ? Math.abs(ProbeCommand.relativeLuma(bareRgb) - ProbeCommand.relativeLuma(floraRgb)) : 0.0;

        boolean passed = sat >= 0.25 && greenDom && !waterUvHit && uvJump <= 1e-4
                && bareY >= 259.0 && floraY >= 259.0 && bareLod >= 1 && floraLod >= 1 && topLumaDelta <= 0.15;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"B2\",\"passed\":%s,\"canopySat\":%.3f,\"greenDom\":%s,"
                        + "\"waterUvHit\":%s,\"uvJump\":%.5f,\"topLumaDelta\":%.3f,"
                        + "\"bareY\":%.1f,\"floraY\":%.1f,\"bareLod\":%d,\"floraLod\":%d}",
                passed, sat, greenDom, waterUvHit, uvJump, topLumaDelta, bareY, floraY, bareLod, floraLod);
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static ProbeCommand.SemanticOutcome runB3StainedGlassProbe(HttpClient http, int port, int liveW, int liveH)
            throws Exception {
        double microLodScale = 0.45 * (liveH / 720.0);
        VoxelCDebugCli.post(http, port, "/api/config",
                String.format(Locale.ROOT,
                        "{\"clipmapMaxLod\":1,\"clipmapLodScale\":0.25,\"qualityErrorPx\":1.5,\"microLodScale\":%.4f,\"maxFrustumDistance\":16}",
                        microLodScale), 15);
        safeCommand(http, port, "forceload add 0 0 15 15");
        safeCommand(http, port, "fill 2 260 2 9 268 9 minecraft:black_concrete");
        safeCommand(http, port, "fill 1 260 1 1 268 9 minecraft:red_stained_glass");
        safeCommand(http, port, "fill 1 260 1 9 268 1 minecraft:red_stained_glass");

        ProbeCommand.lockPoseAndSteady(http, port, -14.18, 262.9, -16.68, -45.0, 0.0, true);
        ProbeCommand.waitForPendingZero(http, port, 10_000L);
        String xr25 = ProbeCommand.inspectPixel(http, port, 640, 360, liveW, liveH);
        ProbeCommand.lockPoseAndSteady(http, port, -88.42, 262.9, -90.92, -45.0, 0.0, true);
        String xr130 = ProbeCommand.inspectPixel(http, port, 640, 360, liveW, liveH);
        ProbeCommand.lockPoseAndSteady(http, port, -102.57, 262.9, -105.07, -45.0, 0.0, true);
        String xr150 = ProbeCommand.inspectPixel(http, port, 640, 360, liveW, liveH);

        float[] rgb25 = extractStageColor(xr25, "4_after_translucent");
        float[] rgb130 = extractStageColor(xr130, "4_after_translucent");
        float[] rgb150 = extractStageColor(xr150, "4_after_translucent");
        boolean opaqueGlass130 = VoxelCDebugCli.extractInt(xr130, "streamType", 0) == 1;
        boolean opaqueGlass150 = VoxelCDebugCli.extractInt(xr150, "streamType", 0) == 1;
        boolean solidifyPop = !opaqueGlass130 && opaqueGlass150;
        double deltaE130To150 = (rgb130 != null && rgb150 != null) ? ProbeCommand.deltaE76(rgb130, rgb150) : 999.0;
        double deltaE25To150 = (rgb25 != null && rgb150 != null) ? ProbeCommand.deltaE76(rgb25, rgb150) : 999.0;
        double maxDeltaE = Math.max(deltaE130To150, deltaE25To150);
        boolean passed = rgb25 != null && rgb130 != null && rgb150 != null
                && maxDeltaE <= 8.0 && !solidifyPop && !opaqueGlass150;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"B3\",\"passed\":%s,\"deltaE130To150\":%.2f,\"deltaE25To150\":%.2f,"
                        + "\"opaqueGlass130\":%s,\"opaqueGlass150\":%s,\"solidifyPop\":%s}",
                passed, deltaE130To150, deltaE25To150, opaqueGlass130, opaqueGlass150, solidifyPop);
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static void waitUntilLodZeroLoaded(
            HttpClient http, int port, int x, int y, int liveW, int liveH, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String xr = ProbeCommand.inspectPixel(http, port, x, y, liveW, liveH);
            if (xr != null && xr.contains("\"isSky\":false")
                    && VoxelCDebugCli.extractInt(xr, "clipmapLod", -1) == 0) {
                return;
            }
            Thread.sleep(250L);
        }
    }

    private static void waitUntilPixelLoaded(
            HttpClient http, int port, int x, int y, int liveW, int liveH, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String xr = ProbeCommand.inspectPixel(http, port, x, y, liveW, liveH);
            if (xr != null && xr.contains("\"isSky\":false")) {
                return;
            }
            Thread.sleep(250L);
        }
    }

    private static void waitUntilMacroLoaded(
            HttpClient http, int port, int x, int y, int liveW, int liveH, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String xr = ProbeCommand.inspectPixel(http, port, x, y, liveW, liveH);
            if (xr != null && xr.contains("\"isSky\":false")
                    && VoxelCDebugCli.extractInt(xr, "clipmapLod", 0) >= 1) {
                return;
            }
            Thread.sleep(300L);
        }
    }

    private static void waitUntilPixelMinY(
            HttpClient http, int port, int x, int y, int liveW, int liveH, double minWorldY, long timeoutMs)
            throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String xr = ProbeCommand.inspectPixel(http, port, x, y, liveW, liveH);
            double wy = CliSupport.extractDouble(xr, "worldY", Double.NaN);
            if (xr != null && xr.contains("\"isSky\":false") && Double.isFinite(wy) && wy >= minWorldY) {
                return;
            }
            Thread.sleep(300L);
        }
    }

    static void safeCommand(HttpClient http, int port, String command) {
        try {
            VoxelCDebugCli.post(http, port, "/api/automation/command",
                    "{\"command\":" + VoxelCDebugCli.quote(command) + "}", 30);
        } catch (Exception _) {
            // Best effort world cleanup/setup
        }
    }

    private static float[] extractBiomeRgb(String json) {
        String hex = CliSupport.extractStr(json, "biomeTintArgbHex", "");
        if (hex.length() < 10 || !hex.startsWith("0x")) {
            return null;
        }
        try {
            int argb = (int) Long.parseLong(hex.substring(2), 16);
            if ((argb & 0xFFFFFF) == 0) {
                return null;
            }
            return new float[]{((argb >>> 16) & 0xFF) / 255f, ((argb >>> 8) & 0xFF) / 255f, (argb & 0xFF) / 255f};
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static float[] extractStageColor(String json, String stageKey) {
        if (json == null) {
            return null;
        }
        Matcher m = Pattern.compile("\"" + stageKey + "\"\\s*:\\s*\\[\\s*([^,\\]]+)\\s*,\\s*([^,\\]]+)\\s*,\\s*([^,\\]]+)")
                .matcher(json);
        if (!m.find()) {
            return null;
        }
        return new float[]{
                Float.parseFloat(m.group(1).trim()),
                Float.parseFloat(m.group(2).trim()),
                Float.parseFloat(m.group(3).trim())
        };
    }
}
