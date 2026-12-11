import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JDK 25 JEP 458 sibling CLI handler for {@code probe}, {@code e2a-plan}, and {@code e2a-run}
 * (auto-loaded by {@code java tools/VoxelCDebugCli.java ...} without bloating {@code VoxelCDebugCli}).
 */
public final class ProbeCommand {

    private ProbeCommand() {
    }

    /** Executes single-frame VRAM + full-screen {@code VIS_BUFFER} + {@code R0_xz} transition-band audit. */
    static int handleFrameAudit(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String label = VoxelCDebugCli.parseStrOpt(args, "--label", "frame_audit");
        boolean strict = args.contains("--strict");
        boolean xrayFirst = args.contains("--xray-first");
        String body = "{\"label\":\"" + label.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        HttpResponse<String> res = VoxelCDebugCli.post(http, port, "/api/inspect/frame-audit", body, 65);
        String resp = res.body() == null ? "" : res.body();
        out.println(resp);
        boolean ok = res.statusCode() == 200 && !resp.contains("\"ok\":false");
        boolean passed = ok && !resp.contains("\"passed\":false");
        if (xrayFirst && ok && !passed) {
            int sx = extractNestedInt(resp, "sampleX", -1);
            int sy = extractNestedInt(resp, "sampleY", -1);
            if (sx < 0 || sy < 0) {
                sx = extractNestedInt(resp, "centerX", -1);
                sy = extractNestedInt(resp, "centerY", -1);
            }
            if (sx >= 0 && sy >= 0) {
                int w = Math.max(1, VoxelCDebugCli.extractInt(resp, "viewportWidth", 1280));
                int h = Math.max(1, VoxelCDebugCli.extractInt(resp, "viewportHeight", 720));
                out.println("{\"autoXray\":" + inspectPixelFull(http, port, sx, sy, w, h) + "}");
            }
        }
        if (!ok || (strict && !passed)) {
            err.println("[FRAME_AUDIT_FAILED] Full-screen VRAM / transition-band audit detected defects");
            return 1;
        }
        return 0;
    }

    private static String runFrameAudit(HttpClient http, int port, String label) throws Exception {
        String body = "{\"label\":\"" + label.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        return VoxelCDebugCli.post(http, port, "/api/inspect/frame-audit", body, 65).body();
    }

    static int handleProbe(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String body = buildProbeBody(args);
        HttpResponse<String> res = VoxelCDebugCli.post(http, port, "/api/capture/probe", body, 65);
        String resp = res.body() == null ? "" : res.body();
        out.println(resp);
        boolean ok = res.statusCode() == 200
                && !resp.contains("\"ok\":false")
                && !resp.contains("\"passed\":false")
                && VoxelCDebugCli.extractInt(resp, "vvlVoxelCErrorCount", 0) == 0;
        if (!ok) {
            err.println("[PROBE_FAILED] Temporal probe failed or reported VoxelC VVL errors");
            return 1;
        }
        return 0;
    }

    static int handleE2aPlan(Path repoRoot, List<String> args, PrintStream out, PrintStream err) throws Exception {
        String base = VoxelCDebugCli.parseStrOpt(args, "--base", "HEAD~1");
        List<String> paths = gitChangedPaths(repoRoot, base);
        out.println(classifyChangedPaths(paths));
        return 0;
    }

    /** Deterministically classifies changed file paths into mandatory 4-lane E2A verification tiers (non-downgradable). */
    public static String classifyChangedPaths(List<String> rawPaths) {
        boolean tA = false, tB = false, tC = false, tP = false;
        for (String p : rawPaths) {
            if (p == null || p.isBlank()) {
                continue;
            }
            String n = p.replace('\\', '/').trim();
            if (n.contains("/src/test/") || n.endsWith(".md") || n.startsWith("conductor/") || n.startsWith(".agents/")) {
                continue;
            }
            if (n.contains("VulkanSync2") || n.contains("RenderGraph") || n.contains("ResourceState")
                    || n.contains("ViewportResourceSet") || n.contains("VulkanFrameExecutor")
                    || n.contains("RingStagingBelt") || n.contains("DynamicQuadRing")
                    || n.contains("StagingSlab") || n.contains("CaptureCommandSink") || n.contains("visBuffer")) {
                tC = true;
                tB = true;
                tA = true;
            } else if (n.endsWith(".slang") || n.startsWith("voxelc-core/src/main/")
                    || n.startsWith("voxelc-adapter/src/client/") || n.startsWith("voxelc-debug-core/src/main/")
                    || n.startsWith("voxelc-debug-fabric/src/client/") || n.startsWith("tools/")) {
                tB = true;
                tA = true;
            } else if (n.startsWith("voxelc-shader-compiler/src/main/")) {
                tA = true;
            }
            if (n.contains("Streaming") || n.contains("Visibility") || n.contains("Residency")
                    || n.contains("Vclod") || n.contains("Arena") || n.contains("MacroCell")
                    || n.contains("MacroSection") || n.contains("Snapshot") || n.contains("TerrainCoordinator")
                    || n.contains("SubchunkSource") || n.contains("LodParameter")
                    || n.contains("RingStagingBelt") || n.contains("E2aLive")) {
                tP = true;
            }
        }
        List<String> lanes = new ArrayList<>();
        List<String> cmds = new ArrayList<>();
        if (!tA && !tB && !tC && !tP) {
            lanes.add("\"L0\"");
            cmds.add("\".\\\\gradlew fastTest\"");
        } else {
            if (tA) {
                lanes.add("\"T-A\"");
                cmds.add("\".\\\\gradlew gpuSmoke\"");
            }
            if (tB) {
                lanes.add("\"T-B\"");
                cmds.add("\"java tools/VoxelCDebugCli.java e2a-run\"");
            }
            if (tC) {
                lanes.add("\"T-C\"");
                cmds.add("\".\\\\gradlew :voxelc-adapter:runClientSyncVal \\\"-Dvoxelc.automation=true\\\"\"");
            }
            if (tP) {
                lanes.add("\"T-P\"");
                cmds.add("\"java tools/VoxelCDebugCli.java e2a-live --mode warm\"");
            }
        }
        return "{\"changedCount\":" + rawPaths.size()
                + ",\"T-A\":" + tA + ",\"T-B\":" + tB + ",\"T-C\":" + tC + ",\"T-P\":" + tP
                + ",\"lanes\":[" + String.join(",", lanes) + "]"
                + ",\"recommendedCommands\":[" + String.join(",", cmds) + "]}";
    }

    /**
     * Runs live semantic visual &amp; material oracles ({@code B1} ocean cross-ring height/color,
     * {@code B2} canopy leaf saturation / zero water-UV animation / {@code +Y} luma parity, and
     * {@code B3} stained glass {@code 130–150m} color continuity) using existing automation endpoints.
     */
    static int handleSemanticProbe(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err) throws Exception {
        String which = VoxelCDebugCli.parseStrOpt(args, "--oracles", "B1,B2,B3").toUpperCase(Locale.ROOT);
        boolean runB1 = which.contains("B1");
        boolean runB2 = which.contains("B2");
        boolean runB3 = which.contains("B3");
        String b1Json = "{\"id\":\"B1\",\"skipped\":true,\"passed\":true}";
        String b2Json = "{\"id\":\"B2\",\"skipped\":true,\"passed\":true}";
        String b3Json = "{\"id\":\"B3\",\"skipped\":true,\"passed\":true}";
        boolean b1Ok = true, b2Ok = true, b3Ok = true;
        String initStatus = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int liveW = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportWidth", 1280));
        int liveH = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportHeight", 720));
        int rdChunks = Math.max(4, VoxelCDebugCli.extractInt(initStatus, "renderDistance", 12));
        double r0Xz = rdChunks * 16.0 + 16.0;
        int prevMaxFrustum = 128;
        try {
            String cfgBody = VoxelCDebugCli.get(http, port, "/api/config", 10).body();
            prevMaxFrustum = Math.max(2, VoxelCDebugCli.extractInt(cfgBody, "maxFrustumDistance", 128));
        } catch (Exception _) { }
        try {
            if (runB1 || runB2) {
                int activeMaxLod = VoxelCDebugCli.extractInt(initStatus, "policyMaxActiveLod", 1);
                VoxelCDebugCli.post(http, port, "/api/config",
                        "{\"clipmapMaxLod\":" + activeMaxLod + ",\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"maxFrustumDistance\":64}", 15);
                warmHorizonCorridor(http, port, rdChunks, liveW, liveH);
            }
            if (runB1) {
                SemanticOutcome r = runB1OceanProbe(http, port, liveW, liveH);
                b1Ok = r.passed();
                b1Json = r.json();
            }
            if (runB2) {
                SemanticOutcome r = runB2CanopyProbe(http, port, liveW, liveH, r0Xz);
                b2Ok = r.passed();
                b2Json = r.json();
            }
            if (runB3) {
                SemanticOutcome r = runB3StainedGlassProbe(http, port, liveW, liveH);
                b3Ok = r.passed();
                b3Json = r.json();
            }
        } finally {
            safeCommand(http, port, "fill 110 259 -2 146 263 18 air");
            safeCommand(http, port, "fill 0 259 0 11 270 11 air");
            try {
                VoxelCDebugCli.post(http, port, "/api/config",
                        "{\"clipmapMaxLod\":3,\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"microLodScale\":1.0,"
                                + "\"maxFrustumDistance\":" + prevMaxFrustum + "}", 15);
            } catch (Exception _) { }
        }
        boolean passed = b1Ok && b2Ok && b3Ok;
        String resp = "{\"ok\":" + passed + ",\"passed\":" + passed
                + ",\"B1\":" + b1Json + ",\"B2\":" + b2Json + ",\"B3\":" + b3Json + "}";
        out.println(resp);
        if (!passed) {
            err.println("[SEMANTIC_PROBE_FAILED] One or more B1-B3 semantic visual oracles failed");
            return 1;
        }
        return 0;
    }

    private record SemanticOutcome(boolean passed, String json) { }

    /** Canonical scene IDs for {@code runWatertightFiveSceneSuite} and {@code --scene} filtering. */
    private static final List<String> ALL_WATERTIGHT_SCENES = List.of(
            "submergedSeafloor", "cliffRims", "highAltitudeTurn", "lodWaterSeam", "unloadedFrontier");

    /**
     * Parses a comma-separated {@code --scene} filter into canonical scene names (empty set = all 5 scenes).
     * Accepts short letters ({@code a..e}), aliases ({@code seafloor,cliff,turn,water,frontier}), or exact names.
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
            String canonical = switch (tok) {
                case "a", "seafloor", "submerged", "submergedseafloor" -> "submergedSeafloor";
                case "b", "cliff", "cliffs", "rims", "cliffrims" -> "cliffRims";
                case "c", "turn", "highalt", "rotation", "highaltitudeturn" -> "highAltitudeTurn";
                case "d", "water", "seam", "waterseam", "lodwaterseam" -> "lodWaterSeam";
                case "e", "frontier", "unloaded", "horizon", "unloadedfrontier" -> "unloadedFrontier";
                default -> throw new IllegalArgumentException(
                        "Unknown --scene value '" + part.trim()
                                + "' (expected seafloor|cliff|turn|water|frontier or a..e)");
            };
            selected.add(canonical);
        }
        return Set.copyOf(selected);
    }

    /**
     * Runs the 5 mandatory {@code U1-0} Watertight &amp; Seam Oracles:
     * (a) submerged seafloor, (b) cliff rims &amp; black rim walls, (c) high-altitude fast yaw/pitch turn,
     * (d) {@code LOD 0 <-> LOD 1} shallow-sand &amp; deep-ocean water seams, and (e) unloaded horizon frontier.
     */
    static int handleWatertightProbe(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err) throws Exception {
        String initStatus = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int liveW = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportWidth", 1280));
        int liveH = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportHeight", 720));
        int rdChunks = Math.max(2, VoxelCDebugCli.extractInt(initStatus, "renderDistance", 12));
        Set<String> sceneFilter = parseSceneFilter(VoxelCDebugCli.parseStrOpt(args, "--scene", ""));
        boolean failFast = !args.contains("--no-fail-fast");
        SemanticOutcome outcome = runWatertightFiveSceneSuite(
                http, port, liveW, liveH, rdChunks, sceneFilter, failFast);
        out.println(outcome.json());
        if (!outcome.passed()) {
            err.println("[WATERTIGHT_PROBE_FAILED] One or more U1 5-scene watertight/seam oracles failed");
            return 1;
        }
        return 0;
    }

    private static SemanticOutcome runWatertightFiveSceneSuite(
            HttpClient http, int port, int liveW, int liveH, int rdChunks,
            Set<String> sceneFilter, boolean failFast) throws Exception {
        double r0Xz = rdChunks * 16.0 + 16.0;
        boolean runAll = sceneFilter == null || sceneFilter.isEmpty();
        boolean allOk = true;
        boolean abortedEarly = false;
        List<String> executedScenes = new ArrayList<>();
        List<String> skippedScenes = new ArrayList<>();
        List<String> sceneEntries = new ArrayList<>();
        String waterSeamJson = "{\"skipped\":true}";
        String biomeSeamJson = "{\"skipped\":true}";

        // (a) Submerged seafloor (deep ocean floor inspection along yaw=145)
        if (runAll || sceneFilter.contains("submergedSeafloor")) {
            long seafloorSettleMs = rdChunks >= 24 ? 60_000L : 15_000L;
            setPoseOnly(http, port, -95.0, 54.0, -135.0, 145.0, 35.0, false);
            waitForPendingZero(http, port, seafloorSettleMs);
            waitUntilLodZeroLoaded(http, port, 640, 620, liveW, liveH, Math.min(8_000L, seafloorSettleMs));
            lockPoseAndSteady(http, port, -95.0, 54.0, -135.0, 145.0, 35.0, true);
            String seafloorAudit = runFrameAudit(http, port, "u1_seafloor");
            boolean ok = isWatertightAuditClean(seafloorAudit, 5_000, false);
            if (!ok) {
                logAuditFailure(System.err, "submergedSeafloor", seafloorAudit, null);
            }
            executedScenes.add("submergedSeafloor");
            sceneEntries.add("\"submergedSeafloor\":" + ok);
            allOk &= ok;
            if (failFast && !allOk) abortedEarly = true;
        } else {
            skippedScenes.add("submergedSeafloor");
        }

        // (b) Cliff rims & black rim walls
        if (!abortedEarly && (runAll || sceneFilter.contains("cliffRims"))) {
            SemanticOutcome cliffOut = runP33WatertightTerrain(http, port, liveW, liveH, r0Xz);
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

        // (c) High-altitude fast yaw/pitch rotation
        if (!abortedEarly && (runAll || sceneFilter.contains("highAltitudeTurn"))) {
            long altSettleMs = Math.max(12_000L, rdChunks >= 24 ? 90_000L : (rdChunks >= 12 ? 40_000L : 12_000L));
            setPoseOnly(http, port, 0.5, 280.0, 0.5, 0.0, 40.0, true);
            waitForPendingZero(http, port, altSettleMs);
            boolean probeOk = true;
            int rotHoles = 0;
            String turnProbeBody = "";
            if (liveW <= 1280 && liveH <= 720) {
                String turnProbeReq = "{\"schema\":1,\"frames\":16,\"yawDegPerFrame\":8.0,\"pitchDegPerFrame\":-1.0,"
                        + "\"moveVecPerFrame\":[0.0,0.0,0.0],\"settle\":\"steady\","
                        + "\"oracles\":[\"abaFlicker\",\"rotationalHole\",\"flash\"],\"label\":\"u1_high_alt_turn\"}";
                turnProbeBody = VoxelCDebugCli.post(http, port, "/api/capture/probe", turnProbeReq, 65).body();
                probeOk = isProbeOk(turnProbeBody);
                rotHoles = VoxelCDebugCli.extractInt(turnProbeBody, "rotationalHoleCount", 0);
            } else {
                for (double turnYaw : new double[]{90.0, 180.0, 270.0}) {
                    setPoseOnly(http, port, 0.5, 280.0, 0.5, turnYaw, 40.0, true);
                    waitForPendingZero(http, port, altSettleMs);
                    String stepAudit = runFrameAudit(http, port, "u1_high_alt_yaw" + (int) turnYaw);
                    rotHoles += Math.max(0, VoxelCDebugCli.extractInt(stepAudit, "interiorSkyHolePixelCount", 0));
                    if (!isWatertightAuditClean(stepAudit, 5_000, false)) {
                        probeOk = false;
                        logAuditFailure(System.err, "highAltitudeTurn_yaw" + (int) turnYaw, stepAudit, null);
                    }
                }
                lockPoseAndSteady(http, port, 0.5, 280.0, 0.5, 0.0, 40.0, true);
            }
            String turnAudit = runFrameAudit(http, port, "u1_high_alt_turn");
            boolean ok = probeOk && rotHoles == 0
                    && isWatertightAuditClean(turnAudit, 5_000, false);
            if (!ok) {
                logAuditFailure(System.err, "highAltitudeTurn", turnAudit, turnProbeBody);
            }
            executedScenes.add("highAltitudeTurn");
            sceneEntries.add("\"highAltitudeTurn\":" + ok);
            allOk &= ok;
            if (failFast && !allOk) abortedEarly = true;
        } else {
            skippedScenes.add("highAltitudeTurn");
        }

        // (d) LOD 0 <-> LOD 1 shallow-sand & deep-ocean water seams
        if (!abortedEarly && (runAll || sceneFilter.contains("lodWaterSeam"))) {
            warmHorizonCorridor(http, port, rdChunks, liveW, liveH);
            SemanticOutcome waterSeamOut = runB1OceanProbe(http, port, liveW, liveH);
            SemanticOutcome biomeSeamOut = runP33BiomeFidelity(http, port, liveW, liveH, r0Xz);
            String seamAudit = runFrameAudit(http, port, "u1_lod_water_seam");
            boolean ok = waterSeamOut.passed() && biomeSeamOut.passed()
                    && isWatertightAuditClean(seamAudit, 10_000, true);
            if (!ok) {
                logAuditFailure(System.err, "lodWaterSeam", seamAudit, null);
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

        // (e) Unloaded horizon frontier
        if (!abortedEarly && (runAll || sceneFilter.contains("unloadedFrontier"))) {
            long frontierSettleMs = rdChunks >= 24 ? 60_000L : 15_000L;
            setPoseOnly(http, port, 2500.5, 140.0, 2500.5, 15.0, 16.0, false);
            waitForPendingZero(http, port, frontierSettleMs);
            waitUntilLodZeroLoaded(http, port, 640, 560, liveW, liveH, Math.min(8_000L, frontierSettleMs));
            lockPoseAndSteady(http, port, 2500.5, 140.0, 2500.5, 15.0, 16.0, true);
            String frontierAudit = runFrameAudit(http, port, "u1_unloaded_frontier");
            boolean ok = isWatertightAuditClean(frontierAudit, 5_000, false);
            if (!ok) {
                logAuditFailure(System.err, "unloadedFrontier", frontierAudit, null);
            }
            executedScenes.add("unloadedFrontier");
            sceneEntries.add("\"unloadedFrontier\":" + ok);
            allOk &= ok;
        } else {
            skippedScenes.add("unloadedFrontier");
        }

        boolean passed = !executedScenes.isEmpty() && allOk;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"U1_WATERTIGHT_FIVE_SCENE\",\"passed\":%s,\"semanticOraclesRun\":true,"
                        + "\"semanticOraclesPassed\":%s,\"rdChunks\":%d,\"abortedEarly\":%s,"
                        + "\"executedScenes\":%s,\"skippedScenes\":%s,"
                        + "\"scenes\":{%s},"
                        + "\"waterSeam\":%s,\"terrainSeam\":%s}",
                passed, passed, rdChunks, abortedEarly,
                quoteStringList(executedScenes), quoteStringList(skippedScenes),
                String.join(",", sceneEntries),
                waterSeamJson, biomeSeamJson);
        return new SemanticOutcome(passed, json);
    }

    private static String quoteStringList(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(VoxelCDebugCli.quote(items.get(i)));
        }
        sb.append(']');
        return sb.toString();
    }

    private static void logAuditFailure(PrintStream err, String scene, String audit, String probeBody) {
        int terrainPx = VoxelCDebugCli.extractInt(audit, "terrainPixelCount", -1);
        int holes = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", -1);
        int moats = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", -1);
        int insideRdMacro = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", -1);
        int blacks = VoxelCDebugCli.extractInt(audit, "blackSectionCount", -1);
        int missingCols = extractNestedInt(audit, "missingColumns", -1);
        int zeroLight = extractNestedInt(audit, "zeroLightSurfaceSections", -1);
        int disLod = extractNestedInt(audit, "disallowedLodSlotCount", 0);
        int staleL0 = extractNestedInt(audit, "outsideRdStaleLod0SlotCount", 0);
        int mixedCols = extractNestedInt(audit, "mixedLodColumnCount", 0);
        int ringMis = extractNestedInt(audit, "lodRingMismatchSlotCount", 0);
        int rdEvict = extractNestedInt(audit, "insideRdEvictedSectionCount", 0);
        err.printf(Locale.ROOT,
                "[WATERTIGHT_DETAIL] scene=%s ok=%s terrainPx=%d holePx=%d moatPx=%d rdMacroPx=%d black=%d missCols=%d zeroLight=%d disLod=%d staleL0=%d mixed=%d ringMis=%d rdEvict=%d",
                scene, audit != null && audit.contains("\"ok\":true"), terrainPx, holes, moats,
                insideRdMacro, blacks, missingCols, zeroLight, disLod, staleL0, mixedCols, ringMis, rdEvict);
        if (probeBody != null) {
            err.printf(Locale.ROOT, " probeOk=%s rotHoles=%d",
                    isProbeOk(probeBody), VoxelCDebugCli.extractInt(probeBody, "rotationalHoleCount", -1));
        }
        if (audit != null && !audit.contains("\"ok\":true")) {
            String snippet = audit.length() > 240 ? audit.substring(0, 240) : audit;
            err.printf(Locale.ROOT, " raw=%s", snippet);
        }
        err.println();
    }

    private static boolean isWatertightAuditClean(String audit, int minTerrainPx, boolean checkBlackSections) {
        if (audit == null || !audit.contains("\"ok\":true")) {
            return false;
        }
        int terrainPx = VoxelCDebugCli.extractInt(audit, "terrainPixelCount", 0);
        int holes = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", 1);
        int moats = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", 1);
        int insideRdMacro = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 1);
        int blacks = checkBlackSections ? VoxelCDebugCli.extractInt(audit, "blackSectionCount", 1) : 0;
        int disLod = extractNestedInt(audit, "disallowedLodSlotCount", 0);
        int staleL0 = extractNestedInt(audit, "outsideRdStaleLod0SlotCount", 0);
        int mixedCols = extractNestedInt(audit, "mixedLodColumnCount", 0);
        int ringMis = extractNestedInt(audit, "lodRingMismatchSlotCount", 0);
        int rdEvict = extractNestedInt(audit, "insideRdEvictedSectionCount", 0);
        return terrainPx > minTerrainPx && holes == 0 && moats == 0 && insideRdMacro == 0 && blacks == 0
                && disLod == 0 && staleL0 == 0 && mixedCols == 0 && ringMis == 0 && rdEvict == 0;
    }

    /** Runs the 6 live {@code FR-6} ({@code P3.3}) player-scenario continuity & visual oracles. */
    static int handleP33Probe(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err) throws Exception {
        String which = VoxelCDebugCli.parseStrOpt(args, "--oracles", "RD,MOAT,MONO,WATERTIGHT,BIOME,LIGHT")
                .toUpperCase(Locale.ROOT);
        String initStatus = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int liveW = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportWidth", 1280));
        int liveH = Math.max(1, VoxelCDebugCli.extractInt(initStatus, "viewportHeight", 720));
        int rdChunks = Math.max(4, VoxelCDebugCli.extractInt(initStatus, "renderDistance", 12));
        double vanillaRdBlocks = rdChunks * 16.0;
        double r0Xz = vanillaRdBlocks + 16.0;
        int activeMaxLod = VoxelCDebugCli.extractInt(initStatus, "policyMaxActiveLod", 1);
        VoxelCDebugCli.post(http, port, "/api/config",
                "{\"clipmapMaxLod\":" + activeMaxLod + ",\"clipmapLodScale\":1.0,\"qualityErrorPx\":1.5,\"maxFrustumDistance\":64}", 15);
        if (!"RD".equals(which)) {
            warmHorizonCorridor(http, port, rdChunks, liveW, liveH);
        }

        boolean okAll = true;
        List<String> parts = new ArrayList<>();
        if (which.contains("RD")) {
            SemanticOutcome o = runP33VanillaRdBoundary(http, port, liveW, liveH, vanillaRdBlocks);
            okAll &= o.passed();
            parts.add("\"RD\":" + o.json());
        }
        if (which.contains("MOAT")) {
            SemanticOutcome o = runP33ZeroMoatHandoff(http, port, liveW, liveH);
            okAll &= o.passed();
            parts.add("\"MOAT\":" + o.json());
        }
        if (which.contains("MONO")) {
            SemanticOutcome o = runP33CrossLodMonotonicity(http, port, liveW, liveH, r0Xz);
            okAll &= o.passed();
            parts.add("\"MONO\":" + o.json());
        }
        if (which.contains("WATERTIGHT")) {
            SemanticOutcome o = runP33WatertightTerrain(http, port, liveW, liveH, r0Xz);
            okAll &= o.passed();
            parts.add("\"WATERTIGHT\":" + o.json());
        }
        if (which.contains("BIOME")) {
            SemanticOutcome o = runP33BiomeFidelity(http, port, liveW, liveH, r0Xz);
            okAll &= o.passed();
            parts.add("\"BIOME\":" + o.json());
        }
        if (which.contains("LIGHT")) {
            SemanticOutcome o = runP33MacroLightContrast(http, port, liveW, liveH, r0Xz);
            okAll &= o.passed();
            parts.add("\"LIGHT\":" + o.json());
        }
        String resp = "{\"ok\":" + okAll + ",\"passed\":" + okAll + ",\"rdChunks\":" + rdChunks
                + (parts.isEmpty() ? "" : "," + String.join(",", parts)) + "}";
        out.println(resp);
        if (!okAll) {
            err.println("[P33_PROBE_FAILED] One or more P3.3 player-scenario oracles failed");
            return 1;
        }
        return 0;
    }

    private static SemanticOutcome runP33VanillaRdBoundary(
            HttpClient http, int port, int liveW, int liveH, double vanillaRdBlocks) throws Exception {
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
            setPoseOnly(http, port, 0.5, poses[i][0], 0.5, poses[i][1], poses[i][2], true);
            waitForPendingZero(http, port, 12_000L);
            waitUntilPixelLoaded(http, port, 640, 420, liveW, liveH, 6_000L);
            String audit = runFrameAudit(http, port, "p33_rd_" + i);
            if (!audit.contains("\"ok\":true")) {
                continue;
            }
            viewsChecked++;
            terrainPixels += VoxelCDebugCli.extractInt(audit, "terrainPixelCount", 0);
            int mp = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 0);
            int vc = extractNestedInt(audit, "insideRdVramMacroColumns", 0);
            macroPixels += mp;
            macroVramCols += vc;
            if ((mp > 0 || vc > 0) && samples.length() < 300) {
                if (!samples.isEmpty()) samples.append(';');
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
        return new SemanticOutcome(passed, json);
    }

    private static void warmHorizonCorridor(HttpClient http, int port, int rdChunks, int liveW, int liveH) throws Exception {
        // Skip heavy cross-map chunkgen waypoints whenever .vclod already holds resident LOD>=1 rings along the corridor.
        boolean forestWarm = isCorridorMacroWarm(http, port, liveW, liveH, 130.0, 15.0);
        boolean oceanWarm = isCorridorMacroWarm(http, port, liveW, liveH, 135.0, 145.0);
        if (!forestWarm) {
            warmWaypoint(http, port, -40.0, 132.0, 160.0, 15.0);
            warmWaypoint(http, port, -70.0, 132.0, 310.0, 15.0);
            if (rdChunks >= 12 || liveH > 720) {
                double extDist = Math.max(rdChunks * 16.0 + 180.0, liveH > 720 ? 740.0 : 420.0);
                warmWaypoint(http, port, -extDist * 0.2588, 132.0, extDist * 0.9659, 15.0);
            }
        }
        if (!oceanWarm) {
            warmWaypoint(http, port, -95.0, 132.0, -135.0, 145.0);
            warmWaypoint(http, port, -180.0, 132.0, -250.0, 145.0);
            if (rdChunks >= 12 || liveH > 720) {
                double extDist = Math.max(rdChunks * 16.0 + 180.0, liveH > 720 ? 740.0 : 420.0);
                warmWaypoint(http, port, -extDist * 0.5736, 132.0, -extDist * 0.8192, 145.0);
            }
        }
    }

    private static boolean isCorridorMacroWarm(
            HttpClient http, int port, int liveW, int liveH, double y, double yaw) throws Exception {
        setPoseOnly(http, port, 0.5, y, 0.5, yaw, 8.0, true);
        waitForPendingZero(http, port, 4_000L);
        List<int[]> probePts = List.of(
                new int[]{640, 520}, new int[]{640, 420}, new int[]{640, 390},
                new int[]{640, 375}, new int[]{640, 355}, new int[]{640, 336});
        List<String> xrs = inspectPixels(http, port, probePts, liveW, liveH);
        int lod0Hits = 0;
        int macroHits = 0;
        for (String xr : xrs) {
            if (xr != null && xr.contains("\"isSky\":false")) {
                int lod = extractNestedInt(xr, "clipmapLod", -1);
                if (lod == 0) {
                    lod0Hits++;
                } else if (lod >= 1) {
                    macroHits++;
                }
            }
        }
        return lod0Hits >= 1 && macroHits >= 2;
    }

    private static void warmWaypoint(HttpClient http, int port, double x, double y, double z, double yaw) throws Exception {
        setPoseOnly(http, port, x, y, z, yaw, 35.0, false);
        Thread.sleep(150L);
        waitForPendingZero(http, port, 45_000L);
        waitUntilPixelLoaded(http, port, 640, 520, 1280, 720, 10_000L);
    }

    private static SemanticOutcome runP33ZeroMoatHandoff(
            HttpClient http, int port, int liveW, int liveH) throws Exception {
        setPoseOnly(http, port, 2500.5, 140.0, 2500.5, 15.0, 16.0, false);
        awaitPoseDrain(http, port, 1_500L);
        setPoseOnly(http, port, 0.5, 145.0, 0.5, 15.0, 16.0, false);
        awaitPoseDrain(http, port, 1_500L);
        waitForPendingZero(http, port, 20_000L);
        String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int holeCount = VoxelCDebugCli.extractInt(st, "horizonHoleCount", -1);
        int horizonCols = VoxelCDebugCli.extractInt(st, "horizonColumnCount", 0);
        String audit = runFrameAudit(http, port, "p33_moat");
        int seamMoatPx = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", -1);
        int interiorHolePx = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", -1);
        int bandMissing = extractNestedInt(audit, "missingColumns", -1);
        int bandLod0 = extractNestedInt(audit, "vramLod0Columns", 0);
        int bandMacro = extractNestedInt(audit, "vramMacroColumns", 0);
        int insideRdMacroPx = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 0);
        String holeSample = "";
        if (interiorHolePx > 0 || seamMoatPx > 0) {
            int cx = extractNestedInt(audit, "centerX", -1);
            int cy = extractNestedInt(audit, "centerY", -1);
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
        return new SemanticOutcome(passed, json);
    }

    private static SemanticOutcome runP33CrossLodMonotonicity(
            HttpClient http, int port, int liveW, int liveH, double r0Xz) throws Exception {
        setPoseOnly(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, true);
        waitForPendingZero(http, port, 12_000L);
        int[] ys = {680, 560, 460, 420, 405, 390, 375, 360, 345};
        List<int[]> coords = new ArrayList<>(ys.length);
        for (int py : ys) {
            coords.add(new int[]{640, py});
        }
        List<String> xrs = inspectPixels(http, port, coords, liveW, liveH);
        boolean sawLod0 = false, sawMacro = false;
        int skyDrops = 0;
        StringBuilder lodTrace = new StringBuilder();
        for (String xr : xrs) {
            if (xr.contains("\"isSky\":false")) {
                int lod = extractNestedInt(xr, "clipmapLod", -1);
                lodTrace.append(lod >= 0 ? lod : '?');
                if (lod == 0) sawLod0 = true;
                if (lod >= 1) sawMacro = true;
            } else {
                skyDrops++;
                lodTrace.append('S');
            }
        }
        boolean passed = sawLod0 && sawMacro && skyDrops == 0;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_CROSS_LOD_MONOTONICITY\",\"passed\":%s,\"skyDrops\":%d,\"lods\":\"%s\"}",
                passed, skyDrops, lodTrace.toString());
        return new SemanticOutcome(passed, json);
    }

    private static SemanticOutcome runP33WatertightTerrain(
            HttpClient http, int port, int liveW, int liveH, double r0Xz) throws Exception {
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
            setPoseOnly(http, port, 0.5, 175.0, 0.5, yaw, 22.0, true);
            waitForPendingZero(http, port, settleMs);
            String audit = runFrameAudit(http, port, String.format(Locale.ROOT, "p33_wt_y%.0f", yaw));
            if (!audit.contains("\"ok\":true")) {
                continue;
            }
            viewsChecked++;
            totalTerrainPx += VoxelCDebugCli.extractInt(audit, "terrainPixelCount", 0);
            int bs = VoxelCDebugCli.extractInt(audit, "blackSectionCount", 0);
            int ih = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", 0);
            int sm = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", 0);
            int im = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 0);
            int zl = extractNestedInt(audit, "zeroLightSurfaceSections", 0);
            int mc = extractNestedInt(audit, "missingColumns", 0);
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
        return new SemanticOutcome(passed, json);
    }

    private static SemanticOutcome runP33BiomeFidelity(
            HttpClient http, int port, int liveW, int liveH, double r0Xz) throws Exception {
        setPoseOnly(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, true);
        waitForPendingZero(http, port, 20_000L);
        waitUntilMacroLoaded(http, port, 640, r0Xz > 300.0 ? 330 : 375, liveW, liveH, 12_000L);
        // Compare same-biome sunlit foliage/grass across R0_xz along center ridge (px=580,640)
        // matching underlying biomeTintArgb so distinct MC biomes (e.g. Jungle vs Beach) aren't conflated.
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
        for (String xr : inspectPixels(http, port, gridCoords, liveW, liveH)) {
            if (!xr.contains("\"isSky\":false")) continue;
            int sky = extractNestedInt(xr, "skyLight", 15);
            if (sky < 11) continue;
            int lod = extractNestedInt(xr, "clipmapLod", -1);
            float[] rgb = extractStageColor(xr, "4_after_translucent");
            float[] biomeRgb = extractBiomeRgb(xr);
            if (rgb == null || !(rgb[1] > rgb[0] && rgb[1] >= rgb[2]) || biomeRgb == null) continue;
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
        // Pick closest color match among same-biome sunlit vegetation pixels (prefer sky>=14 before >=11)
        for (int minSkyReq : new int[]{14, 11}) {
            for (int i = lod0Rgbs.size() - 1; i >= 0; i--) {
                if (lod0Skies.get(i) < minSkyReq) continue;
                for (int j = 0; j < macRgbs.size(); j++) {
                    if (macSkies.get(j) < minSkyReq) continue;
                    if (deltaE76(lod0Biomes.get(i), macBiomes.get(j)) <= 18.0) {
                        double de = deltaE76(lod0Rgbs.get(i), macRgbs.get(j));
                        if (de < bestPairDeltaE) {
                            bestLod0 = lod0Rgbs.get(i);
                            bestLod0Biome = lod0Biomes.get(i);
                            bestMacro = macRgbs.get(j);
                            bestPairDeltaE = de;
                        }
                    }
                }
            }
            if (bestMacro != null) break;
        }
        if (bestMacro == null && !lod0Rgbs.isEmpty() && !macRgbs.isEmpty()) {
            bestLod0 = lod0Rgbs.getLast();
            bestMacro = macRgbs.getFirst();
            bestPairDeltaE = deltaE76(bestLod0, bestMacro);
        }
        boolean passed = bestLod0 != null && bestMacro != null && bestPairDeltaE <= 16.0;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_BIOME_COLOR_FIDELITY\",\"passed\":%s,\"deltaE\":%.2f,\"hasLod0\":%s,\"hasMacro\":%s,\"matchedBiome\":%s}",
                passed, bestPairDeltaE, !lod0Rgbs.isEmpty(), !macRgbs.isEmpty(), bestLod0Biome != null);
        return new SemanticOutcome(passed, json);
    }

    private static SemanticOutcome runP33MacroLightContrast(
            HttpClient http, int port, int liveW, int liveH, double r0Xz) throws Exception {
        lockPoseAndSteady(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, true);
        waitForPendingZero(http, port, 12_000L);
        double minLuma = 1.0, maxLuma = 0.0;
        int macroHits = 0;
        List<int[]> contrastCoords = new ArrayList<>(25);
        for (int py = 420; py >= 360; py -= 15) {
            for (int px = 440; px <= 840; px += 100) {
                contrastCoords.add(new int[]{px, py});
            }
        }
        for (String xr : inspectPixels(http, port, contrastCoords, liveW, liveH)) {
            if (!xr.contains("\"isSky\":false")) continue;
            int lod = extractNestedInt(xr, "clipmapLod", 0);
            float[] rgb = extractStageColor(xr, "4_after_translucent");
            if (lod >= 1 && rgb != null) {
                macroHits++;
                double lum = relativeLuma(rgb);
                minLuma = Math.min(minLuma, lum);
                maxLuma = Math.max(maxLuma, lum);
            }
        }
        double contrast = macroHits >= 2 ? (maxLuma - minLuma) : 0.0;
        boolean passed = macroHits >= 2 && contrast >= 0.08;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"P33_MACRO_LIGHT_CONTRAST\",\"passed\":%s,\"macroHits\":%d,\"contrast\":%.3f}",
                passed, macroHits, contrast);
        return new SemanticOutcome(passed, json);
    }

    private static SemanticOutcome runB1OceanProbe(HttpClient http, int port, int liveW, int liveH) throws Exception {
        // Look at shallow 8.0deg pitch from Y=135 over deep open ocean along yaw=145 so probeYs traverse
        // LOD 0 (< R0_xz) and LOD >= 2 ocean (> R0_xz) cleanly without coastal sandbars.
        setPoseOnly(http, port, 0.5, 135.0, 0.5, 145.0, 8.0, true);
        waitForPendingZero(http, port, 15_000L);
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
        for (String xr : inspectPixels(http, port, oceanCoords, liveW, liveH)) {
            if (!xr.contains("\"isSky\":false")) {
                continue;
            }
            int lod = extractNestedInt(xr, "clipmapLod", -1);
            int streamType = extractNestedInt(xr, "streamType", -1);
            int tintType = extractNestedInt(xr, "tintType", -1);
            double gpuY = extractDouble(xr, "worldY", Double.NaN);
            float[] rgb = extractStageColor(xr, "4_after_translucent");
            if (lod < 0 || lod >= sampleLogByLod.length || rgb == null) {
                continue;
            }
            boolean isOceanHit = (lod == 0 && xr.contains("minecraft:water"))
                    || (lod >= 1 && tintType == 4 && Double.isFinite(gpuY) && Math.abs(gpuY - 62.875) <= 0.25);
            if (!isOceanHit) {
                continue;
            }
            if (streamType == 0 && tintType == 4 && Double.isFinite(gpuY)) {
                stream0WaterHits++;
                maxDeltaY = Math.max(maxDeltaY, Math.abs(gpuY - 62.875));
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
                    && deltaE76(prev.biomeRgb(), curr.biomeRgb()) > 8.0;
            double de = deltaE76(prev.rgb(), curr.rgb());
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
        return new SemanticOutcome(passed, json);
    }

    private static SemanticOutcome runB2CanopyProbe(
            HttpClient http, int port, int liveW, int liveH, double r0Xz) throws Exception {
        lockPoseAndSteady(http, port, 0.5, 135.0, 0.5, 145.0, 12.0, true);
        String waterXr = inspectPixel(http, port, 640, 560, liveW, liveH);
        double waterU = extractDouble(waterXr, "texU", Double.NaN);
        double waterV = extractDouble(waterXr, "texV", Double.NaN);

        setPoseOnly(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, true);
        waitForPendingZero(http, port, 15_000L);
        waitUntilMacroLoaded(http, port, 640, r0Xz > 300.0 ? 330 : 375, liveW, liveH, 12_000L);

        int leafX = -1, leafY = -1;
        String leafXr1 = "";
        int[][] candidates = {
                {640, 375}, {540, 405}, {620, 375}, {320, 405}, {320, 375},
                {640, 405}, {700, 400}, {740, 420}, {540, 390}, {640, 390}
        };
        List<int[]> leafCoords = List.of(candidates);
        List<String> leafXrs = inspectPixels(http, port, leafCoords, liveW, liveH);
        for (int i = 0; i < candidates.length && i < leafXrs.size(); i++) {
            int[] c = candidates[i];
            String xr = leafXrs.get(i);
            int lod = extractNestedInt(xr, "clipmapLod", 0);
            int tintType = extractNestedInt(xr, "tintType", -1);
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
            return new SemanticOutcome(false,
                    "{\"id\":\"B2\",\"passed\":false,\"error\":\"No LOD>=1 canopy leaf pixel hit\"}");
        }
        // Unfreeze briefly to catch water_still animated UV jump on waterlogged leaves
        lockPoseAndSteady(http, port, 0.5, 130.0, 0.5, 15.0, 8.0, false);
        Thread.sleep(350L);
        String leafXr2 = inspectPixel(http, port, leafX, leafY, liveW, liveH);
        float[] rgb1 = extractStageColor(leafXr1, "4_after_translucent");
        double u1 = extractDouble(leafXr1, "texU", Double.NaN);
        double v1 = extractDouble(leafXr1, "texV", Double.NaN);
        double u2 = extractDouble(leafXr2, "texU", Double.NaN);
        double v2 = extractDouble(leafXr2, "texV", Double.NaN);
        double sat = rgb1 != null ? hsvSaturation(rgb1) : 0.0;
        boolean greenDom = rgb1 != null && rgb1[1] > rgb1[0] && rgb1[1] > rgb1[2];
        boolean waterUvHit = Double.isFinite(waterU) && Double.isFinite(u1)
                && (Math.abs(u1 - waterU) + Math.abs(v1 - waterV) < 0.008);
        double uvJump = (Double.isFinite(u1) && Double.isFinite(u2)) ? Math.hypot(u2 - u1, v2 - v1) : 1.0;

        // +Y bare grass vs flora-splat grass luma parity at macro LOD (Sky-Deck Y=260, x=[112..127] bare, [128..143] flora).
        // Build at (128, 260, 8) while inside RD so .vclod caches it, then inspect from distX = r0Xz + 80m (> R0_xz).
        lockPoseAndSteady(http, port, 128.0, 265.0, 8.0, 0.0, 30.0, false);
        safeCommand(http, port, "forceload add 112 0 143 15");
        safeCommand(http, port, "fill 112 260 0 143 260 15 minecraft:grass_block");
        safeCommand(http, port, "fill 128 261 0 143 261 15 minecraft:short_grass");
        waitForPendingZero(http, port, 10_000L);
        double deckOffset = r0Xz + 128.0;
        double camX = 128.0;
        double camZ = 8.0 - deckOffset;
        double camY = 260.0 + deckOffset * 0.45;
        double pitchDeg = Math.toDegrees(Math.atan2(deckOffset * 0.45, deckOffset));
        int offsetPx = Math.max(8, (int) Math.round(7.5 * 514.13 / Math.hypot(deckOffset, deckOffset * 0.45)));
        int barePx = 640 + offsetPx;
        int floraPx = 640 - offsetPx;
        setPoseOnly(http, port, camX, camY, camZ, 0.0, pitchDeg, false);
        waitForPendingZero(http, port, 10_000L);
        waitUntilPixelMinY(http, port, barePx, 360, liveW, liveH, 259.0, 10_000L);
        waitUntilMacroLoaded(http, port, barePx, 360, liveW, liveH, 12_000L);
        waitUntilPixelMinY(http, port, floraPx, 360, liveW, liveH, 259.0, 8_000L);
        setPoseOnly(http, port, camX, camY, camZ, 0.0, pitchDeg, true);
        waitForPendingZero(http, port, 10_000L);
        List<String> deckXrs = inspectPixels(
                http, port, List.of(new int[]{barePx, 360}, new int[]{floraPx, 360}), liveW, liveH);
        String bareXr = deckXrs.get(0);
        String floraXr = deckXrs.get(1);
        float[] bareRgb = extractStageColor(bareXr, "4_after_translucent");
        float[] floraRgb = extractStageColor(floraXr, "4_after_translucent");
        double bareY = extractDouble(bareXr, "worldY", Double.NaN);
        double floraY = extractDouble(floraXr, "worldY", Double.NaN);
        int bareLod = extractNestedInt(bareXr, "clipmapLod", -1);
        int floraLod = extractNestedInt(floraXr, "clipmapLod", -1);
        double topLumaDelta = (bareRgb != null && floraRgb != null)
                ? Math.abs(relativeLuma(bareRgb) - relativeLuma(floraRgb)) : 0.0;

        boolean passed = sat >= 0.25 && greenDom && !waterUvHit && uvJump <= 1e-4
                && bareY >= 259.0 && floraY >= 259.0 && bareLod >= 1 && floraLod >= 1 && topLumaDelta <= 0.15;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"B2\",\"passed\":%s,\"canopySat\":%.3f,\"greenDom\":%s,"
                        + "\"waterUvHit\":%s,\"uvJump\":%.5f,\"topLumaDelta\":%.3f,"
                        + "\"bareY\":%.1f,\"floraY\":%.1f,\"bareLod\":%d,\"floraLod\":%d}",
                passed, sat, greenDom, waterUvHit, uvJump, topLumaDelta, bareY, floraY, bareLod, floraLod);
        return new SemanticOutcome(passed, json);
    }

    private static SemanticOutcome runB3StainedGlassProbe(HttpClient http, int port, int liveW, int liveH) throws Exception {
        // Keep clipmapMaxLod=1 so CLIPMAP_DISABLE_VANILLA_FOG suppresses RD=8 vanilla fog past 128m,
        // clipmapLodScale=0.25 so R_0 >> 150m keeps 25..150m in LOD 0, and microLodScale scaled by
        // liveH/720 keeps effEnd = 140.0m across the 130->150m probe boundary at any viewport resolution.
        double microLodScale = 0.45 * (liveH / 720.0);
        VoxelCDebugCli.post(http, port, "/api/config",
                String.format(Locale.ROOT,
                        "{\"clipmapMaxLod\":1,\"clipmapLodScale\":0.25,\"qualityErrorPx\":1.5,\"microLodScale\":%.4f,\"maxFrustumDistance\":16}",
                        microLodScale), 15);
        safeCommand(http, port, "forceload add 0 0 15 15");
        safeCommand(http, port, "fill 2 260 2 9 268 9 minecraft:black_concrete");
        safeCommand(http, port, "fill 1 260 1 1 268 9 minecraft:red_stained_glass");
        safeCommand(http, port, "fill 1 260 1 9 268 1 minecraft:red_stained_glass");

        // 25m reference vs 130m vs 150m along -45 deg diagonal aimed at center of flat glass pane
        // (3.5, 264.5, 1.0) rather than the (1.0, 264.5, 1.0) 1px opaque border corner seam; all <= 7 chunks <= RD=8.
        lockPoseAndSteady(http, port, -14.18, 262.9, -16.68, -45.0, 0.0, true);
        waitForPendingZero(http, port, 10_000L);
        String xr25 = inspectPixel(http, port, 640, 360, liveW, liveH);
        lockPoseAndSteady(http, port, -88.42, 262.9, -90.92, -45.0, 0.0, true);
        String xr130 = inspectPixel(http, port, 640, 360, liveW, liveH);
        lockPoseAndSteady(http, port, -102.57, 262.9, -105.07, -45.0, 0.0, true);
        String xr150 = inspectPixel(http, port, 640, 360, liveW, liveH);

        float[] rgb25 = extractStageColor(xr25, "4_after_translucent");
        float[] rgb130 = extractStageColor(xr130, "4_after_translucent");
        float[] rgb150 = extractStageColor(xr150, "4_after_translucent");
        boolean opaqueGlass130 = extractNestedInt(xr130, "streamType", 0) == 1;
        boolean opaqueGlass150 = extractNestedInt(xr150, "streamType", 0) == 1;
        boolean solidifyPop = !opaqueGlass130 && opaqueGlass150;
        double deltaE130To150 = (rgb130 != null && rgb150 != null) ? deltaE76(rgb130, rgb150) : 999.0;
        double deltaE25To150 = (rgb25 != null && rgb150 != null) ? deltaE76(rgb25, rgb150) : 999.0;
        double maxDeltaE = Math.max(deltaE130To150, deltaE25To150);
        boolean passed = rgb25 != null && rgb130 != null && rgb150 != null
                && maxDeltaE <= 8.0 && !solidifyPop && !opaqueGlass150;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"B3\",\"passed\":%s,\"deltaE130To150\":%.2f,\"deltaE25To150\":%.2f,"
                        + "\"opaqueGlass130\":%s,\"opaqueGlass150\":%s,\"solidifyPop\":%s}",
                passed, deltaE130To150, deltaE25To150, opaqueGlass130, opaqueGlass150, solidifyPop);
        return new SemanticOutcome(passed, json);
    }

    private static void waitUntilLodZeroLoaded(
            HttpClient http, int port, int x, int y, int liveW, int liveH, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String xr = inspectPixel(http, port, x, y, liveW, liveH);
            if (xr != null && xr.contains("\"isSky\":false")
                    && extractNestedInt(xr, "clipmapLod", -1) == 0) {
                return;
            }
            Thread.sleep(250L);
        }
    }

    private static void waitUntilPixelLoaded(
            HttpClient http, int port, int x, int y, int liveW, int liveH, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String xr = inspectPixel(http, port, x, y, liveW, liveH);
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
            String xr = inspectPixel(http, port, x, y, liveW, liveH);
            if (xr != null && xr.contains("\"isSky\":false") && extractNestedInt(xr, "clipmapLod", 0) >= 1) {
                return;
            }
            Thread.sleep(300L);
        }
    }

    private static float[] extractBiomeRgb(String json) {
        String hex = extractStr(json, "biomeTintArgbHex", "");
        if (hex.length() < 10 || !hex.startsWith("0x")) return null;
        try {
            int argb = (int) Long.parseLong(hex.substring(2), 16);
            if ((argb & 0xFFFFFF) == 0) return null;
            return new float[]{((argb >>> 16) & 0xFF) / 255f, ((argb >>> 8) & 0xFF) / 255f, (argb & 0xFF) / 255f};
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static void waitUntilPixelMinY(
            HttpClient http, int port, int x, int y, int liveW, int liveH, double minWorldY, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String xr = inspectPixel(http, port, x, y, liveW, liveH);
            double wy = extractDouble(xr, "worldY", Double.NaN);
            if (xr != null && xr.contains("\"isSky\":false") && Double.isFinite(wy) && wy >= minWorldY) {
                return;
            }
            Thread.sleep(300L);
        }
    }

    static void awaitPoseDrain(HttpClient http, int port, long maxWaitMs) throws Exception {
        long start = System.currentTimeMillis();
        Thread.sleep(Math.min(200L, maxWaitMs));
        while (System.currentTimeMillis() - start < maxWaitMs) {
            String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 10).body();
            if (!st.contains("\"arenaPaused\":true")
                    && VoxelCDebugCli.extractInt(st, "terrainPendingCount", 1) == 0
                    && VoxelCDebugCli.extractInt(st, "terrainPendingUploadCount", 0) == 0
                    && VoxelCDebugCli.extractInt(st, "steadyFrames", 0) >= 2) {
                return;
            }
            Thread.sleep(150L);
        }
    }

    static void waitForPendingZero(HttpClient http, int port, long timeoutMs) throws Exception {
        long start = System.currentTimeMillis();
        long effectiveTimeoutMs = timeoutMs;
        boolean scaledBudget = false;
        while (System.currentTimeMillis() - start < effectiveTimeoutMs) {
            String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 10).body();
            if (!scaledBudget) {
                scaledBudget = true;
                int rd = VoxelCDebugCli.extractInt(st, "renderDistance", 8);
                long minRdBudget = rd >= 24 ? 90_000L : (rd >= 12 ? 35_000L : timeoutMs);
                effectiveTimeoutMs = Math.max(timeoutMs, minRdBudget);
            }
            if (!st.contains("\"arenaPaused\":true")
                    && VoxelCDebugCli.extractInt(st, "terrainPendingCount", 1) == 0
                    && VoxelCDebugCli.extractInt(st, "terrainPendingUploadCount", 0) == 0
                    && VoxelCDebugCli.extractInt(st, "vanillaChunksCompiling", 0) == 0) {
                if (VoxelCDebugCli.extractInt(st, "steadyFrames", 0) < 3) {
                    VoxelCDebugCli.post(http, port, "/api/automation/await-steady", "{\"minSteadyFrames\":3}", 30);
                }
                String after = VoxelCDebugCli.get(http, port, "/api/automation/status", 10).body();
                if (!after.contains("\"arenaPaused\":true")
                        && VoxelCDebugCli.extractInt(after, "terrainPendingCount", 1) == 0
                        && VoxelCDebugCli.extractInt(after, "terrainPendingUploadCount", 0) == 0) {
                    return;
                }
            }
            Thread.sleep(150L);
        }
    }

    private static void setPoseOnly(
            HttpClient http, int port, double x, double y, double z, double yaw, double pitch, boolean tickFreeze)
            throws Exception {
        String poseReq = String.format(Locale.ROOT,
                "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"fov\":70,"
                        + "\"timeOfDay\":6000,\"weather\":\"clear\",\"tickFreeze\":%s}",
                x, y, z, yaw, pitch, tickFreeze);
        VoxelCDebugCli.post(http, port, "/api/automation/pose", poseReq, 30);
    }

    private static void lockPoseAndSteady(
            HttpClient http, int port, double x, double y, double z, double yaw, double pitch, boolean tickFreeze)
            throws Exception {
        setPoseOnly(http, port, x, y, z, yaw, pitch, tickFreeze);
        VoxelCDebugCli.post(http, port, "/api/automation/await-steady", "{\"minSteadyFrames\":3}", 60);
    }

    private static String inspectPixel(HttpClient http, int port, int x720, int y720, int liveW, int liveH) throws Exception {
        return inspectPixelInternal(http, port, x720, y720, liveW, liveH, true);
    }

    private static String inspectPixelFull(HttpClient http, int port, int x720, int y720, int liveW, int liveH) throws Exception {
        return inspectPixelInternal(http, port, x720, y720, liveW, liveH, false);
    }

    private static String inspectPixelInternal(
            HttpClient http, int port, int x720, int y720, int liveW, int liveH, boolean gpuOnly) throws Exception {
        int sx = Math.clamp((int) Math.round(x720 * (liveW / 1280.0)), 0, liveW - 1);
        int sy = Math.clamp((int) Math.round(y720 * (liveH / 720.0)), 0, liveH - 1);
        String req = "{\"x\":" + sx + ",\"y\":" + sy
                + ",\"viewportWidth\":" + liveW + ",\"viewportHeight\":" + liveH
                + ",\"gpuOnly\":" + gpuOnly + ",\"exportPatch\":false}";
        return VoxelCDebugCli.post(http, port, "/api/inspect/pixel", req, 45).body();
    }

    /**
     * Single-frame batch GPU X-ray helper: collapses N pixel checks into one {@code /api/inspect/pixel}
     * batch capture, falling back transparently to single-pixel calls against older clients or simple test mocks.
     */
    static List<String> inspectPixels(
            HttpClient http, int port, List<int[]> coords720, int liveW, int liveH) throws Exception {
        if (coords720 == null || coords720.isEmpty()) {
            return List.of();
        }
        if (coords720.size() == 1) {
            int[] c = coords720.getFirst();
            return List.of(inspectPixel(http, port, c[0], c[1], liveW, liveH));
        }
        StringBuilder sb = new StringBuilder(coords720.size() * 14 + 96);
        sb.append("{\"pixels\":[");
        for (int i = 0; i < coords720.size(); i++) {
            int[] c = coords720.get(i);
            int sx = Math.clamp((int) Math.round(c[0] * (liveW / 1280.0)), 0, liveW - 1);
            int sy = Math.clamp((int) Math.round(c[1] * (liveH / 720.0)), 0, liveH - 1);
            if (i > 0) {
                sb.append(',');
            }
            sb.append('[').append(sx).append(',').append(sy).append(']');
        }
        sb.append("],\"viewportWidth\":").append(liveW)
                .append(",\"viewportHeight\":").append(liveH)
                .append(",\"gpuOnly\":true,\"exportPatch\":false}");
        String resp = VoxelCDebugCli.post(http, port, "/api/inspect/pixel", sb.toString(), 60).body();
        List<String> parsed = extractBatchResultObjects(resp);
        if (parsed.size() == coords720.size()) {
            return parsed;
        }
        List<String> fallback = new ArrayList<>(coords720.size());
        for (int[] c : coords720) {
            fallback.add(inspectPixel(http, port, c[0], c[1], liveW, liveH));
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

    private static void safeCommand(HttpClient http, int port, String command) {
        try {
            VoxelCDebugCli.post(http, port, "/api/automation/command",
                    "{\"command\":" + VoxelCDebugCli.quote(command) + "}", 30);
        } catch (Exception _) { }
    }

    public static double deltaE76(float[] a, float[] b) {
        double[] la = srgbToLab(a[0], a[1], a[2]);
        double[] lb = srgbToLab(b[0], b[1], b[2]);
        return Math.sqrt(Math.pow(la[0] - lb[0], 2) + Math.pow(la[1] - lb[1], 2) + Math.pow(la[2] - lb[2], 2));
    }

    public static double hsvSaturation(float[] rgb) {
        double r = Math.clamp(rgb[0], 0.0, 1.0), g = Math.clamp(rgb[1], 0.0, 1.0), b = Math.clamp(rgb[2], 0.0, 1.0);
        double mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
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
        return new double[]{116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz)};
    }

    private static double labF(double t) {
        return t > 0.008856 ? Math.cbrt(t) : (7.787 * t) + (16.0 / 116.0);
    }

    private static int extractNestedInt(String json, String key, int def) {
        if (json == null) return def;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : def;
    }

    private static double extractDouble(String json, String key, double def) {
        if (json == null) return def;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)").matcher(json);
        return m.find() ? Double.parseDouble(m.group(1)) : def;
    }

    private static float[] extractStageColor(String json, String stageKey) {
        if (json == null) return null;
        Matcher m = Pattern.compile("\"" + stageKey + "\"\\s*:\\s*\\[\\s*([^,\\]]+)\\s*,\\s*([^,\\]]+)\\s*,\\s*([^,\\]]+)").matcher(json);
        if (!m.find()) return null;
        return new float[]{Float.parseFloat(m.group(1).trim()), Float.parseFloat(m.group(2).trim()), Float.parseFloat(m.group(3).trim())};
    }

    /** Rejects forged/incomplete verdicts lacking exact orchestrator nonce, clean VVL, or verified teardown. */
    public static boolean validateVerdictJson(String expectedNonce, String json) {
        if (expectedNonce == null || expectedNonce.isBlank() || json == null || json.isBlank()) {
            return false;
        }
        String echoed = extractStr(json, "nonce", "");
        long pid = VoxelCDebugCli.extractLong(json, "pid", -1L);
        int vvl = VoxelCDebugCli.extractInt(json, "vvlVoxelCErrorCount", -1);
        return expectedNonce.equals(echoed)
                && pid > 0L
                && vvl == 0
                && json.contains("\"passed\":true")
                && json.contains("\"teardownVerified\":true");
    }

    /** Computes exact Minecraft horizontal forward flight vector {@code [dx, dz]} for {@code yawDeg} and {@code speed}. */
    public static double[] computeFlightVector(double yawDeg, double speed) {
        double rad = Math.toRadians(yawDeg);
        return new double[]{-Math.sin(rad) * speed, Math.cos(rad) * speed};
    }

    static int handleE2aRun(
            HttpClient http, int port, VoxelCDebugCli.InstanceInfo inst, Path instanceFile, Path repoRoot,
            List<String> args, PrintStream out, PrintStream err) throws Exception {
        String nonce = VoxelCDebugCli.parseStrOpt(args, "--nonce", UUID.randomUUID().toString());
        boolean warmIter = args.contains("--warm-iter");
        boolean reuseRunning = warmIter || args.contains("--reuse-running");
        boolean keepRunning = warmIter || args.contains("--keep-running");
        boolean compareVanilla = args.contains("--compare-vanilla");
        boolean doubleDeterminism = args.contains("--double-run-determinism");
        boolean skipFlight = args.contains("--no-flight");
        boolean runSemantic = !args.contains("--skip-semantic");
        boolean failFast = !args.contains("--no-fail-fast");
        int rdOverride = VoxelCDebugCli.parseIntOpt(args, "--rd", 0);
        String sceneArg = VoxelCDebugCli.parseStrOpt(args, "--scene", "");
        Set<String> sceneFilter = parseSceneFilter(sceneArg);
        boolean isSceneFiltered = !sceneFilter.isEmpty() && sceneFilter.size() < ALL_WATERTIGHT_SCENES.size();
        String seedRaw = VoxelCDebugCli.parseStrOpt(args, "--flight-seed", "");
        long flightSeed = seedRaw.isBlank()
                ? (System.currentTimeMillis() ^ ((long) nonce.hashCode() << 32))
                : Long.parseLong(seedRaw.trim());
        double randomYawDeg = Math.round(new Random(flightSeed).nextDouble() * 3600.0) / 10.0;
        double[] randomMove = computeFlightVector(randomYawDeg, 0.75);
        String outFileArg = VoxelCDebugCli.parseStrOpt(args, "--out", "");
        Path verdictPath = outFileArg.isBlank()
                ? repoRoot.resolve("build/reports/e2a/e2a_verdict.json")
                : Path.of(outFileArg).toAbsolutePath().normalize();

        Process launched = null;
        String statusBody = "";
        String probeBody = "";
        String fixedFlightBody = "";
        String randomFlightBody = "";
        String probeHash2 = "";
        String compareBody = "";
        int maxHotVgpr = 0;
        long maxLocalMemBytes = 0L;
        boolean fixedFlightOk = skipFlight;
        boolean randomFlightOk = skipFlight;
        boolean determinismOk = !doubleDeterminism;
        boolean compareOk = !compareVanilla;
        boolean semanticOk = !runSemantic;
        String watertightJson = "{\"skipped\":true}";
        int liveRdChunks = rdOverride > 0 ? rdOverride : 12;
        boolean abortedEarly = false;
        boolean runPassed = false;
        boolean teardownVerified = false;
        try {
            if (!reuseRunning) {
                launched = spawnClient(repoRoot, nonce, args.contains("--syncval"), rdOverride);
                waitForInstanceFile(instanceFile, 120_000L);
            }
            VoxelCDebugCli.InstanceInfo liveInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
            int livePort = liveInst != null && liveInst.port() > 0 ? liveInst.port() : port;
            ByteArrayOutputStream sinkOut = new ByteArrayOutputStream();
            int readyCode = VoxelCDebugCli.handleWaitReady(
                    http, instanceFile, livePort, List.of("--timeout", "180"), null, null,
                    new PrintStream(sinkOut, true, StandardCharsets.UTF_8), err);
            if (readyCode != 0) {
                err.println("[E2A_RUN] wait-ready failed with exit " + readyCode);
                return readyCode;
            }
            statusBody = VoxelCDebugCli.get(http, livePort, "/api/automation/status", 15).body();
            String isaBody = VoxelCDebugCli.get(http, livePort, "/api/shader-isa", 20).body();
            maxHotVgpr = E2aLiveEvaluator.extractMaxHotVgpr(isaBody);
            maxLocalMemBytes = maxLocalMem(isaBody);

            // Authoritatively lock pose + freeze ticks before stationary/yaw ABA probe so 20Hz client gravity
            // from a previous mid-air logout never shifts Camera.setup() vertically mid-burst.
            setPoseOnly(http, livePort, 0.5, 118.0, 0.5, 35.0, 14.0, true);
            waitForPendingZero(http, livePort, 45_000L);
            VoxelCDebugCli.post(http, livePort, "/api/automation/await-steady", "{\"minSteadyFrames\":4}", 30);

            List<String> probeArgs = new ArrayList<>(args);
            if (!probeArgs.contains("--settle") && !probeArgs.contains("--spec")) {
                probeArgs.add("--settle");
                probeArgs.add("steady");
            }
            String probeReq = buildProbeBody(probeArgs);
            probeBody = VoxelCDebugCli.post(http, livePort, "/api/capture/probe", probeReq, 65).body();
            boolean probeOk = isProbeOk(probeBody);
            if (failFast && !probeOk) {
                abortedEarly = true;
            }

            if (!skipFlight && !abortedEarly) {
                fixedFlightBody = runFlightLeg(http, livePort, 0.0, 0.0, 0.75, "e2a_fixed_flight");
                fixedFlightOk = isProbeOk(fixedFlightBody);
                if (failFast && !fixedFlightOk) {
                    abortedEarly = true;
                } else {
                    randomFlightBody = runFlightLeg(http, livePort, randomYawDeg, randomMove[0], randomMove[1], "e2a_random_flight");
                    randomFlightOk = isProbeOk(randomFlightBody);
                    if (failFast && !randomFlightOk) {
                        abortedEarly = true;
                    }
                }
            }

            if (doubleDeterminism && !abortedEarly) {
                String detReq = "{\"schema\":1,\"frames\":8,\"yawDegPerFrame\":0.0,\"settle\":\"steady\","
                        + "\"oracles\":[\"abaFlicker\",\"flash\"],\"label\":\"e2a_det\"}";
                String r1 = VoxelCDebugCli.post(http, livePort, "/api/capture/probe", detReq, 65).body();
                String r2 = VoxelCDebugCli.post(http, livePort, "/api/capture/probe", detReq, 65).body();
                String h1 = extractStr(r1, "statsHash", "");
                probeHash2 = extractStr(r2, "statsHash", "");
                determinismOk = !h1.isEmpty() && h1.equals(probeHash2);
                if (failFast && !determinismOk) {
                    abortedEarly = true;
                }
            }
            if (compareVanilla && !abortedEarly) {
                compareBody = VoxelCDebugCli.post(http, livePort, "/api/capture/run",
                        "{\"mode\":\"compare\",\"oracle\":\"vanilla\",\"label\":\"e2a_vanilla\",\"name\":\"e2a_vanilla\",\"autoXRay\":false}",
                        65).body();
                compareOk = compareBody != null && !compareBody.contains("\"ok\":false");
                if (failFast && !compareOk) {
                    abortedEarly = true;
                }
            }
            liveRdChunks = Math.max(2, VoxelCDebugCli.extractInt(statusBody, "renderDistance", liveRdChunks));
            if (runSemantic && !abortedEarly) {
                int liveW = Math.max(1, VoxelCDebugCli.extractInt(statusBody, "viewportWidth", 1280));
                int liveH = Math.max(1, VoxelCDebugCli.extractInt(statusBody, "viewportHeight", 720));
                SemanticOutcome wt = runWatertightFiveSceneSuite(
                        http, livePort, liveW, liveH, liveRdChunks, sceneFilter, failFast);
                semanticOk = wt.passed();
                watertightJson = wt.json();
                if (watertightJson.contains("\"abortedEarly\":true")) {
                    abortedEarly = true;
                }
            }
            runPassed = probeOk && fixedFlightOk && randomFlightOk && determinismOk && compareOk
                    && semanticOk && maxLocalMemBytes == 0L && !abortedEarly;
        } finally {
            VoxelCDebugCli.InstanceInfo tearInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
            if (tearInst == null) {
                tearInst = inst;
            }
            if (keepRunning) {
                teardownVerified = false;
            } else {
                ByteArrayOutputStream sdOut = new ByteArrayOutputStream();
                int sdCode = VoxelCDebugCli.handleShutdown(http, port, tearInst, instanceFile,
                        new PrintStream(sdOut, true, StandardCharsets.UTF_8), err);
                teardownVerified = sdCode == 0 && sdOut.toString(StandardCharsets.UTF_8).contains("\"teardownVerified\":true");
                if (launched != null && launched.isAlive()) {
                    launched.descendants().forEach(ProcessHandle::destroyForcibly);
                    launched.destroyForcibly();
                }
            }
        }

        String clientNonce = extractStr(probeBody, "nonce", extractStr(statusBody, "e2aNonce", ""));
        long pid = VoxelCDebugCli.extractLong(probeBody, "pid", VoxelCDebugCli.extractLong(statusBody, "pid", -1L));
        long startedAt = VoxelCDebugCli.extractLong(probeBody, "startedAtEpochMs",
                VoxelCDebugCli.extractLong(statusBody, "startedAtEpochMs", 0L));
        long seed = VoxelCDebugCli.extractLong(probeBody, "worldSeed",
                VoxelCDebugCli.extractLong(statusBody, "worldSeed", 0L));
        int vvlCount = Math.max(
                Math.max(VoxelCDebugCli.extractInt(probeBody, "vvlVoxelCErrorCount", 0),
                        VoxelCDebugCli.extractInt(statusBody, "vvlVoxelCErrorCount", 0)),
                Math.max(VoxelCDebugCli.extractInt(fixedFlightBody, "vvlVoxelCErrorCount", 0),
                        VoxelCDebugCli.extractInt(randomFlightBody, "vvlVoxelCErrorCount", 0)));
        int extWarn = VoxelCDebugCli.extractInt(statusBody, "externalHostWarningCount", 0);
        String gitHead = runGit(repoRoot, "rev-parse", "HEAD").trim();
        String dirtyDiffSha = E2aLiveCommand.computeDirtyWorktreeSha(repoRoot);
        String artifactSha = sha256Hex(probeBody + "|" + fixedFlightBody + "|" + randomFlightBody + "|" + compareBody);
        boolean fullMatrix = !warmIter && !keepRunning && !skipFlight && runSemantic && !isSceneFiltered && !abortedEarly;
        boolean finalPassed = runPassed && teardownVerified && vvlCount == 0 && nonce.equals(clientNonce) && pid > 0L;

        String verdict = "{"
                + "\"ok\":" + finalPassed
                + ",\"passed\":" + finalPassed
                + ",\"nonce\":" + VoxelCDebugCli.quote(clientNonce)
                + ",\"pid\":" + pid
                + ",\"startedAtEpochMs\":" + startedAt
                + ",\"firstFrameIndex\":" + VoxelCDebugCli.extractLong(probeBody, "firstFrameIndex", -1L)
                + ",\"lastFrameIndex\":" + VoxelCDebugCli.extractLong(probeBody, "lastFrameIndex", -1L)
                + ",\"worldSeed\":" + seed
                + ",\"preset\":" + VoxelCDebugCli.quote(extractStr(statusBody, "autotestPreset", "terrain"))
                + ",\"syncValEnabled\":" + statusBody.contains("\"syncValEnabled\":true")
                + ",\"vvlVoxelCErrorCount\":" + vvlCount
                + ",\"externalHostWarningCount\":" + extWarn
                + ",\"abaFlickerCount\":" + VoxelCDebugCli.extractInt(probeBody, "abaFlickerCount", 0)
                + ",\"probeSummary\":" + VoxelCDebugCli.quote(extractStr(probeBody, "summary", ""))
                + ",\"rotationalHoleCount\":" + VoxelCDebugCli.extractInt(probeBody, "rotationalHoleCount", 0)
                + ",\"flashCount\":" + VoxelCDebugCli.extractInt(probeBody, "flashCount", 0)
                + ",\"statsHash\":" + VoxelCDebugCli.quote(extractStr(probeBody, "statsHash", ""))
                + ",\"flightSeed\":" + flightSeed
                + ",\"fixedFlightYawDeg\":0.0"
                + ",\"fixedFlightPassed\":" + fixedFlightOk
                + ",\"fixedFlightStatsHash\":" + VoxelCDebugCli.quote(extractStr(fixedFlightBody, "statsHash", ""))
                + ",\"fixedFlightAbaFlicker\":" + VoxelCDebugCli.extractInt(fixedFlightBody, "abaFlickerCount", 0)
                + ",\"fixedFlightFlash\":" + VoxelCDebugCli.extractInt(fixedFlightBody, "flashCount", 0)
                + ",\"randomFlightYawDeg\":" + randomYawDeg
                + ",\"randomFlightMoveVec\":[" + String.format(Locale.ROOT, "%.4f,0.0,%.4f", randomMove[0], randomMove[1]) + "]"
                + ",\"randomFlightPassed\":" + randomFlightOk
                + ",\"randomFlightStatsHash\":" + VoxelCDebugCli.quote(extractStr(randomFlightBody, "statsHash", ""))
                + ",\"randomFlightAbaFlicker\":" + VoxelCDebugCli.extractInt(randomFlightBody, "abaFlickerCount", 0)
                + ",\"randomFlightFlash\":" + VoxelCDebugCli.extractInt(randomFlightBody, "flashCount", 0)
                + ",\"determinismSecondHash\":" + VoxelCDebugCli.quote(probeHash2)
                + ",\"maxHotVgpr\":" + maxHotVgpr
                + ",\"localMemBytes\":" + maxLocalMemBytes
                + ",\"semanticOraclesRun\":" + runSemantic
                + ",\"semanticOraclesPassed\":" + semanticOk
                + ",\"fullMatrix\":" + fullMatrix
                + ",\"rdChunks\":" + liveRdChunks
                + ",\"sceneFilter\":" + VoxelCDebugCli.quote(sceneArg)
                + ",\"failFast\":" + failFast
                + ",\"abortedEarly\":" + abortedEarly
                + ",\"watertightOracles\":" + watertightJson
                + ",\"artifactSha256\":" + VoxelCDebugCli.quote(artifactSha)
                + ",\"gitHead\":" + VoxelCDebugCli.quote(gitHead)
                + ",\"dirtyDiffSha\":" + VoxelCDebugCli.quote(dirtyDiffSha)
                + ",\"teardownVerified\":" + teardownVerified
                + "}";
        if (verdictPath.getParent() != null) {
            Files.createDirectories(verdictPath.getParent());
        }
        Files.writeString(verdictPath, verdict + "\n", StandardCharsets.UTF_8);
        out.println(verdict);
        if (warmIter && runPassed && vvlCount == 0 && pid > 0L) {
            return 0;
        }
        if (!validateVerdictJson(nonce, verdict)) {
            err.println("[E2A_VERDICT_INVALID] Verdict failed nonce/VVL/teardown verification: " + verdictPath);
            return 1;
        }
        return 0;
    }

    private static boolean isProbeOk(String body) {
        return body != null && !body.contains("\"passed\":false") && !body.contains("\"ok\":false")
                && VoxelCDebugCli.extractInt(body, "vvlVoxelCErrorCount", 0) == 0;
    }

    private static String runFlightLeg(
            HttpClient http, int port, double yawDeg, double dx, double dz, String label) throws Exception {
        String poseReq = String.format(Locale.ROOT,
                "{\"x\":0.5,\"y\":145.0,\"z\":0.5,\"yaw\":%.2f,\"pitch\":18.0,\"fov\":70,\"timeOfDay\":6000,\"weather\":\"clear\",\"tickFreeze\":true}",
                yawDeg);
        VoxelCDebugCli.post(http, port, "/api/automation/pose", poseReq, 30);
        String probeReq = String.format(Locale.ROOT,
                "{\"schema\":1,\"frames\":24,\"yawDegPerFrame\":0.0,\"pitchDegPerFrame\":0.0,"
                        + "\"moveVecPerFrame\":[%.4f,0.0,%.4f],\"settle\":\"none\","
                        + "\"oracles\":[\"abaFlicker\",\"flash\"],\"label\":%s}",
                dx, dz, VoxelCDebugCli.quote(label));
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
        String oracles = VoxelCDebugCli.parseStrOpt(args, "--oracles", "abaFlicker,rotationalHole,flash,steadyRef");
        String label = VoxelCDebugCli.parseStrOpt(args, "--label", "probe");
        String[] mp = move.split(",");
        String moveJson = "[" + (mp.length > 0 ? mp[0].trim() : "0") + ","
                + (mp.length > 1 ? mp[1].trim() : "0") + "," + (mp.length > 2 ? mp[2].trim() : "0") + "]";
        StringBuilder oArr = new StringBuilder("[");
        String[] op = oracles.split(",");
        for (int i = 0; i < op.length; i++) {
            if (i > 0) {
                oArr.append(',');
            }
            oArr.append(VoxelCDebugCli.quote(op[i].trim()));
        }
        oArr.append(']');
        return "{\"schema\":1,\"frames\":" + frames
                + ",\"yawDegPerFrame\":" + yaw + ",\"pitchDegPerFrame\":" + pitch
                + ",\"moveVecPerFrame\":" + moveJson
                + ",\"triggerAtFrame\":" + trigAt + ",\"triggerAction\":" + VoxelCDebugCli.quote(trig)
                + ",\"triggerArg\":" + VoxelCDebugCli.quote(trigArg)
                + ",\"viewMode\":" + VoxelCDebugCli.quote(view)
                + ",\"settle\":" + VoxelCDebugCli.quote(settle)
                + ",\"oracles\":" + oArr
                + ",\"label\":" + VoxelCDebugCli.quote(label) + "}";
    }

    private static Process spawnClient(Path repoRoot, String nonce, boolean syncVal, int rdOverride) throws IOException {
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String gradle = win ? repoRoot.resolve("gradlew.bat").toString() : "./gradlew";
        String task = syncVal ? ":voxelc-adapter:runClientSyncVal" : ":voxelc-adapter:runClientVvl";
        List<String> cmd = new ArrayList<>(List.of(
                gradle, task,
                "-Dvoxelc.automation=true",
                "-Dvoxelc.e2a.nonce=" + nonce,
                "-Dvoxelc.e2a.parentPid=" + ProcessHandle.current().pid(),
                "--max-workers=2"));
        if (rdOverride > 0) {
            cmd.add("-Dvoxelc.automation.renderDistance=" + rdOverride);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(repoRoot.toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        return pb.start();
    }

    private static void waitForInstanceFile(Path file, long timeoutMs) throws InterruptedException {
        for (long end = System.currentTimeMillis() + timeoutMs; System.currentTimeMillis() < end; ) {
            if (VoxelCDebugCli.readInstanceInfo(file) != null) {
                return;
            }
            Thread.sleep(500L);
        }
    }

    private static List<String> gitChangedPaths(Path repoRoot, String base) throws IOException, InterruptedException {
        String out = runGit(repoRoot, "diff", "--name-only", base);
        List<String> list = new ArrayList<>();
        for (String line : out.split("\\R")) {
            if (!line.isBlank()) {
                list.add(line.trim());
            }
        }
        return list;
    }

    private static String runGit(Path repoRoot, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(repoRoot.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }

    private static double parseDoubleOpt(List<String> args, String key, double def) {
        String s = VoxelCDebugCli.parseStrOpt(args, key, "");
        return s.isEmpty() ? def : Double.parseDouble(s);
    }

    private static String extractStr(String json, String key, String def) {
        if (json == null) {
            return def;
        }
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : def;
    }

    private static int maxIntField(String json, String key) {
        if (json == null) {
            return 0;
        }
        int max = 0;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\\d+)").matcher(json);
        while (m.find()) {
            max = Math.max(max, Integer.parseInt(m.group(1)));
        }
        return max;
    }

    private static long maxLocalMem(String json) {
        if (json == null) {
            return 0L;
        }
        long max = 0L;
        Matcher m = Pattern.compile("\"(?:explicitSpillBytes|localMemoryBytes)\"\\s*:\\s*(\\d+)").matcher(json);
        while (m.find()) {
            max = Math.max(max, Long.parseLong(m.group(1)) & 0xFFFFFFFFL);
        }
        return max;
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
