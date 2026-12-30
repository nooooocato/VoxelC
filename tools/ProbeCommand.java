import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * JDK 25 JEP 458 sibling CLI handler for {@code frame-audit}, {@code probe}, {@code e2a-plan},
 * {@code semantic-probe}, {@code watertight-probe}, {@code p33-probe}, and {@code e2a-run}. Heavy
 * pixel-XRay semantic &amp; P3.3 visual probes live in {@link VisualOracleProbes}; shared
 * parsing/process/hashing helpers live in {@link CliSupport}.
 */
public final class ProbeCommand {

    record SemanticOutcome(boolean passed, String json) {}

    /**
     * Canonical scene IDs for {@code runWatertightFiveSceneSuite} and {@code --scene} filtering.
     */
    private static final List<String> ALL_WATERTIGHT_SCENES =
            List.of(
                    "submergedSeafloor",
                    "cliffRims",
                    "highAltitudeTurn",
                    "lodWaterSeam",
                    "unloadedFrontier");

    private ProbeCommand() {}

    /**
     * Executes single-frame VRAM + full-screen {@code VIS_BUFFER} + {@code R0_xz} transition-band
     * audit.
     */
    static int handleFrameAudit(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String label = VoxelCDebugCli.parseStrOpt(args, "--label", "frame_audit");
        boolean strict = args.contains("--strict");
        boolean strict360 = args.contains("--strict360");
        boolean xrayFirst = args.contains("--xray-first");
        String body =
                strict360
                        ? "{\"label\":" + VoxelCDebugCli.quote(label) + ",\"strict360\":true}"
                        : "{\"label\":" + VoxelCDebugCli.quote(label) + "}";
        HttpResponse<String> res =
                VoxelCDebugCli.post(http, port, "/api/inspect/frame-audit", body, 65);
        String resp = res.body() == null ? "" : res.body();
        out.println(resp);
        boolean ok = res.statusCode() == 200 && !resp.contains("\"ok\":false");
        boolean passed = ok && !resp.contains("\"passed\":false");
        if (xrayFirst && ok && !passed) {
            int sx = VoxelCDebugCli.extractInt(resp, "sampleX", -1);
            int sy = VoxelCDebugCli.extractInt(resp, "sampleY", -1);
            if (sx < 0 || sy < 0) {
                sx = VoxelCDebugCli.extractInt(resp, "centerX", -1);
                sy = VoxelCDebugCli.extractInt(resp, "centerY", -1);
            }
            if (sx >= 0 && sy >= 0) {
                int w = Math.max(1, VoxelCDebugCli.extractInt(resp, "viewportWidth", 1280));
                int h = Math.max(1, VoxelCDebugCli.extractInt(resp, "viewportHeight", 720));
                // sampleX/sampleY/centerX/centerY from frame-audit are already in native viewport
                // coordinates.
                out.println(
                        "{\"autoXray\":" + inspectPixelRaw(http, port, sx, sy, w, h, false) + "}");
            }
        }
        if (!ok || (strict && !passed)) {
            err.println(
                    "[FRAME_AUDIT_FAILED] Full-screen VRAM / transition-band audit detected defects");
            return 1;
        }
        return 0;
    }

    static String runFrameAudit(HttpClient http, int port, String label) throws Exception {
        String body = "{\"label\":" + VoxelCDebugCli.quote(label) + "}";
        return VoxelCDebugCli.post(http, port, "/api/inspect/frame-audit", body, 65).body();
    }

    static int handleProbe(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String body = buildProbeBody(args);
        HttpResponse<String> res = VoxelCDebugCli.post(http, port, "/api/capture/probe", body, 65);
        String resp = res.body() == null ? "" : res.body();
        out.println(resp);
        boolean ok =
                res.statusCode() == 200
                        && !resp.contains("\"ok\":false")
                        && !resp.contains("\"passed\":false")
                        && VoxelCDebugCli.extractInt(resp, "vvlVoxelCErrorCount", 0) == 0;
        if (!ok) {
            err.println("[PROBE_FAILED] Temporal probe failed or reported VoxelC VVL errors");
            return 1;
        }
        return 0;
    }

    static int handleE2aPlan(Path repoRoot, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        List<String> explicitPaths = new ArrayList<>();
        boolean hasFilesOpt = false;
        for (int i = 0; i < args.size(); i++) {
            if ("--files".equals(args.get(i))) {
                hasFilesOpt = true;
                while (i + 1 < args.size() && !args.get(i + 1).startsWith("--")) {
                    for (String part : args.get(++i).split(",")) {
                        String trimmed = part.trim();
                        if (!trimmed.isEmpty()) {
                            explicitPaths.add(trimmed);
                        }
                    }
                }
            }
        }
        if (hasFilesOpt && explicitPaths.isEmpty()) {
            err.println(
                    "Usage: e2a-plan [--base <sha>] [--files <path1,path2|path1 path2...>] [--full]");
            return 2;
        }
        boolean forceFull = args.contains("--full");
        List<String> paths;
        try {
            paths =
                    hasFilesOpt
                            ? explicitPaths
                            : gitChangedPaths(
                                    repoRoot, VoxelCDebugCli.parseStrOpt(args, "--base", "HEAD~1"));
        } catch (IllegalArgumentException ex) {
            err.println("[E2A_PLAN_ERROR] " + ex.getMessage());
            return 2;
        }
        out.println(classifyChangedPaths(paths, forceFull));
        return 0;
    }

    /**
     * Deterministically classifies changed file paths into mandatory domain-scoped 4-lane E2A
     * verification tiers (fail-closed).
     */
    public static String classifyChangedPaths(List<String> rawPaths) {
        return classifyChangedPaths(rawPaths, false);
    }

    /** Deterministically classifies changed file paths with optional {@code forceFull} override. */
    public static String classifyChangedPaths(List<String> rawPaths, boolean forceFull) {
        return E2aScopeClassifier.classify(rawPaths, forceFull).toJson();
    }

    /** Delegates structured cross-lane escalation advice to {@link E2aScopeClassifier}. */
    public static String computeEscalationJson(
            String profile,
            boolean passed,
            int vvlErrors,
            int maxHotVgpr,
            long localMemBytes,
            boolean escalatedInPlace) {
        return E2aScopeClassifier.computeEscalationJson(
                profile, passed, vvlErrors, maxHotVgpr, localMemBytes, escalatedInPlace);
    }

    /**
     * Runs live semantic visual &amp; material oracles ({@code B1} ocean cross-ring height/color,
     * {@code B2} canopy leaf saturation / zero water-UV animation / {@code +Y} luma parity, and
     * {@code B3} stained glass {@code 130–150m} color continuity) using existing automation
     * endpoints.
     */
    static int handleSemanticProbe(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String which =
                VoxelCDebugCli.parseStrOpt(args, "--oracles", "B1,B2,B3").toUpperCase(Locale.ROOT);
        boolean reportOnly = args.contains("--report-only");
        boolean all = which.contains("ALL");
        boolean runB1 = all || which.contains("B1");
        boolean runB2 = all || which.contains("B2");
        boolean runB3 = all || which.contains("B3");
        boolean runSprintFov = all || which.contains("SPRINT_FOV") || which.contains("SPRINTFOV");
        boolean runCaveBfs = all || which.contains("CAVE_BFS") || which.contains("UNDER_ROOF");
        boolean runBaseAlbedo =
                all || which.contains("BASE_ALBEDO") || which.contains("BASEALBEDO");
        boolean runSteepSlope =
                all || which.contains("STEEP_SLOPE") || which.contains("STEEPSLOPE");
        boolean runBackwardFlight =
                all || which.contains("BACKWARD_FLIGHT") || which.contains("BACKWARDFLIGHT");
        boolean runColdBackward =
                all
                        || which.contains("COLD_BACKWARD_FRONTIER")
                        || which.contains("COLDBACKWARDFRONTIER");
        boolean runColdRandom =
                which.contains("COLD_RANDOM_FLIGHT") || which.contains("COLDRANDOMFLIGHT");
        boolean runRadialLoad =
                all || which.contains("RADIAL_LOAD") || which.contains("RADIALLOAD");
        boolean hasExplicitOrigin = !VoxelCDebugCli.parseStrOpt(args, "--origin", "").isBlank();
        double[] coldOrigin =
                ColdFrontierAndFlightCommand.parseOriginOpt(
                        args,
                        new double[] {
                            ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_X,
                            ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_Y,
                            ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_Z
                        });
        double coldSpeedMps =
                parseDoubleOpt(
                        args,
                        "--speed-mps",
                        runColdRandom && !runColdBackward
                                ? ColdRandomFlightOracle.DEFAULT_SPEED_MPS
                                : ColdFrontierAndFlightCommand.DEFAULT_COLD_SPEED_MPS);
        double coldDurationSec =
                parseDoubleOpt(
                        args,
                        "--duration-sec",
                        runColdRandom && !runColdBackward
                                ? ColdRandomFlightOracle.DEFAULT_DURATION_SEC
                                : ColdFrontierAndFlightCommand.DEFAULT_COLD_DURATION_SEC);
        long randomSeed =
                ColdRandomFlightOracle.parseSeedOpt(args, ColdRandomFlightOracle.DEFAULT_SEED);
        String b1Json = "{\"id\":\"B1\",\"skipped\":true,\"passed\":true}";
        String b2Json = "{\"id\":\"B2\",\"skipped\":true,\"passed\":true}";
        String b3Json = "{\"id\":\"B3\",\"skipped\":true,\"passed\":true}";
        String sprintJson = "{\"id\":\"SPRINT_FOV\",\"skipped\":true,\"passed\":true}";
        String caveJson = "{\"id\":\"CAVE_BFS\",\"skipped\":true,\"passed\":true}";
        String albedoJson = "{\"id\":\"BASE_ALBEDO\",\"skipped\":true,\"passed\":true}";
        String slopeJson = "{\"id\":\"STEEP_SLOPE\",\"skipped\":true,\"passed\":true}";
        String backwardJson = "{\"id\":\"BACKWARD_FLIGHT\",\"skipped\":true,\"passed\":true}";
        String coldBackwardJson =
                "{\"id\":\"COLD_BACKWARD_FRONTIER\",\"skipped\":true,\"passed\":true}";
        String coldRandomJson = "{\"id\":\"COLD_RANDOM_FLIGHT\",\"skipped\":true,\"passed\":true}";
        String radialLoadJson = "{\"id\":\"RADIAL_LOAD\",\"skipped\":true,\"passed\":true}";
        boolean b1Ok = true, b2Ok = true, b3Ok = true;
        boolean sprintOk = true,
                caveOk = true,
                albedoOk = true,
                slopeOk = true,
                backwardOk = true,
                coldBackwardOk = true;
        boolean coldRandomOk = true, radialLoadOk = true;
        String initStatus = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int liveW = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportWidth", 1280));
        int liveH = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportHeight", 720));
        int rdChunks = Math.max(4, VoxelCDebugCli.extractInt(initStatus, "renderDistance", 12));
        double r0Xz = rdChunks * 16.0 + 16.0;
        int policyMaxLod = VoxelCDebugCli.extractInt(initStatus, "policyMaxActiveLod", 1);
        int prevClipmapMaxLod = policyMaxLod;
        int prevMaxFrustum = 128;
        try {
            String cfgBody = VoxelCDebugCli.get(http, port, "/api/config", 10).body();
            prevClipmapMaxLod =
                    Math.max(0, VoxelCDebugCli.extractInt(cfgBody, "clipmapMaxLod", policyMaxLod));
            prevMaxFrustum =
                    Math.max(2, VoxelCDebugCli.extractInt(cfgBody, "maxFrustumDistance", 128));
        } catch (Exception _) {
            // Keep policyMaxLod / 128 defaults
        }
        try {
            if (runB1 || runB2 || runBaseAlbedo) {
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/config",
                        "{\"clipmapMaxLod\":"
                                + policyMaxLod
                                + ",\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"maxFrustumDistance\":64}",
                        15);
                VisualOracleProbes.warmHorizonCorridor(http, port, rdChunks, liveW, liveH);
            }
            if (runB1) {
                SemanticOutcome r = VisualOracleProbes.runB1OceanProbe(http, port, liveW, liveH);
                b1Ok = r.passed();
                b1Json = r.json();
            }
            if (runB2) {
                SemanticOutcome r =
                        VisualOracleProbes.runB2CanopyProbe(http, port, liveW, liveH, r0Xz);
                b2Ok = r.passed();
                b2Json = r.json();
            }
            if (runB3) {
                SemanticOutcome r =
                        VisualOracleProbes.runB3StainedGlassProbe(http, port, liveW, liveH);
                b3Ok = r.passed();
                b3Json = r.json();
            }
            if (runSprintFov) {
                SemanticOutcome r =
                        VisualOracleProbes.runSprintFovChurnProbe(
                                http, port, liveW, liveH, reportOnly);
                sprintOk = r.passed();
                sprintJson = r.json();
            }
            if (runCaveBfs) {
                SemanticOutcome r =
                        VisualOracleProbes.runUnderRoofCaveBfsLeakProbe(
                                http, port, liveW, liveH, reportOnly);
                caveOk = r.passed();
                caveJson = r.json();
            }
            if (runBaseAlbedo) {
                SemanticOutcome r =
                        VisualOracleProbes.runCleanBaseAlbedoSeamProbe(
                                http, port, liveW, liveH, r0Xz, reportOnly);
                albedoOk = r.passed();
                albedoJson = r.json();
            }
            if (runSteepSlope) {
                SemanticOutcome r =
                        VisualOracleProbes.runSteepSlopeCrossLodSeamProbe(
                                http, port, liveW, liveH, r0Xz, reportOnly);
                slopeOk = r.passed();
                slopeJson = r.json();
            }
            if (runBackwardFlight) {
                SemanticOutcome r =
                        VisualOracleProbes.runBackwardFlightProbe(
                                http, port, liveW, liveH, reportOnly);
                backwardOk = r.passed();
                backwardJson = r.json();
            }
            if (runColdBackward) {
                SemanticOutcome r =
                        ColdFrontierAndFlightCommand.runColdBackwardFrontierProbe(
                                http,
                                port,
                                coldOrigin,
                                coldSpeedMps,
                                coldDurationSec,
                                reportOnly,
                                100L);
                coldBackwardOk = r.passed();
                coldBackwardJson = r.json();
            }
            if (runColdRandom) {
                SemanticOutcome r =
                        ColdRandomFlightOracle.runColdRandomFlightProbe(
                                http,
                                port,
                                randomSeed,
                                hasExplicitOrigin ? coldOrigin : null,
                                coldSpeedMps,
                                coldDurationSec,
                                reportOnly,
                                100L);
                coldRandomOk = r.passed();
                coldRandomJson = r.json();
            }
            if (runRadialLoad) {
                SemanticOutcome r =
                        ColdFrontierAndFlightCommand.runRadialLoadOrderProbe(
                                http, port, coldOrigin, rdChunks, reportOnly, 150L);
                radialLoadOk = r.passed();
                radialLoadJson = r.json();
            }
        } finally {
            VisualOracleProbes.safeCommand(http, port, "fill 110 259 -2 146 263 18 air");
            VisualOracleProbes.safeCommand(http, port, "fill 0 259 0 11 270 11 air");
            try {
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/config",
                        "{\"clipmapMaxLod\":"
                                + prevClipmapMaxLod
                                + ",\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"microLodScale\":1.0,"
                                + "\"maxFrustumDistance\":"
                                + prevMaxFrustum
                                + "}",
                        15);
            } catch (Exception _) {
                // Best effort config restoration
            }
        }
        boolean passed =
                b1Ok
                        && b2Ok
                        && b3Ok
                        && sprintOk
                        && caveOk
                        && albedoOk
                        && slopeOk
                        && backwardOk
                        && coldBackwardOk
                        && coldRandomOk
                        && radialLoadOk;
        String resp =
                "{\"ok\":"
                        + passed
                        + ",\"passed\":"
                        + passed
                        + ",\"reportOnly\":"
                        + reportOnly
                        + ",\"B1\":"
                        + b1Json
                        + ",\"B2\":"
                        + b2Json
                        + ",\"B3\":"
                        + b3Json
                        + ",\"SPRINT_FOV\":"
                        + sprintJson
                        + ",\"CAVE_BFS\":"
                        + caveJson
                        + ",\"BASE_ALBEDO\":"
                        + albedoJson
                        + ",\"STEEP_SLOPE\":"
                        + slopeJson
                        + ",\"BACKWARD_FLIGHT\":"
                        + backwardJson
                        + ",\"COLD_BACKWARD_FRONTIER\":"
                        + coldBackwardJson
                        + ",\"COLD_RANDOM_FLIGHT\":"
                        + coldRandomJson
                        + ",\"RADIAL_LOAD\":"
                        + radialLoadJson
                        + "}";
        out.println(resp);
        if (!passed) {
            err.println("[SEMANTIC_PROBE_FAILED] One or more semantic visual oracles failed");
            return 1;
        }
        return 0;
    }

    /**
     * Parses a comma-separated {@code --scene} filter into canonical scene names (empty set = all 5
     * scenes). Accepts short letters ({@code a..e}), aliases ({@code
     * seafloor,cliff,turn,water,frontier}), or exact names.
     */
    public static Set<String> parseSceneFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String tok = part.trim().toLowerCase(Locale.ROOT);
            if (tok.isEmpty() || "all".equals(tok)) {
                return Set.of();
            }
            String canonical =
                    switch (tok) {
                        case "a", "seafloor", "submerged", "submergedseafloor" ->
                                "submergedSeafloor";
                        case "b", "cliff", "cliffs", "rims", "cliffrims" -> "cliffRims";
                        case "c", "turn", "highalt", "rotation", "highaltitudeturn" ->
                                "highAltitudeTurn";
                        case "d", "water", "seam", "waterseam", "lodwaterseam" -> "lodWaterSeam";
                        case "e", "frontier", "unloaded", "horizon", "unloadedfrontier" ->
                                "unloadedFrontier";
                        default ->
                                throw new IllegalArgumentException(
                                        "Unknown --scene value '"
                                                + part.trim()
                                                + "' (expected seafloor|cliff|turn|water|frontier or a..e)");
                    };
            selected.add(canonical);
        }
        return Set.copyOf(selected);
    }

    /**
     * Runs the 5 mandatory {@code U1-0} Watertight &amp; Seam Oracles: (a) submerged seafloor, (b)
     * cliff rims &amp; black rim walls, (c) high-altitude fast yaw/pitch turn, (d) {@code LOD 0 <->
     * LOD 1} shallow-sand &amp; deep-ocean water seams, and (e) unloaded horizon frontier.
     */
    static int handleWatertightProbe(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String initStatus = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int liveW = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportWidth", 1280));
        int liveH = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportHeight", 720));
        int rdChunks = Math.max(2, VoxelCDebugCli.extractInt(initStatus, "renderDistance", 12));
        Set<String> sceneFilter = parseSceneFilter(VoxelCDebugCli.parseStrOpt(args, "--scene", ""));
        boolean failFast = !args.contains("--no-fail-fast");
        SemanticOutcome outcome =
                runWatertightFiveSceneSuite(
                        http, port, liveW, liveH, rdChunks, sceneFilter, failFast);
        out.println(outcome.json());
        if (!outcome.passed()) {
            err.println(
                    "[WATERTIGHT_PROBE_FAILED] One or more U1 5-scene watertight/seam oracles failed");
            return 1;
        }
        return 0;
    }

    private static SemanticOutcome runWatertightFiveSceneSuite(
            HttpClient http,
            int port,
            int liveW,
            int liveH,
            int rdChunks,
            Set<String> sceneFilter,
            boolean failFast)
            throws Exception {
        double r0Xz = rdChunks * 16.0 + 16.0;
        boolean runAll = sceneFilter == null || sceneFilter.isEmpty();
        boolean allOk = true;
        boolean abortedEarly = false;
        boolean horizonWarmed = false;
        List<String> executedScenes = new ArrayList<>();
        List<String> skippedScenes = new ArrayList<>();
        List<String> sceneEntries = new ArrayList<>();
        String waterSeamJson = "{\"skipped\":true}";
        String biomeSeamJson = "{\"skipped\":true}";

        if (runAll || sceneFilter.contains("submergedSeafloor")) {
            if (!horizonWarmed) {
                VisualOracleProbes.warmHorizonCorridor(http, port, rdChunks, liveW, liveH);
                horizonWarmed = true;
            }
            long seafloorSettleMs = rdChunks >= 24 ? 60_000L : 15_000L;
            setPoseOnly(http, port, -95.0, 54.0, -135.0, 145.0, 35.0, false);
            waitForPendingZero(http, port, seafloorSettleMs);
            VisualOracleProbes.waitUntilLodZeroLoaded(
                    http, port, 640, 620, liveW, liveH, Math.min(8_000L, seafloorSettleMs));
            lockPoseAndSteady(http, port, -95.0, 54.0, -135.0, 145.0, 35.0, true);
            String seafloorAudit = runFrameAudit(http, port, "u1_seafloor");
            boolean ok = isWatertightAuditClean(seafloorAudit, 5_000, false);
            if (!ok) {
                logAuditFailure(http, port, System.err, "submergedSeafloor", seafloorAudit, null);
            }
            executedScenes.add("submergedSeafloor");
            sceneEntries.add("\"submergedSeafloor\":" + ok);
            allOk &= ok;
            if (failFast && !allOk) abortedEarly = true;
        } else {
            skippedScenes.add("submergedSeafloor");
        }

        if (!abortedEarly && (runAll || sceneFilter.contains("cliffRims"))) {
            if (!horizonWarmed) {
                VisualOracleProbes.warmHorizonCorridor(http, port, rdChunks, liveW, liveH);
                horizonWarmed = true;
            }
            SemanticOutcome cliffOut = VisualOracleProbes.runP33WatertightTerrain(http, port, r0Xz);
            boolean ok = cliffOut.passed();
            if (!ok) {
                System.err.println("[WATERTIGHT_DETAIL] cliffRims=" + cliffOut.json());
            }
            executedScenes.add("cliffRims");
            sceneEntries.add("\"cliffRims\":" + ok);
            allOk &= ok;
            if (failFast && !allOk) abortedEarly = true;
        } else {
            skippedScenes.add("cliffRims");
        }

        if (!abortedEarly && (runAll || sceneFilter.contains("highAltitudeTurn"))) {
            long altSettleMs =
                    Math.max(
                            12_000L,
                            rdChunks >= 24 ? 90_000L : (rdChunks >= 12 ? 40_000L : 12_000L));
            setPoseOnly(http, port, 0.5, 280.0, 0.5, 0.0, 40.0, true);
            waitForPendingZero(http, port, altSettleMs);
            boolean probeOk = true;
            int rotHoles = 0;
            String turnProbeBody = "";
            if (liveW <= 1280 && liveH <= 720) {
                String turnProbeReq =
                        "{\"schema\":1,\"frames\":16,\"yawDegPerFrame\":8.0,\"pitchDegPerFrame\":-1.0,"
                                + "\"moveVecPerFrame\":[0.0,0.0,0.0],\"settle\":\"steady\","
                                + "\"oracles\":[\"abaFlicker\",\"rotationalHole\",\"flash\"],\"label\":\"u1_high_alt_turn\"}";
                turnProbeBody =
                        VoxelCDebugCli.post(http, port, "/api/capture/probe", turnProbeReq, 65)
                                .body();
                probeOk = isProbeOk(turnProbeBody);
                rotHoles = VoxelCDebugCli.extractInt(turnProbeBody, "rotationalHoleCount", 0);
            } else {
                for (double turnYaw : new double[] {90.0, 180.0, 270.0}) {
                    setPoseOnly(http, port, 0.5, 280.0, 0.5, turnYaw, 40.0, true);
                    waitForPendingZero(http, port, altSettleMs);
                    String stepAudit = runFrameAudit(http, port, "u1_high_alt_yaw" + (int) turnYaw);
                    rotHoles +=
                            Math.max(
                                    0,
                                    VoxelCDebugCli.extractInt(
                                            stepAudit, "interiorSkyHolePixelCount", 0));
                    if (!isWatertightAuditClean(stepAudit, 5_000, false)) {
                        probeOk = false;
                        logAuditFailure(
                                http,
                                port,
                                System.err,
                                "highAltitudeTurn_yaw" + (int) turnYaw,
                                stepAudit,
                                null);
                    }
                }
                lockPoseAndSteady(http, port, 0.5, 280.0, 0.5, 0.0, 40.0, true);
            }
            String turnAudit = runFrameAudit(http, port, "u1_high_alt_turn");
            boolean ok =
                    probeOk && rotHoles == 0 && isWatertightAuditClean(turnAudit, 5_000, false);
            if (!ok) {
                logAuditFailure(
                        http, port, System.err, "highAltitudeTurn", turnAudit, turnProbeBody);
            }
            executedScenes.add("highAltitudeTurn");
            sceneEntries.add("\"highAltitudeTurn\":" + ok);
            allOk &= ok;
            if (failFast && !allOk) abortedEarly = true;
        } else {
            skippedScenes.add("highAltitudeTurn");
        }

        if (!abortedEarly && (runAll || sceneFilter.contains("lodWaterSeam"))) {
            if (!horizonWarmed) {
                VisualOracleProbes.warmHorizonCorridor(http, port, rdChunks, liveW, liveH);
                horizonWarmed = true;
            }
            SemanticOutcome waterSeamOut =
                    VisualOracleProbes.runB1OceanProbe(http, port, liveW, liveH);
            SemanticOutcome biomeSeamOut =
                    VisualOracleProbes.runP33BiomeFidelity(http, port, liveW, liveH, r0Xz);
            String seamAudit = runFrameAudit(http, port, "u1_lod_water_seam");
            setPoseOnly(http, port, 0.5, 130.0, 0.5, 145.0, 12.0, true);
            waitForPendingZero(http, port, 12_000L);
            boolean pairwiseOk =
                    runFrozenPairwiseSeamProbe(http, port, r0Xz, r0Xz * 2.0, System.err);
            boolean ok =
                    waterSeamOut.passed()
                            && biomeSeamOut.passed()
                            && isWatertightAuditClean(seamAudit, 10_000, true)
                            && pairwiseOk;
            if (!ok) {
                logAuditFailure(http, port, System.err, "lodWaterSeam", seamAudit, null);
            }
            waterSeamJson = waterSeamOut.json();
            biomeSeamJson = biomeSeamOut.json();
            executedScenes.add("lodWaterSeam");
            sceneEntries.add("\"lodWaterSeam\":" + ok);
            allOk &= ok;
            if (failFast && !allOk) abortedEarly = true;
        } else {
            skippedScenes.add("lodWaterSeam");
        }

        if (!abortedEarly && (runAll || sceneFilter.contains("unloadedFrontier"))) {
            long frontierSettleMs = rdChunks >= 24 ? 60_000L : 15_000L;
            setPoseOnly(http, port, 2500.5, 140.0, 2500.5, 15.0, 16.0, false);
            waitForPendingZero(http, port, frontierSettleMs);
            VisualOracleProbes.waitUntilLodZeroLoaded(
                    http, port, 640, 560, liveW, liveH, Math.min(8_000L, frontierSettleMs));
            lockPoseAndSteady(http, port, 2500.5, 140.0, 2500.5, 15.0, 16.0, true);
            String frontierAudit = runFrameAudit(http, port, "u1_unloaded_frontier");
            boolean ok = isWatertightAuditClean(frontierAudit, 5_000, false);
            if (!ok) {
                logAuditFailure(http, port, System.err, "unloadedFrontier", frontierAudit, null);
            }
            executedScenes.add("unloadedFrontier");
            sceneEntries.add("\"unloadedFrontier\":" + ok);
            allOk &= ok;
            // Restore player spawn near origin so level.dat is not stranded at 2500.5 for
            // subsequent e2a-live runs.
            setPoseOnly(http, port, 0.5, 118.0, 0.5, 15.0, 16.0, false);
            CliSupport.awaitPoseDrain(http, port, 5_000L);
        } else {
            skippedScenes.add("unloadedFrontier");
        }

        boolean passed = !executedScenes.isEmpty() && allOk;
        String json =
                String.format(
                        Locale.ROOT,
                        "{\"id\":\"U1_WATERTIGHT_FIVE_SCENE\",\"passed\":%s,\"semanticOraclesRun\":true,"
                                + "\"semanticOraclesPassed\":%s,\"rdChunks\":%d,\"abortedEarly\":%s,"
                                + "\"executedScenes\":%s,\"skippedScenes\":%s,"
                                + "\"scenes\":{%s},"
                                + "\"waterSeam\":%s,\"terrainSeam\":%s}",
                        passed,
                        passed,
                        rdChunks,
                        abortedEarly,
                        CliSupport.quoteStringList(executedScenes),
                        CliSupport.quoteStringList(skippedScenes),
                        String.join(",", sceneEntries),
                        waterSeamJson,
                        biomeSeamJson);
        return new SemanticOutcome(passed, json);
    }

    private static void logAuditFailure(
            HttpClient http,
            int port,
            PrintStream err,
            String scene,
            String audit,
            String probeBody) {
        int terrainPx = VoxelCDebugCli.extractInt(audit, "terrainPixelCount", -1);
        int holes = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", -1);
        int moats = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", -1);
        int insideRdMacro = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", -1);
        int blacks = VoxelCDebugCli.extractInt(audit, "blackSectionCount", -1);
        int missingCols = VoxelCDebugCli.extractInt(audit, "missingColumns", -1);
        int zeroLight = VoxelCDebugCli.extractInt(audit, "zeroLightSurfaceSections", -1);
        int disLod = VoxelCDebugCli.extractInt(audit, "disallowedLodSlotCount", 0);
        int staleL0 = VoxelCDebugCli.extractInt(audit, "outsideRdStaleLod0SlotCount", 0);
        int mixedCols = VoxelCDebugCli.extractInt(audit, "mixedLodColumnCount", 0);
        int ringMis = VoxelCDebugCli.extractInt(audit, "lodRingMismatchSlotCount", 0);
        int rdEvict = VoxelCDebugCli.extractInt(audit, "insideRdEvictedSectionCount", 0);
        err.printf(
                Locale.ROOT,
                "[WATERTIGHT_DETAIL] scene=%s ok=%s terrainPx=%d holePx=%d moatPx=%d rdMacroPx=%d black=%d missCols=%d zeroLight=%d disLod=%d staleL0=%d mixed=%d ringMis=%d rdEvict=%d",
                scene,
                audit != null && audit.contains("\"ok\":true"),
                terrainPx,
                holes,
                moats,
                insideRdMacro,
                blacks,
                missingCols,
                zeroLight,
                disLod,
                staleL0,
                mixedCols,
                ringMis,
                rdEvict);
        if (ringMis > 0 && audit != null) {
            int idx = audit.indexOf("\"lodIntegrity\":");
            if (idx >= 0) {
                err.printf(
                        Locale.ROOT,
                        " lodInt=%s",
                        audit.substring(idx, Math.min(audit.length(), idx + 420)));
            }
        }
        if (probeBody != null) {
            err.printf(
                    Locale.ROOT,
                    " probeOk=%s rotHoles=%d",
                    isProbeOk(probeBody),
                    VoxelCDebugCli.extractInt(probeBody, "rotationalHoleCount", -1));
        }
        if (audit != null && !audit.contains("\"ok\":true")) {
            String snippet = audit.length() > 240 ? audit.substring(0, 240) : audit;
            err.printf(Locale.ROOT, " raw=%s", snippet);
        }
        err.println();
        CliSupport.captureFourLayerForensics(http, port, "u1_" + scene, audit, err);
    }

    /**
     * Freezes world &amp; LOD streaming, flies detached FreeCam close to {@code L0|L1} and {@code
     * L1|L2} ring seams under pairwise {@code RenderDebugFilter} masks, and asserts zero close-up
     * holes.
     */
    static boolean runFrozenPairwiseSeamProbe(
            HttpClient http, int port, double r0Xz, double r1Xz, PrintStream err) {
        boolean allOk = true;
        try {
            double anchorX = 0.5;
            double anchorZ = 0.5;
            double liveR0 = r0Xz;
            double liveR1 = r1Xz;
            try {
                HttpResponse<String> mapRes =
                        VoxelCDebugCli.get(http, port, "/api/inspect/lod-map?radius=2", 10);
                if (mapRes.statusCode() == 200) {
                    Map<String, Object> parsed = CliSupport.parseJsonObject(mapRes.body());
                    anchorX = CliSupport.jsonDouble(parsed, "ringCenterX", anchorX);
                    anchorZ = CliSupport.jsonDouble(parsed, "ringCenterZ", anchorZ);
                    List<Object> radii = CliSupport.jsonList(parsed, "ringRadii");
                    if (radii.size() >= 2) {
                        if (radii.get(0) instanceof Number n && n.doubleValue() >= 32.0) {
                            liveR0 = n.doubleValue();
                        }
                        if (radii.get(1) instanceof Number n && n.doubleValue() > liveR0 + 16.0) {
                            liveR1 = n.doubleValue();
                        }
                    }
                }
            } catch (Exception _) {
                // Fall back to explicit caller radii when lod-map is absent or minimal in tests
            }

            VoxelCDebugCli.post(
                    http,
                    port,
                    "/api/control/freeze",
                    "{\"frozen\":true,\"withFreecam\":true}",
                    15);
            double yawDeg = 145.0;
            double yawRad = Math.toRadians(yawDeg);
            double dirX = -Math.sin(yawRad);
            double dirZ = Math.cos(yawRad);
            String[][] seamChecks = {
                {"L0|L1", Double.toString(Math.max(48.0, liveR0 - 28.0)), "u1_seam_closeup_l0_l1"},
                {"L1|L2", Double.toString(Math.max(96.0, liveR1 - 28.0)), "u1_seam_closeup_l1_l2"},
            };
            for (String[] sc : seamChecks) {
                String preset = sc[0];
                double dist = Double.parseDouble(sc[1]);
                double fx = anchorX + dirX * dist;
                double fz = anchorZ + dirZ * dist;
                String label = sc[2];
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/control/render-filter",
                        "{\"preset\":" + VoxelCDebugCli.quote(preset) + "}",
                        15);
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/control/freecam",
                        String.format(
                                Locale.ROOT,
                                "{\"enabled\":true,\"x\":%.2f,\"y\":110.0,\"z\":%.2f,\"yaw\":%.1f,\"pitch\":56.0}",
                                fx,
                                fz,
                                yawDeg),
                        15);
                String audit = runFrameAudit(http, port, label);
                String centerXray =
                        VoxelCDebugCli.post(
                                        http, port, "/api/inspect/pixel", "{\"center\":true}", 20)
                                .body();
                Map<String, Object> auditObj = CliSupport.parseJsonObject(audit);
                int holes = CliSupport.jsonInt(auditObj, "interiorSkyHolePixelCount", 1);
                int moats = CliSupport.jsonInt(auditObj, "seamMoatSkyPixelCount", 1);
                Map<String, Object> centerObj = CliSupport.parseJsonObject(centerXray);
                Map<String, Object> gpuObj = CliSupport.jsonObj(centerObj, "gpu");
                boolean centerSky =
                        gpuObj.isEmpty()
                                ? Boolean.TRUE.equals(centerObj.get("isSky"))
                                : Boolean.TRUE.equals(gpuObj.get("isSky"));
                boolean ok =
                        Boolean.TRUE.equals(auditObj.get("ok"))
                                && holes == 0
                                && moats == 0
                                && !centerSky;
                if (!ok) {
                    allOk = false;
                    err.printf(
                            Locale.ROOT,
                            "[PAIRWISE_SEAM_FAIL] preset=%s dist=%.1f fx=%.1f fz=%.1f holes=%d moats=%d centerSky=%s%n",
                            preset,
                            dist,
                            fx,
                            fz,
                            holes,
                            moats,
                            centerSky);
                    CliSupport.captureFourLayerForensics(http, port, label, audit, err);
                }
            }
        } catch (Exception ex) {
            err.println("[PAIRWISE_SEAM_ERROR] " + ex.getMessage());
            allOk = false;
        } finally {
            try {
                VoxelCDebugCli.post(
                        http, port, "/api/control/render-filter", "{\"reset\":true}", 15);
            } catch (Exception _) {
                // Best-effort reset on cleanup
            }
            try {
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/control/freeze",
                        "{\"frozen\":false,\"withFreecam\":true}",
                        15);
            } catch (Exception _) {
                // Best-effort unfreeze on cleanup
            }
        }
        return allOk;
    }

    public static boolean isWatertightAuditClean(
            String audit, int minTerrainPx, boolean checkBlackSections) {
        if (audit == null || !audit.contains("\"ok\":true")) {
            return false;
        }
        int terrainPx = VoxelCDebugCli.extractInt(audit, "terrainPixelCount", 0);
        int holes = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", 1);
        int moats = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", 1);
        int insideRdMacro = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 1);
        int blacks =
                checkBlackSections ? VoxelCDebugCli.extractInt(audit, "blackSectionCount", 1) : 0;
        int disLod = VoxelCDebugCli.extractInt(audit, "disallowedLodSlotCount", 0);
        int staleL0 = VoxelCDebugCli.extractInt(audit, "outsideRdStaleLod0SlotCount", 0);
        int mixedCols = VoxelCDebugCli.extractInt(audit, "mixedLodColumnCount", 0);
        int ringMis = VoxelCDebugCli.extractInt(audit, "lodRingMismatchSlotCount", 0);
        int rdEvict = VoxelCDebugCli.extractInt(audit, "insideRdEvictedSectionCount", 0);
        return terrainPx > minTerrainPx
                && holes == 0
                && moats == 0
                && insideRdMacro == 0
                && blacks == 0
                && disLod == 0
                && staleL0 == 0
                && mixedCols == 0
                && ringMis == 0
                && rdEvict == 0;
    }

    /**
     * Runs the 6 live {@code FR-6} ({@code P3.3}) player-scenario continuity &amp; visual oracles.
     */
    static int handleP33Probe(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String which =
                VoxelCDebugCli.parseStrOpt(args, "--oracles", "RD,MOAT,MONO,WATERTIGHT,BIOME,LIGHT")
                        .toUpperCase(Locale.ROOT);
        String initStatus = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int liveW = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportWidth", 1280));
        int liveH = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportHeight", 720));
        int rdChunks = Math.max(4, VoxelCDebugCli.extractInt(initStatus, "renderDistance", 12));
        double r0Xz = rdChunks * 16.0 + 16.0;
        int activeMaxLod = VoxelCDebugCli.extractInt(initStatus, "policyMaxActiveLod", 1);
        int prevClipmapMaxLod = activeMaxLod;
        int prevMaxFrustum = 128;
        try {
            String cfgBody = VoxelCDebugCli.get(http, port, "/api/config", 10).body();
            prevClipmapMaxLod =
                    Math.max(0, VoxelCDebugCli.extractInt(cfgBody, "clipmapMaxLod", activeMaxLod));
            prevMaxFrustum =
                    Math.max(2, VoxelCDebugCli.extractInt(cfgBody, "maxFrustumDistance", 128));
        } catch (Exception _) {
            // Keep policy defaults
        }

        boolean okAll = true;
        List<String> parts = new ArrayList<>();
        try {
            VoxelCDebugCli.post(
                    http,
                    port,
                    "/api/config",
                    "{\"clipmapMaxLod\":"
                            + activeMaxLod
                            + ",\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"maxFrustumDistance\":64}",
                    15);
            if (!"RD".equals(which)) {
                VisualOracleProbes.warmHorizonCorridor(http, port, rdChunks, liveW, liveH);
            }
            if (which.contains("RD")) {
                SemanticOutcome o =
                        VisualOracleProbes.runP33VanillaRdBoundary(http, port, liveW, liveH);
                okAll &= o.passed();
                parts.add("\"RD\":" + o.json());
            }
            if (which.contains("MOAT")) {
                SemanticOutcome o = VisualOracleProbes.runP33ZeroMoatHandoff(http, port);
                okAll &= o.passed();
                parts.add("\"MOAT\":" + o.json());
            }
            if (which.contains("MONO")) {
                SemanticOutcome o =
                        VisualOracleProbes.runP33CrossLodMonotonicity(http, port, liveW, liveH);
                okAll &= o.passed();
                parts.add("\"MONO\":" + o.json());
            }
            if (which.contains("WATERTIGHT")) {
                SemanticOutcome o = VisualOracleProbes.runP33WatertightTerrain(http, port, r0Xz);
                okAll &= o.passed();
                parts.add("\"WATERTIGHT\":" + o.json());
            }
            if (which.contains("BIOME")) {
                SemanticOutcome o =
                        VisualOracleProbes.runP33BiomeFidelity(http, port, liveW, liveH, r0Xz);
                okAll &= o.passed();
                parts.add("\"BIOME\":" + o.json());
            }
            if (which.contains("LIGHT")) {
                SemanticOutcome o =
                        VisualOracleProbes.runP33MacroLightContrast(http, port, liveW, liveH);
                okAll &= o.passed();
                parts.add("\"LIGHT\":" + o.json());
            }
        } finally {
            try {
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/config",
                        "{\"clipmapMaxLod\":"
                                + prevClipmapMaxLod
                                + ",\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"maxFrustumDistance\":"
                                + prevMaxFrustum
                                + "}",
                        15);
            } catch (Exception _) {
                // Best effort restoration
            }
        }
        String resp =
                "{\"ok\":"
                        + okAll
                        + ",\"passed\":"
                        + okAll
                        + ",\"rdChunks\":"
                        + rdChunks
                        + (parts.isEmpty() ? "" : "," + String.join(",", parts))
                        + "}";
        out.println(resp);
        if (!okAll) {
            err.println("[P33_PROBE_FAILED] One or more P3.3 player-scenario oracles failed");
            return 1;
        }
        return 0;
    }

    static void waitForPendingZero(HttpClient http, int port, long timeoutMs) throws Exception {
        long start = System.currentTimeMillis();
        long effectiveTimeoutMs = timeoutMs;
        boolean scaledBudget = false;
        boolean sawPending = false;
        while (System.currentTimeMillis() - start < effectiveTimeoutMs) {
            String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 10).body();
            if (!scaledBudget) {
                scaledBudget = true;
                int rd = VoxelCDebugCli.extractInt(st, "renderDistance", 8);
                long minRdBudget = rd >= 24 ? 90_000L : (rd >= 12 ? 35_000L : timeoutMs);
                effectiveTimeoutMs = Math.max(timeoutMs, minRdBudget);
            }
            if (!st.contains("\"arenaPaused\":true")
                    && !st.contains("\"horizonNearPending\":true")
                    && VoxelCDebugCli.extractInt(st, "terrainPendingCount", 1) == 0
                    && VoxelCDebugCli.extractInt(st, "terrainPendingUploadCount", 0) == 0
                    && VoxelCDebugCli.extractInt(st, "vanillaChunksCompiling", 0) == 0
                    && VoxelCDebugCli.extractInt(st, "vclodCoarsenBlockingPages", 0) == 0) {
                if (sawPending || VoxelCDebugCli.extractInt(st, "steadyFrames", 0) < 3) {
                    VoxelCDebugCli.post(
                            http,
                            port,
                            "/api/automation/await-steady",
                            "{\"minSteadyFrames\":3}",
                            30);
                }
                String after = VoxelCDebugCli.get(http, port, "/api/automation/status", 10).body();
                if (!after.contains("\"arenaPaused\":true")
                        && !after.contains("\"horizonNearPending\":true")
                        && VoxelCDebugCli.extractInt(after, "terrainPendingCount", 1) == 0
                        && VoxelCDebugCli.extractInt(after, "terrainPendingUploadCount", 0) == 0
                        && VoxelCDebugCli.extractInt(after, "vclodCoarsenBlockingPages", 0) == 0) {
                    return;
                }
                sawPending = true;
            } else {
                sawPending = true;
            }
            Thread.sleep(150L);
        }
    }

    static void setPoseOnly(
            HttpClient http,
            int port,
            double x,
            double y,
            double z,
            double yaw,
            double pitch,
            boolean tickFreeze)
            throws Exception {
        String poseReq =
                String.format(
                        Locale.ROOT,
                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"fov\":70,"
                                + "\"timeOfDay\":6000,\"weather\":\"clear\",\"tickFreeze\":%s}",
                        x,
                        y,
                        z,
                        yaw,
                        pitch,
                        tickFreeze);
        VoxelCDebugCli.post(http, port, "/api/automation/pose", poseReq, 30);
    }

    static void lockPoseAndSteady(
            HttpClient http,
            int port,
            double x,
            double y,
            double z,
            double yaw,
            double pitch,
            boolean tickFreeze)
            throws Exception {
        setPoseOnly(http, port, x, y, z, yaw, pitch, tickFreeze);
        VoxelCDebugCli.post(
                http, port, "/api/automation/await-steady", "{\"minSteadyFrames\":3}", 60);
    }

    static String inspectPixel(HttpClient http, int port, int x720, int y720, int liveW, int liveH)
            throws Exception {
        int sx = Math.clamp((int) Math.round(x720 * (liveW / 1280.0)), 0, liveW - 1);
        int sy = Math.clamp((int) Math.round(y720 * (liveH / 720.0)), 0, liveH - 1);
        return inspectPixelRaw(http, port, sx, sy, liveW, liveH, true);
    }

    static String inspectPixelRaw(
            HttpClient http, int port, int rawX, int rawY, int liveW, int liveH, boolean gpuOnly)
            throws Exception {
        int sx = Math.clamp(rawX, 0, Math.max(0, liveW - 1));
        int sy = Math.clamp(rawY, 0, Math.max(0, liveH - 1));
        String req =
                "{\"x\":"
                        + sx
                        + ",\"y\":"
                        + sy
                        + ",\"viewportWidth\":"
                        + liveW
                        + ",\"viewportHeight\":"
                        + liveH
                        + ",\"gpuOnly\":"
                        + gpuOnly
                        + ",\"exportPatch\":false}";
        return VoxelCDebugCli.post(http, port, "/api/inspect/pixel", req, 45).body();
    }

    /**
     * Single-frame batch GPU X-ray helper accepting {@code 1280x720}-normalized coordinates,
     * scaling to {@code liveW x liveH} and falling back transparently to single-pixel requests.
     */
    static List<String> inspectPixels(
            HttpClient http, int port, List<int[]> coords720, int liveW, int liveH)
            throws Exception {
        if (coords720 == null || coords720.isEmpty()) {
            return List.of();
        }
        List<int[]> scaled = new ArrayList<>(coords720.size());
        for (int[] c : coords720) {
            int sx =
                    Math.clamp(
                            (int) Math.round(c[0] * (liveW / 1280.0)), 0, Math.max(0, liveW - 1));
            int sy =
                    Math.clamp((int) Math.round(c[1] * (liveH / 720.0)), 0, Math.max(0, liveH - 1));
            scaled.add(new int[] {sx, sy});
        }
        return inspectPixelsRaw(http, port, scaled, liveW, liveH);
    }

    /**
     * Single-frame batch GPU X-ray helper accepting native {@code liveW x liveH} viewport
     * coordinates with zero rescaling and transparent legacy single-pixel fallback.
     */
    static List<String> inspectPixelsRaw(
            HttpClient http, int port, List<int[]> rawCoords, int liveW, int liveH)
            throws Exception {
        if (rawCoords == null || rawCoords.isEmpty()) {
            return List.of();
        }
        if (rawCoords.size() == 1) {
            int[] c = rawCoords.getFirst();
            return List.of(inspectPixelRaw(http, port, c[0], c[1], liveW, liveH, true));
        }
        StringBuilder sb = new StringBuilder(rawCoords.size() * 14 + 96);
        sb.append("{\"pixels\":[");
        for (int i = 0; i < rawCoords.size(); i++) {
            int[] c = rawCoords.get(i);
            int sx = Math.clamp(c[0], 0, Math.max(0, liveW - 1));
            int sy = Math.clamp(c[1], 0, Math.max(0, liveH - 1));
            if (i > 0) {
                sb.append(',');
            }
            sb.append('[').append(sx).append(',').append(sy).append(']');
        }
        sb.append("],\"viewportWidth\":")
                .append(liveW)
                .append(",\"viewportHeight\":")
                .append(liveH)
                .append(",\"gpuOnly\":true,\"exportPatch\":false}");
        String resp =
                VoxelCDebugCli.post(http, port, "/api/inspect/pixel", sb.toString(), 60).body();
        List<String> parsed = extractBatchResultObjects(resp);
        if (parsed.size() == rawCoords.size()) {
            return parsed;
        }
        List<String> fallback = new ArrayList<>(rawCoords.size());
        for (int[] c : rawCoords) {
            fallback.add(inspectPixelRaw(http, port, c[0], c[1], liveW, liveH, true));
        }
        return fallback;
    }

    public static List<String> extractBatchResultObjects(String json) {
        if (json == null || !json.contains("\"results\"")) {
            return List.of();
        }
        int keyIdx = json.indexOf("\"results\"");
        int arrStart = json.indexOf('[', keyIdx);
        if (arrStart < 0) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        int depth = 0;
        int objStart = -1;
        boolean inStr = false;
        boolean esc = false;
        for (int i = arrStart + 1; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (ch == '\\' && inStr) {
                esc = true;
                continue;
            }
            if (ch == '"') {
                inStr = !inStr;
                continue;
            }
            if (!inStr) {
                if (ch == '{') {
                    if (depth == 0) {
                        objStart = i;
                    }
                    depth++;
                } else if (ch == '}') {
                    depth--;
                    if (depth == 0 && objStart >= 0) {
                        items.add(json.substring(objStart, i + 1));
                        objStart = -1;
                    }
                } else if (ch == ']' && depth == 0) {
                    break;
                }
            }
        }
        return items;
    }

    public static double deltaE76(float[] a, float[] b) {
        double[] la = srgbToLab(a[0], a[1], a[2]);
        double[] lb = srgbToLab(b[0], b[1], b[2]);
        return Math.sqrt(
                Math.pow(la[0] - lb[0], 2)
                        + Math.pow(la[1] - lb[1], 2)
                        + Math.pow(la[2] - lb[2], 2));
    }

    public static double hsvSaturation(float[] rgb) {
        double r = Math.clamp(rgb[0], 0.0, 1.0);
        double g = Math.clamp(rgb[1], 0.0, 1.0);
        double b = Math.clamp(rgb[2], 0.0, 1.0);
        double mx = Math.max(r, Math.max(g, b));
        double mn = Math.min(r, Math.min(g, b));
        return mx <= 1e-6 ? 0.0 : (mx - mn) / mx;
    }

    public static double relativeLuma(float[] rgb) {
        return 0.2126 * Math.clamp(rgb[0], 0.0, 1.0)
                + 0.7152 * Math.clamp(rgb[1], 0.0, 1.0)
                + 0.0722 * Math.clamp(rgb[2], 0.0, 1.0);
    }

    private static double[] srgbToLab(double r, double g, double b) {
        double rl = r <= 0.04045 ? r / 12.92 : Math.pow((r + 0.055) / 1.055, 2.4);
        double gl = g <= 0.04045 ? g / 12.92 : Math.pow((g + 0.055) / 1.055, 2.4);
        double bl = b <= 0.04045 ? b / 12.92 : Math.pow((b + 0.055) / 1.055, 2.4);
        double fx = labF((0.4124564 * rl + 0.3575761 * gl + 0.1804375 * bl) / 0.95047);
        double fy = labF(0.2126729 * rl + 0.7151522 * gl + 0.0721750 * bl);
        double fz = labF((0.0193339 * rl + 0.1191920 * gl + 0.9503041 * bl) / 1.08883);
        return new double[] {116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz)};
    }

    private static double labF(double t) {
        return t > 0.008856 ? Math.cbrt(t) : (7.787 * t) + (16.0 / 116.0);
    }

    /**
     * Rejects forged/incomplete verdicts lacking exact orchestrator nonce, clean VVL, top-level
     * passed=true, or verified teardown.
     */
    public static boolean validateVerdictJson(String expectedNonce, String json) {
        if (expectedNonce == null || expectedNonce.isBlank() || json == null || json.isBlank()) {
            return false;
        }
        Map<String, Object> root = CliSupport.parseJsonObject(json);
        if (root.isEmpty()) {
            return false;
        }
        String echoed = CliSupport.jsonStr(root, "nonce", "");
        long pid = CliSupport.jsonLong(root, "pid", -1L);
        int vvl = CliSupport.jsonInt(root, "vvlVoxelCErrorCount", -1);
        return expectedNonce.equals(echoed)
                && pid > 0L
                && vvl == 0
                && Boolean.TRUE.equals(root.get("passed"))
                && Boolean.TRUE.equals(root.get("teardownVerified"));
    }

    /**
     * Computes exact Minecraft horizontal forward flight vector {@code [dx, dz]} for {@code yawDeg}
     * and {@code speed}.
     */
    public static double[] computeFlightVector(double yawDeg, double speed) {
        double rad = Math.toRadians(yawDeg);
        return new double[] {-Math.sin(rad) * speed, Math.cos(rad) * speed};
    }

    static int handleE2aRun(
            HttpClient http,
            int port,
            VoxelCDebugCli.InstanceInfo inst,
            Path instanceFile,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err)
            throws Exception {
        String nonce = VoxelCDebugCli.parseStrOpt(args, "--nonce", UUID.randomUUID().toString());
        boolean forceFull = args.contains("--full");
        String requestedProfile =
                forceFull
                        ? E2aScopeClassifier.DOMAIN_FULL
                        : E2aScopeClassifier.normalizeProfile(
                                VoxelCDebugCli.parseStrOpt(args, "--profile", "full"));
        boolean autoEscalate = args.contains("--auto-escalate");
        boolean warmIter = args.contains("--warm-iter");
        boolean reuseRunning = warmIter || args.contains("--reuse-running");
        boolean keepRunning = warmIter || args.contains("--keep-running");
        boolean compareVanilla = args.contains("--compare-vanilla");
        boolean doubleDeterminism = args.contains("--double-run-determinism");
        boolean isScopedProfile =
                !E2aScopeClassifier.DOMAIN_FULL.equals(requestedProfile)
                        && !E2aScopeClassifier.DOMAIN_LOD_STREAMING.equals(requestedProfile);
        boolean skipFlight =
                args.contains("--no-flight")
                        || E2aScopeClassifier.DOMAIN_SHADER_OPTICS.equals(requestedProfile)
                        || E2aScopeClassifier.DOMAIN_STREAM1_ENTITY.equals(requestedProfile);
        boolean runRandomFlight =
                !skipFlight && !E2aScopeClassifier.DOMAIN_SYNC_GRAPH.equals(requestedProfile);
        boolean runSemantic =
                !args.contains("--skip-semantic")
                        && !E2aScopeClassifier.DOMAIN_SYNC_GRAPH.equals(requestedProfile);
        boolean failFast = !args.contains("--no-fail-fast");
        int rdOverride = VoxelCDebugCli.parseIntOpt(args, "--rd", 0);
        String sceneArg = VoxelCDebugCli.parseStrOpt(args, "--scene", "");
        if (sceneArg.isBlank()
                && E2aScopeClassifier.DOMAIN_SHADER_OPTICS.equals(requestedProfile)) {
            sceneArg = "water";
        }
        Set<String> sceneFilter = parseSceneFilter(sceneArg);
        boolean isSceneFiltered =
                !sceneFilter.isEmpty() && sceneFilter.size() < ALL_WATERTIGHT_SCENES.size();
        String seedRaw = VoxelCDebugCli.parseStrOpt(args, "--flight-seed", "");
        long flightSeed =
                seedRaw.isBlank()
                        ? (System.currentTimeMillis() ^ ((long) nonce.hashCode() << 32))
                        : Long.parseLong(seedRaw.trim());
        double randomYawDeg = Math.round(new Random(flightSeed).nextDouble() * 3600.0) / 10.0;
        double[] randomMove = computeFlightVector(randomYawDeg, 0.75);
        String outFileArg = VoxelCDebugCli.parseStrOpt(args, "--out", "");
        Path verdictPath =
                outFileArg.isBlank()
                        ? repoRoot.resolve("build/reports/e2a/e2a_verdict.json")
                        : Path.of(outFileArg).toAbsolutePath().normalize();

        Process launched = null;
        int livePort = port;
        String statusBody = "";
        String probeBody = "";
        String fixedFlightBody = "";
        String randomFlightBody = "";
        String probeHash2 = "";
        String compareBody = "";
        int maxHotVgpr = 0;
        long maxLocalMemBytes = 0L;
        boolean fixedFlightOk = skipFlight;
        boolean randomFlightOk = !runRandomFlight;
        boolean determinismOk = !doubleDeterminism;
        boolean compareOk = !compareVanilla;
        boolean semanticOk = !runSemantic;
        String watertightJson = "{\"skipped\":true}";
        int liveRdChunks = rdOverride > 0 ? rdOverride : 12;
        boolean abortedEarly = false;
        boolean runPassed = false;
        boolean teardownVerified = false;
        String activeProfile = requestedProfile;
        String escalatedFrom = "";
        List<String> executedSuites = new ArrayList<>();
        List<String> skippedSuites = new ArrayList<>();
        try {
            if (!reuseRunning) {
                String task =
                        args.contains("--syncval")
                                ? ":voxelc-adapter:runClientSyncVal"
                                : ":voxelc-adapter:runClientVvl";
                launched =
                        CliSupport.spawnClient(repoRoot, task, nonce, "", rdOverride, null, 0, 2);
                CliSupport.waitForInstanceFile(instanceFile, 120_000L);
            }
            CliSupport.LiveReadyResult ready =
                    CliSupport.waitForLiveReady(http, instanceFile, port, "E2A_RUN", err);
            livePort = ready.livePort();
            if (ready.exitCode() != 0) {
                return ready.exitCode();
            }
            statusBody = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
            String isaBody = VoxelCDebugCli.get(http, livePort, "/api/shader-isa", 20).body();
            maxHotVgpr = E2aLiveEvaluator.extractMaxHotVgpr(isaBody);
            maxLocalMemBytes = CliSupport.maxLocalMem(isaBody);

            setPoseOnly(http, livePort, 0.5, 118.0, 0.5, 35.0, 14.0, false);
            waitForPendingZero(http, livePort, 45_000L);
            lockPoseAndSteady(http, livePort, 0.5, 118.0, 0.5, 35.0, 14.0, true);

            List<String> probeArgs = new ArrayList<>(args);
            if (!probeArgs.contains("--settle") && !probeArgs.contains("--spec")) {
                probeArgs.add("--settle");
                probeArgs.add("steady");
            }
            String probeReq = buildProbeBody(probeArgs);
            probeBody =
                    VoxelCDebugCli.post(http, livePort, "/api/capture/probe", probeReq, 65).body();
            executedSuites.add("temporalProbe");
            boolean probeOk = isProbeOk(probeBody);
            if (failFast && !probeOk) {
                abortedEarly = true;
            }

            if (!skipFlight && !abortedEarly) {
                fixedFlightBody = runFlightLeg(http, livePort, 0.0, 0.0, 0.75, "e2a_fixed_flight");
                executedSuites.add("fixedFlight");
                fixedFlightOk = isProbeOk(fixedFlightBody);
                if (failFast && !fixedFlightOk) {
                    abortedEarly = true;
                } else if (runRandomFlight) {
                    randomFlightBody =
                            runFlightLeg(
                                    http,
                                    livePort,
                                    randomYawDeg,
                                    randomMove[0],
                                    randomMove[1],
                                    "e2a_random_flight");
                    executedSuites.add("randomFlight");
                    randomFlightOk = isProbeOk(randomFlightBody);
                    if (failFast && !randomFlightOk) {
                        abortedEarly = true;
                    }
                } else {
                    skippedSuites.add("randomFlight");
                }
            } else {
                skippedSuites.add("fixedFlight");
                skippedSuites.add("randomFlight");
            }

            if (doubleDeterminism && !abortedEarly) {
                String detReq =
                        "{\"schema\":1,\"frames\":8,\"yawDegPerFrame\":0.0,\"settle\":\"steady\","
                                + "\"oracles\":[\"abaFlicker\",\"flash\"],\"label\":\"e2a_det\"}";
                String r1 =
                        VoxelCDebugCli.post(http, livePort, "/api/capture/probe", detReq, 65)
                                .body();
                String r2 =
                        VoxelCDebugCli.post(http, livePort, "/api/capture/probe", detReq, 65)
                                .body();
                String h1 = CliSupport.extractStr(r1, "statsHash", "");
                probeHash2 = CliSupport.extractStr(r2, "statsHash", "");
                determinismOk = !h1.isEmpty() && h1.equals(probeHash2);
                executedSuites.add("determinism");
                if (failFast && !determinismOk) {
                    abortedEarly = true;
                }
            }
            if (compareVanilla && !abortedEarly) {
                compareBody =
                        VoxelCDebugCli.post(
                                        http,
                                        livePort,
                                        "/api/capture/run",
                                        "{\"mode\":\"compare\",\"oracle\":\"vanilla\",\"label\":\"e2a_vanilla\",\"name\":\"e2a_vanilla\",\"autoXRay\":false}",
                                        65)
                                .body();
                executedSuites.add("compareVanilla");
                compareOk = compareBody != null && !compareBody.contains("\"ok\":false");
                if (failFast && !compareOk) {
                    abortedEarly = true;
                }
            }
            liveRdChunks =
                    Math.max(
                            2,
                            VoxelCDebugCli.extractInt(statusBody, "renderDistance", liveRdChunks));
            int liveW = Math.max(1, VoxelCDebugCli.extractInt(statusBody, "viewportWidth", 1280));
            int liveH = Math.max(1, VoxelCDebugCli.extractInt(statusBody, "viewportHeight", 720));
            if (runSemantic && !abortedEarly) {
                if (E2aScopeClassifier.DOMAIN_STREAM1_ENTITY.equals(requestedProfile)) {
                    double r0Xz = liveRdChunks * 16.0 + 16.0;
                    SemanticOutcome s1 =
                            runStream1EntityScopedSuite(http, livePort, liveW, liveH, r0Xz);
                    executedSuites.add("stream1TestbenchAndSemantic");
                    skippedSuites.add("watertightFiveScene");
                    semanticOk = s1.passed();
                    watertightJson = s1.json();
                } else {
                    SemanticOutcome wt =
                            runWatertightFiveSceneSuite(
                                    http,
                                    livePort,
                                    liveW,
                                    liveH,
                                    liveRdChunks,
                                    sceneFilter,
                                    failFast);
                    executedSuites.add(
                            isSceneFiltered
                                    ? "watertightScoped:" + sceneArg
                                    : "watertightFiveScene");
                    semanticOk = wt.passed();
                    watertightJson = wt.json();
                    if (watertightJson.contains("\"abortedEarly\":true")) {
                        abortedEarly = true;
                    }
                }
            } else {
                skippedSuites.add("watertightFiveScene");
            }
            runPassed =
                    probeOk
                            && fixedFlightOk
                            && randomFlightOk
                            && determinismOk
                            && compareOk
                            && semanticOk
                            && maxLocalMemBytes == 0L
                            && maxHotVgpr <= E2aGateThresholds.MAX_HOT_VGPR
                            && !abortedEarly;

            // In-lane automatic escalation: when a scoped profile fails under --auto-escalate,
            // expand in-place to FULL matrix without rebooting the warm Lane-2 client.
            if (!runPassed && autoEscalate && isScopedProfile) {
                err.println(
                        "[E2A_AUTO_ESCALATE] Scoped profile "
                                + requestedProfile
                                + " failed; escalating in-place to FULL Lane-2 matrix");
                escalatedFrom = requestedProfile;
                activeProfile = E2aScopeClassifier.DOMAIN_FULL;
                if (fixedFlightBody.isEmpty()) {
                    fixedFlightBody =
                            runFlightLeg(http, livePort, 0.0, 0.0, 0.75, "e2a_fixed_flight");
                    executedSuites.add("fixedFlight(escalated)");
                    fixedFlightOk = isProbeOk(fixedFlightBody);
                }
                if (randomFlightBody.isEmpty()) {
                    randomFlightBody =
                            runFlightLeg(
                                    http,
                                    livePort,
                                    randomYawDeg,
                                    randomMove[0],
                                    randomMove[1],
                                    "e2a_random_flight");
                    executedSuites.add("randomFlight(escalated)");
                    randomFlightOk = isProbeOk(randomFlightBody);
                }
                SemanticOutcome fullWt =
                        runWatertightFiveSceneSuite(
                                http, livePort, liveW, liveH, liveRdChunks, Set.of(), false);
                executedSuites.add("watertightFiveScene(escalated)");
                watertightJson = fullWt.json();
                // Preserves failure from the original scoped anomaly (never turns a failing run
                // into a false pass on escalation).
                runPassed = false;
            }
        } finally {
            if (keepRunning) {
                teardownVerified = false;
            } else {
                teardownVerified =
                        CliSupport.shutdownAndDestroy(
                                http, livePort, inst, instanceFile, launched, null, err);
            }
        }

        String clientNonce =
                CliSupport.extractStr(
                        probeBody, "nonce", CliSupport.extractStr(statusBody, "e2aNonce", ""));
        long pid =
                VoxelCDebugCli.extractLong(
                        probeBody, "pid", VoxelCDebugCli.extractLong(statusBody, "pid", -1L));
        long startedAt =
                VoxelCDebugCli.extractLong(
                        probeBody,
                        "startedAtEpochMs",
                        VoxelCDebugCli.extractLong(statusBody, "startedAtEpochMs", 0L));
        long seed =
                VoxelCDebugCli.extractLong(
                        probeBody,
                        "worldSeed",
                        VoxelCDebugCli.extractLong(statusBody, "worldSeed", 0L));
        int vvlCount =
                Math.max(
                        Math.max(
                                VoxelCDebugCli.extractInt(probeBody, "vvlVoxelCErrorCount", 0),
                                VoxelCDebugCli.extractInt(statusBody, "vvlVoxelCErrorCount", 0)),
                        Math.max(
                                VoxelCDebugCli.extractInt(
                                        fixedFlightBody, "vvlVoxelCErrorCount", 0),
                                VoxelCDebugCli.extractInt(
                                        randomFlightBody, "vvlVoxelCErrorCount", 0)));
        int extWarn = VoxelCDebugCli.extractInt(statusBody, "externalHostWarningCount", 0);
        String gitHead = CliSupport.runGit(repoRoot, "rev-parse", "HEAD").trim();
        String dirtyDiffSha = E2aLiveCommand.computeDirtyWorktreeSha(repoRoot);
        String artifactSha =
                CliSupport.sha256Hex(
                        probeBody
                                + "|"
                                + fixedFlightBody
                                + "|"
                                + randomFlightBody
                                + "|"
                                + compareBody);
        boolean fullMatrix =
                !warmIter
                        && !keepRunning
                        && !isScopedProfile
                        && !skipFlight
                        && runSemantic
                        && !isSceneFiltered
                        && !abortedEarly;
        boolean finalPassed =
                runPassed
                        && teardownVerified
                        && vvlCount == 0
                        && nonce.equals(clientNonce)
                        && pid > 0L;
        String escalationJson =
                E2aScopeClassifier.computeEscalationJson(
                        activeProfile,
                        finalPassed,
                        vvlCount,
                        maxHotVgpr,
                        maxLocalMemBytes,
                        !escalatedFrom.isEmpty());

        String verdict =
                "{"
                        + "\"ok\":"
                        + finalPassed
                        + ",\"passed\":"
                        + finalPassed
                        + ",\"profile\":"
                        + VoxelCDebugCli.quote(activeProfile)
                        + ",\"escalatedFrom\":"
                        + VoxelCDebugCli.quote(escalatedFrom)
                        + ",\"executedSuites\":"
                        + CliSupport.quoteStringList(executedSuites)
                        + ",\"skippedSuites\":"
                        + CliSupport.quoteStringList(skippedSuites)
                        + ",\"escalation\":"
                        + escalationJson
                        + ",\"nonce\":"
                        + VoxelCDebugCli.quote(clientNonce)
                        + ",\"pid\":"
                        + pid
                        + ",\"startedAtEpochMs\":"
                        + startedAt
                        + ",\"firstFrameIndex\":"
                        + VoxelCDebugCli.extractLong(probeBody, "firstFrameIndex", -1L)
                        + ",\"lastFrameIndex\":"
                        + VoxelCDebugCli.extractLong(probeBody, "lastFrameIndex", -1L)
                        + ",\"worldSeed\":"
                        + seed
                        + ",\"preset\":"
                        + VoxelCDebugCli.quote(
                                CliSupport.extractStr(statusBody, "autotestPreset", "terrain"))
                        + ",\"syncValEnabled\":"
                        + statusBody.contains("\"syncValEnabled\":true")
                        + ",\"vvlVoxelCErrorCount\":"
                        + vvlCount
                        + ",\"externalHostWarningCount\":"
                        + extWarn
                        + ",\"abaFlickerCount\":"
                        + VoxelCDebugCli.extractInt(probeBody, "abaFlickerCount", 0)
                        + ",\"probeSummary\":"
                        + VoxelCDebugCli.quote(CliSupport.extractStr(probeBody, "summary", ""))
                        + ",\"rotationalHoleCount\":"
                        + VoxelCDebugCli.extractInt(probeBody, "rotationalHoleCount", 0)
                        + ",\"flashCount\":"
                        + VoxelCDebugCli.extractInt(probeBody, "flashCount", 0)
                        + ",\"statsHash\":"
                        + VoxelCDebugCli.quote(CliSupport.extractStr(probeBody, "statsHash", ""))
                        + ",\"flightSeed\":"
                        + flightSeed
                        + ",\"fixedFlightYawDeg\":0.0"
                        + ",\"fixedFlightPassed\":"
                        + fixedFlightOk
                        + ",\"fixedFlightStatsHash\":"
                        + VoxelCDebugCli.quote(
                                CliSupport.extractStr(fixedFlightBody, "statsHash", ""))
                        + ",\"fixedFlightAbaFlicker\":"
                        + VoxelCDebugCli.extractInt(fixedFlightBody, "abaFlickerCount", 0)
                        + ",\"fixedFlightFlash\":"
                        + VoxelCDebugCli.extractInt(fixedFlightBody, "flashCount", 0)
                        + ",\"randomFlightYawDeg\":"
                        + randomYawDeg
                        + ",\"randomFlightMoveVec\":["
                        + String.format(Locale.ROOT, "%.4f,0.0,%.4f", randomMove[0], randomMove[1])
                        + "]"
                        + ",\"randomFlightPassed\":"
                        + randomFlightOk
                        + ",\"randomFlightStatsHash\":"
                        + VoxelCDebugCli.quote(
                                CliSupport.extractStr(randomFlightBody, "statsHash", ""))
                        + ",\"randomFlightAbaFlicker\":"
                        + VoxelCDebugCli.extractInt(randomFlightBody, "abaFlickerCount", 0)
                        + ",\"randomFlightFlash\":"
                        + VoxelCDebugCli.extractInt(randomFlightBody, "flashCount", 0)
                        + ",\"determinismSecondHash\":"
                        + VoxelCDebugCli.quote(probeHash2)
                        + ",\"maxHotVgpr\":"
                        + maxHotVgpr
                        + ",\"localMemBytes\":"
                        + maxLocalMemBytes
                        + ",\"semanticOraclesRun\":"
                        + runSemantic
                        + ",\"semanticOraclesPassed\":"
                        + semanticOk
                        + ",\"fullMatrix\":"
                        + fullMatrix
                        + ",\"rdChunks\":"
                        + liveRdChunks
                        + ",\"sceneFilter\":"
                        + VoxelCDebugCli.quote(sceneArg)
                        + ",\"failFast\":"
                        + failFast
                        + ",\"abortedEarly\":"
                        + abortedEarly
                        + ",\"watertightOracles\":"
                        + watertightJson
                        + ",\"artifactSha256\":"
                        + VoxelCDebugCli.quote(artifactSha)
                        + ",\"gitHead\":"
                        + VoxelCDebugCli.quote(gitHead)
                        + ",\"dirtyDiffSha\":"
                        + VoxelCDebugCli.quote(dirtyDiffSha)
                        + ",\"teardownVerified\":"
                        + teardownVerified
                        + "}";
        if (verdictPath.getParent() != null) {
            Files.createDirectories(verdictPath.getParent());
        }
        Files.writeString(verdictPath, verdict + "\n", StandardCharsets.UTF_8);
        out.println(verdict);
        if (warmIter && runPassed && vvlCount == 0 && pid > 0L) {
            return 0;
        }
        if (!finalPassed || !validateVerdictJson(nonce, verdict)) {
            if (escalationJson.contains("\"required\":true")) {
                err.println("[E2A_ESCALATION] " + escalationJson);
            }
            err.println(
                    "[E2A_VERDICT_INVALID] Verdict failed gate/nonce/VVL/teardown verification (passed="
                            + finalPassed
                            + "): "
                            + verdictPath);
            return 1;
        }
        return 0;
    }

    private static SemanticOutcome runStream1EntityScopedSuite(
            HttpClient http, int port, int liveW, int liveH, double r0Xz) throws Exception {
        boolean allOk = true;
        List<String> entries = new ArrayList<>();
        try {
            HttpResponse<String> buildResp =
                    VoxelCDebugCli.post(
                            http, port, "/api/automation/testbench", "{\"action\":\"build\"}", 45);
            boolean built =
                    buildResp.statusCode() == 200 && !buildResp.body().contains("\"ok\":false");
            entries.add("\"testbenchBuild\":" + built);
            allOk &= built;
            if (built) {
                for (String bm :
                        List.of(
                                "bench_stream1_cutout_lod",
                                "bench_translucent_layers",
                                "bench_stream2_dynamic_hand")) {
                    HttpResponse<String> go =
                            VoxelCDebugCli.post(
                                    http,
                                    port,
                                    "/api/automation/bookmarks",
                                    "{\"action\":\"goto\",\"id\":" + VoxelCDebugCli.quote(bm) + "}",
                                    45);
                    boolean goOk = go.statusCode() == 200 && !go.body().contains("\"ok\":false");
                    String cmp =
                            goOk
                                    ? VoxelCDebugCli.post(
                                                    http,
                                                    port,
                                                    "/api/capture/run",
                                                    "{\"mode\":\"compare\",\"oracle\":\"vanilla\",\"label\":"
                                                            + VoxelCDebugCli.quote("e2a_" + bm)
                                                            + ",\"name\":"
                                                            + VoxelCDebugCli.quote("e2a_" + bm)
                                                            + ",\"autoXRay\":false}",
                                                    65)
                                            .body()
                                    : "";
                    boolean cmpOk = goOk && !cmp.isEmpty() && !cmp.contains("\"ok\":false");
                    entries.add(VoxelCDebugCli.quote(bm) + ":" + cmpOk);
                    allOk &= cmpOk;
                }
            }
        } finally {
            try {
                VoxelCDebugCli.post(http, port, "/api/automation/rollback", "{}", 45);
            } catch (Exception _) {
                // Best-effort rollback cleanup
            }
        }
        SemanticOutcome b2 = VisualOracleProbes.runB2CanopyProbe(http, port, liveW, liveH, r0Xz);
        SemanticOutcome b3 = VisualOracleProbes.runB3StainedGlassProbe(http, port, liveW, liveH);
        entries.add("\"B2\":" + b2.passed());
        entries.add("\"B3\":" + b3.passed());
        allOk &= b2.passed() && b3.passed();
        return new SemanticOutcome(
                allOk,
                "{\"id\":\"STREAM1_ENTITY_SCOPED\",\"passed\":"
                        + allOk
                        + ",\"checks\":{"
                        + String.join(",", entries)
                        + "}}");
    }

    private static boolean isProbeOk(String body) {
        return body != null
                && !body.contains("\"passed\":false")
                && !body.contains("\"ok\":false")
                && VoxelCDebugCli.extractInt(body, "vvlVoxelCErrorCount", 0) == 0;
    }

    private static String runFlightLeg(
            HttpClient http, int port, double yawDeg, double dx, double dz, String label)
            throws Exception {
        String poseReq =
                String.format(
                        Locale.ROOT,
                        "{\"x\":0.5,\"y\":145.0,\"z\":0.5,\"yaw\":%.2f,\"pitch\":18.0,\"fov\":70,\"timeOfDay\":6000,\"weather\":\"clear\",\"tickFreeze\":true}",
                        yawDeg);
        VoxelCDebugCli.post(http, port, "/api/automation/pose", poseReq, 30);
        String probeReq =
                String.format(
                        Locale.ROOT,
                        "{\"schema\":1,\"frames\":24,\"yawDegPerFrame\":0.0,\"pitchDegPerFrame\":0.0,"
                                + "\"moveVecPerFrame\":[%.4f,0.0,%.4f],\"settle\":\"none\","
                                + "\"oracles\":[\"abaFlicker\",\"flash\"],\"label\":%s}",
                        dx,
                        dz,
                        VoxelCDebugCli.quote(label));
        return VoxelCDebugCli.post(http, port, "/api/capture/probe", probeReq, 65).body();
    }

    private static String buildProbeBody(List<String> args) throws IOException {
        String specPath = VoxelCDebugCli.parseStrOpt(args, "--spec", "");
        if (!specPath.isBlank()) {
            return Files.readString(Path.of(specPath), StandardCharsets.UTF_8);
        }
        int frames = VoxelCDebugCli.parseIntOpt(args, "--frames", 32);
        double yaw = parseDoubleOpt(args, "--yaw-rate", 0.0);
        double pitch = parseDoubleOpt(args, "--pitch-rate", 0.0);
        String move = VoxelCDebugCli.parseStrOpt(args, "--move", "0,0,0");
        int trigAt = VoxelCDebugCli.parseIntOpt(args, "--trigger-at", -1);
        String trig = VoxelCDebugCli.parseStrOpt(args, "--trigger", "");
        String trigArg = VoxelCDebugCli.parseStrOpt(args, "--trigger-arg", "");
        String view = VoxelCDebugCli.parseStrOpt(args, "--view", "SHADED");
        String settle = VoxelCDebugCli.parseStrOpt(args, "--settle", "none");
        String oracles =
                VoxelCDebugCli.parseStrOpt(
                        args, "--oracles", "abaFlicker,rotationalHole,flash,steadyRef");
        String label = VoxelCDebugCli.parseStrOpt(args, "--label", "probe");
        String[] mp = move.split(",");
        String moveJson =
                "["
                        + (mp.length > 0 ? mp[0].trim() : "0")
                        + ","
                        + (mp.length > 1 ? mp[1].trim() : "0")
                        + ","
                        + (mp.length > 2 ? mp[2].trim() : "0")
                        + "]";
        List<String> oracleList = new ArrayList<>();
        for (String op : oracles.split(",")) {
            oracleList.add(op.trim());
        }
        return "{\"schema\":1,\"frames\":"
                + frames
                + ",\"yawDegPerFrame\":"
                + yaw
                + ",\"pitchDegPerFrame\":"
                + pitch
                + ",\"moveVecPerFrame\":"
                + moveJson
                + ",\"triggerAtFrame\":"
                + trigAt
                + ",\"triggerAction\":"
                + VoxelCDebugCli.quote(trig)
                + ",\"triggerArg\":"
                + VoxelCDebugCli.quote(trigArg)
                + ",\"viewMode\":"
                + VoxelCDebugCli.quote(view)
                + ",\"settle\":"
                + VoxelCDebugCli.quote(settle)
                + ",\"oracles\":"
                + CliSupport.quoteStringList(oracleList)
                + ",\"label\":"
                + VoxelCDebugCli.quote(label)
                + "}";
    }

    private static List<String> gitChangedPaths(Path repoRoot, String base)
            throws IOException, InterruptedException {
        if (base == null || base.isBlank() || base.trim().startsWith("-")) {
            throw new IllegalArgumentException("Invalid --base ref: '" + base + "'");
        }
        CliSupport.GitResult diff =
                CliSupport.runGitWithExit(repoRoot, "diff", "--name-only", base.trim(), "--");
        if (diff.exitCode() != 0) {
            throw new IllegalArgumentException(
                    "git diff failed (exit " + diff.exitCode() + ") for --base '" + base + "'");
        }
        List<String> list = new ArrayList<>();
        for (String line : diff.stdout().split("\\R")) {
            if (!line.isBlank()) {
                list.add(line.trim());
            }
        }
        CliSupport.GitResult untracked =
                CliSupport.runGitWithExit(repoRoot, "ls-files", "--others", "--exclude-standard");
        if (untracked.exitCode() == 0) {
            for (String line : untracked.stdout().split("\\R")) {
                if (!line.isBlank()) {
                    list.add(line.trim());
                }
            }
        }
        return list;
    }

    private static double parseDoubleOpt(List<String> args, String key, double def) {
        String s = VoxelCDebugCli.parseStrOpt(args, key, "");
        return s.isEmpty() ? def : Double.parseDouble(s);
    }
}
