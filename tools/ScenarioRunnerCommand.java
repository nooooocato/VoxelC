import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dependency-free JDK 25 JSON-driven, on-demand verification scenario runner ({@code
 * run-scenario}).
 *
 * <p>Reuses existing client primitives ({@code /api/automation/bookmarks}, {@code
 * /api/automation/scenario}, {@code /api/automation/pose}, {@code /api/automation/command}, {@code
 * /api/automation/world-action}, {@code /api/config}, {@code /api/capture/probe}, {@code
 * /api/inspect/frame-audit}, {@code /api/inspect/pixel}, {@code /api/capture/run}, {@code
 * /api/capture/repro}) and delegates parsing/polling/spawn utilities to {@link CliSupport}.
 * Enforces strict check whitelists, strict {@code --only} ID validation, missing-field guards on
 * explicit LOD-integrity checks, and flight metric sample floors.
 */
public final class ScenarioRunnerCommand {

    static final Set<String> KNOWN_AUDIT_CHECKS =
            Set.of(
                    "zeroHoles",
                    "zeroInsideRdMacro",
                    "zeroBlackSections",
                    "zeroMissingColumns",
                    "maxActiveLod",
                    "zeroStaleLod0",
                    "zeroMixedLod",
                    "zeroInsideRdEvicted",
                    "zeroArenaPause",
                    "zeroLod0Evict",
                    "zeroUploadFail",
                    "zeroVvl",
                    "zeroLocalMem");

    static final Set<String> KNOWN_FLIGHT_CHECKS =
            Set.of("zeroArenaPause", "zeroLod0Evict", "zeroUploadFail", "zeroVvl");

    private ScenarioRunnerCommand() {}

    /**
     * Offline {@code --list} handler inspecting scenario JSON steps without contacting a live
     * client.
     */
    static int handleListOffline(Path repoRoot, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        Path specPath = resolveScenarioPath(repoRoot, firstPositional(args));
        if (specPath == null) {
            err.println(
                    "Usage: run-scenario <scenario.json | presetName> [--list] [--only id1,id2] [--launch] [--rd N] [--no-fail-fast] [--export-repro-on-fail] [--out FILE]");
            return 2;
        }
        Map<String, Object> spec =
                asObject(
                        CliSupport.MiniJson.parse(
                                Files.readString(specPath, StandardCharsets.UTF_8)));
        String name = str(spec, "name", specPath.getFileName().toString());
        String desc = str(spec, "description", "");
        List<Object> steps = asList(spec.get("steps"));
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"scenario\":")
                .append(VoxelCDebugCli.quote(name))
                .append(",\"path\":")
                .append(VoxelCDebugCli.quote(specPath.toString()))
                .append(",\"description\":")
                .append(VoxelCDebugCli.quote(desc))
                .append(",\"stepCount\":")
                .append(steps.size())
                .append(",\"steps\":[");
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> step = asObject(steps.get(i));
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"id\":")
                    .append(VoxelCDebugCli.quote(str(step, "id", "step_" + (i + 1))))
                    .append(",\"action\":")
                    .append(VoxelCDebugCli.quote(str(step, "action", "")));
            String bm = str(step, "bookmark", "");
            if (!bm.isEmpty()) {
                sb.append(",\"bookmark\":").append(VoxelCDebugCli.quote(bm));
            }
            String preset = str(step, "preset", "");
            if (!preset.isEmpty()) {
                sb.append(",\"preset\":").append(VoxelCDebugCli.quote(preset));
            }
            sb.append('}');
        }
        sb.append("]}");
        out.println(sb);
        return 0;
    }

    static int handleRunScenario(
            HttpClient http,
            int port,
            VoxelCDebugCli.InstanceInfo inst,
            Path instanceFile,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err)
            throws Exception {
        if (args.contains("--list")) {
            return handleListOffline(repoRoot, args, out, err);
        }
        Path specPath = resolveScenarioPath(repoRoot, firstPositional(args));
        if (specPath == null) {
            err.println(
                    "Scenario JSON not found. Pass a file path or preset under tools/scenarios/ (e.g. forest_roundtrip_rd16, u1_watertight, quick_smoke).");
            return 2;
        }

        Map<String, Object> spec =
                asObject(
                        CliSupport.MiniJson.parse(
                                Files.readString(specPath, StandardCharsets.UTF_8)));
        String scenarioName = str(spec, "name", specPath.getFileName().toString());
        Map<String, Object> defaults = asObject(spec.get("defaults"));
        List<Object> rawSteps = asList(spec.get("steps"));
        if (rawSteps.isEmpty()) {
            err.println("Scenario JSON has no 'steps': " + specPath);
            return 2;
        }

        Set<String> onlyFilter = parseCsvFilter(VoxelCDebugCli.parseStrOpt(args, "--only", ""));
        if (!onlyFilter.isEmpty()) {
            Set<String> definedIds = new LinkedHashSet<>();
            for (int i = 0; i < rawSteps.size(); i++) {
                definedIds.add(str(asObject(rawSteps.get(i)), "id", "step_" + (i + 1)));
            }
            List<String> unknownIds = new ArrayList<>();
            for (String reqId : onlyFilter) {
                if (!definedIds.contains(reqId)) {
                    unknownIds.add(reqId);
                }
            }
            if (!unknownIds.isEmpty()) {
                err.println(
                        "[SCENARIO_UNKNOWN_STEP] Unknown --only step ID(s): "
                                + unknownIds
                                + " (defined: "
                                + definedIds
                                + ")");
                return 2;
            }
        }

        boolean launch = args.contains("--launch");
        boolean keepRunning = args.contains("--keep-running");
        boolean cliReportOnly = args.contains("--report-only");
        boolean failFast = !args.contains("--no-fail-fast") && bool(defaults, "failFast", true);
        boolean exportReproOnFail =
                args.contains("--export-repro-on-fail")
                        || bool(defaults, "exportReproOnFail", false);
        String cliSeedRaw = VoxelCDebugCli.parseStrOpt(args, "--seed", "");
        Long cliSeedOverride = cliSeedRaw.isBlank() ? null : Long.parseLong(cliSeedRaw.trim());
        String cliDebugView = VoxelCDebugCli.parseStrOpt(args, "--debug-view-on-fail", "").trim();
        String defaultDebugView =
                cliDebugView.isEmpty() ? str(defaults, "debugViewOnFail", "").trim() : cliDebugView;
        int rd = VoxelCDebugCli.parseIntOpt(args, "--rd", integer(defaults, "rd", 0));
        String size = VoxelCDebugCli.parseStrOpt(args, "--size", str(defaults, "size", "1280x720"));
        boolean useVvl =
                args.contains("--vvl")
                        || (!args.contains("--no-vvl") && bool(defaults, "vvl", true));
        String outArg = VoxelCDebugCli.parseStrOpt(args, "--out", "");

        Process launched = null;
        int livePort = port;
        boolean teardownVerified = !launch;
        List<StepResult> results = new ArrayList<>();
        boolean allPassed = true;
        boolean abortedEarly = false;
        long suiteStartNs = System.nanoTime();

        try {
            if (launch) {
                String nonce = UUID.randomUUID().toString();
                String task =
                        useVvl
                                ? ":voxelc-adapter:runClientVvl"
                                : ":voxelc-adapter:runClientWithAgent";
                launched = CliSupport.spawnClient(repoRoot, task, nonce, size, rd, null, 0, 2);
                CliSupport.waitForInstanceFile(instanceFile, 150_000L);
                VoxelCDebugCli.InstanceInfo liveInst =
                        VoxelCDebugCli.readInstanceInfo(instanceFile);
                livePort = liveInst != null && liveInst.port() > 0 ? liveInst.port() : port;
                ByteArrayOutputStream sinkOut = new ByteArrayOutputStream();
                int readyCode =
                        VoxelCDebugCli.handleWaitReady(
                                http,
                                instanceFile,
                                livePort,
                                List.of("--timeout", "180"),
                                launched,
                                null,
                                new PrintStream(sinkOut, true, StandardCharsets.UTF_8),
                                err);
                if (readyCode != 0) {
                    err.println("[SCENARIO_LAUNCH_FAILED] wait-ready exited with " + readyCode);
                    return readyCode;
                }
            }

            double[] camPos = readCurrentCamera(http, livePort);
            String[] baselineStatus = {safeGetStatus(http, livePort)};
            for (int i = 0; i < rawSteps.size(); i++) {
                Map<String, Object> step = asObject(rawSteps.get(i));
                String stepId = str(step, "id", "step_" + (i + 1));
                if (!onlyFilter.isEmpty() && !onlyFilter.contains(stepId)) {
                    continue;
                }
                long t0 = System.nanoTime();
                StepResult res =
                        executeStep(
                                http,
                                livePort,
                                stepId,
                                step,
                                camPos,
                                baselineStatus,
                                cliSeedOverride,
                                failFast,
                                cliReportOnly,
                                exportReproOnFail,
                                defaultDebugView,
                                err);
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                results.add(res.withDurationMs(elapsedMs));
                if (!res.passed()) {
                    allPassed = false;
                    if (failFast) {
                        abortedEarly = true;
                        break;
                    }
                }
            }
        } finally {
            if (launch && !keepRunning) {
                teardownVerified =
                        CliSupport.shutdownAndDestroy(
                                http,
                                livePort,
                                inst,
                                instanceFile,
                                launched,
                                "SCENARIO_TEARDOWN_WARN",
                                err);
            }
        }

        boolean passed =
                !results.isEmpty() && allPassed && (!launch || keepRunning || teardownVerified);
        long totalMs = (System.nanoTime() - suiteStartNs) / 1_000_000L;
        String reportJson =
                formatReportJson(
                        scenarioName,
                        specPath,
                        passed,
                        launch,
                        teardownVerified,
                        abortedEarly,
                        totalMs,
                        results);
        if (!outArg.isBlank()) {
            Path outPath = Path.of(outArg).toAbsolutePath().normalize();
            if (outPath.getParent() != null) {
                Files.createDirectories(outPath.getParent());
            }
            Files.writeString(outPath, reportJson + "\n", StandardCharsets.UTF_8);
        }
        out.println(reportJson);
        if (!passed) {
            err.println(
                    "[SCENARIO_FAILED] Scenario '"
                            + scenarioName
                            + "' failed ("
                            + results.size()
                            + " step(s) run)");
            return 1;
        }
        return 0;
    }

    private record StepResult(
            String id,
            String action,
            boolean passed,
            long durationMs,
            List<String> failures,
            String summary,
            String reproPath,
            String debugViewPath,
            Long seed) {
        StepResult withDurationMs(long ms) {
            return new StepResult(
                    id, action, passed, ms, failures, summary, reproPath, debugViewPath, seed);
        }
    }

    private static StepResult executeStep(
            HttpClient http,
            int port,
            String stepId,
            Map<String, Object> step,
            double[] camPos,
            String[] baselineStatus,
            Long cliSeedOverride,
            boolean failFast,
            boolean cliReportOnly,
            boolean exportReproOnFail,
            String defaultDebugViewOnFail,
            PrintStream err)
            throws Exception {
        String action = str(step, "action", "").toLowerCase(Locale.ROOT);
        List<String> failures = new ArrayList<>();
        String summary = "";
        String reproPath = "";
        String debugViewPath = "";
        Long stepSeed = null;

        String statusBefore = safeGetStatus(http, port);
        int vvlBefore = VoxelCDebugCli.extractInt(statusBefore, "vvlVoxelCErrorCount", 0);
        long lod0EvictBefore =
                VoxelCDebugCli.extractLong(statusBefore, "lod0PressureEvictionCount", 0L);
        long pausedRejectBefore =
                VoxelCDebugCli.extractLong(statusBefore, "pausedAdmissionRejectCount", 0L);
        long uploadFailBefore = VoxelCDebugCli.extractLong(statusBefore, "uploadFailedCount", 0L);

        switch (action) {
            case "config" -> {
                Map<String, Object> body = asObject(step.get("body"));
                HttpResponse<String> res =
                        VoxelCDebugCli.post(
                                http, port, "/api/config", CliSupport.MiniJson.stringify(body), 15);
                if (res.statusCode() != 200
                        || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("configHttp=" + res.statusCode());
                }
                summary = "config applied";
            }
            case "bookmark" -> {
                String id = str(step, "bookmark", str(step, "id", ""));
                HttpResponse<String> res =
                        VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/automation/bookmarks",
                                "{\"action\":\"goto\",\"id\":" + VoxelCDebugCli.quote(id) + "}",
                                45);
                if (res.statusCode() != 200
                        || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("bookmarkGoto(" + id + ")");
                }
                applySettle(
                        http,
                        port,
                        str(step, "settle", "pendingZero"),
                        integer(step, "settleTimeoutMs", 25_000));
                updateCameraPos(http, port, camPos);
                summary = "bookmark=" + id;
            }
            case "scenario" -> {
                String preset = str(step, "preset", "");
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("action", "apply");
                req.put("preset", preset);
                for (String k : List.of("x", "y", "z", "yaw", "pitch")) {
                    if (step.containsKey(k)) {
                        req.put(k, step.get(k));
                    }
                }
                HttpResponse<String> res =
                        VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/automation/scenario",
                                CliSupport.MiniJson.stringify(req),
                                45);
                if (res.statusCode() != 200
                        || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("scenario(" + preset + ")");
                }
                applySettle(
                        http,
                        port,
                        str(step, "settle", "pendingZero"),
                        integer(step, "settleTimeoutMs", 25_000));
                updateCameraPos(http, port, camPos);
                summary = "scenario=" + preset;
            }
            case "pose" -> {
                double x = num(step, "x", camPos[0]);
                double y = num(step, "y", camPos[1]);
                double z = num(step, "z", camPos[2]);
                double yaw = num(step, "yaw", 0.0);
                double pitch = num(step, "pitch", 0.0);
                boolean tickFreeze = bool(step, "tickFreeze", true);
                StringBuilder poseSb = new StringBuilder(160);
                poseSb.append(
                        String.format(
                                Locale.ROOT,
                                "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"fov\":%d,"
                                        + "\"timeOfDay\":%d,\"weather\":%s,\"tickFreeze\":%s",
                                x,
                                y,
                                z,
                                yaw,
                                pitch,
                                integer(step, "fov", 70),
                                integer(step, "timeOfDay", 6000),
                                VoxelCDebugCli.quote(str(step, "weather", "clear")),
                                tickFreeze));
                Object rawZoom =
                        step.containsKey("zoomFactor") ? step.get("zoomFactor") : step.get("zoom");
                if (rawZoom != null) {
                    if (!(rawZoom instanceof Number n)
                            || !Double.isFinite(n.doubleValue())
                            || n.doubleValue() <= 0.0) {
                        failures.add("invalidZoomFactor");
                    } else {
                        poseSb.append(
                                String.format(
                                        Locale.ROOT, ",\"zoomFactor\":%.3f", n.doubleValue()));
                    }
                }
                poseSb.append('}');
                HttpResponse<String> res =
                        VoxelCDebugCli.post(
                                http, port, "/api/automation/pose", poseSb.toString(), 30);
                if (res.statusCode() != 200
                        || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("poseHttp=" + res.statusCode());
                }
                camPos[0] = x;
                camPos[1] = y;
                camPos[2] = z;
                applySettle(
                        http,
                        port,
                        str(step, "settle", "pendingZero"),
                        integer(step, "settleTimeoutMs", 25_000));
                summary = String.format(Locale.ROOT, "pose(%.1f,%.1f,%.1f yaw=%.0f)", x, y, z, yaw);
            }
            case "cmd" -> {
                String cmd = str(step, "command", "");
                HttpResponse<String> res =
                        VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/automation/command",
                                "{\"command\":" + VoxelCDebugCli.quote(cmd) + "}",
                                30);
                if (res.statusCode() != 200
                        || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("cmd(" + cmd + ")");
                }
                summary = "cmd=" + cmd;
            }
            case "world" -> {
                Map<String, Object> body = asObject(step.get("body"));
                HttpResponse<String> res =
                        VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/automation/world-action",
                                CliSupport.MiniJson.stringify(body),
                                30);
                if (res.statusCode() != 200
                        || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("worldActionFailed");
                }
                summary = "worldAction";
            }
            case "flight" ->
                    summary =
                            executeFlightStep(
                                    http,
                                    port,
                                    step,
                                    camPos,
                                    vvlBefore,
                                    lod0EvictBefore,
                                    pausedRejectBefore,
                                    uploadFailBefore,
                                    failures);
            case "fuzz-walk" -> {
                ScenarioFuzzWalker.FuzzOutcome outFuzz =
                        ScenarioFuzzWalker.executeFuzzWalkStep(
                                http,
                                port,
                                stepId,
                                step,
                                camPos,
                                cliSeedOverride,
                                failFast,
                                vvlBefore,
                                lod0EvictBefore,
                                pausedRejectBefore,
                                uploadFailBefore,
                                failures);
                stepSeed = outFuzz.seed();
                summary = outFuzz.summary();
            }
            case "probe" -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("schema", 1);
                body.put("frames", integer(step, "frames", 24));
                body.put("yawDegPerFrame", num(step, "yawDegPerFrame", 0.0));
                body.put("pitchDegPerFrame", num(step, "pitchDegPerFrame", 0.0));
                body.put(
                        "moveVecPerFrame",
                        step.containsKey("moveVecPerFrame")
                                ? step.get("moveVecPerFrame")
                                : List.of(0.0, 0.0, 0.0));
                body.put("settle", str(step, "settle", "steady"));
                body.put(
                        "oracles",
                        step.containsKey("oracles")
                                ? step.get("oracles")
                                : List.of("abaFlicker", "rotationalHole", "flash"));
                body.put("label", str(step, "label", stepId));
                HttpResponse<String> res =
                        VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/capture/probe",
                                CliSupport.MiniJson.stringify(body),
                                65);
                String resp = res.body() == null ? "" : res.body();
                if (res.statusCode() != 200
                        || resp.contains("\"ok\":false")
                        || resp.contains("\"passed\":false")) {
                    failures.add(
                            "probeFailed(aba="
                                    + VoxelCDebugCli.extractInt(resp, "abaFlickerCount", -1)
                                    + ",rotHole="
                                    + VoxelCDebugCli.extractInt(resp, "rotationalHoleCount", -1)
                                    + ",flash="
                                    + VoxelCDebugCli.extractInt(resp, "flashCount", -1)
                                    + ")");
                }
                if (VoxelCDebugCli.extractInt(resp, "vvlVoxelCErrorCount", 0) > vvlBefore) {
                    failures.add("newVvlErrors");
                }
                summary = "probe frames=" + integer(step, "frames", 24);
            }
            case "frame-audit" -> {
                applySettle(
                        http,
                        port,
                        str(step, "settle", "none"),
                        integer(step, "settleTimeoutMs", 25_000));
                summary =
                        executeFrameAuditStep(
                                http,
                                port,
                                stepId,
                                step,
                                vvlBefore,
                                lod0EvictBefore,
                                pausedRejectBefore,
                                uploadFailBefore,
                                failures,
                                err);
            }
            case "compare" -> {
                String oracle = str(step, "oracle", "vanilla");
                String label = str(step, "label", stepId);
                String settle = str(step, "settle", "steady");
                String req =
                        "{\"mode\":\"compare\",\"oracle\":"
                                + VoxelCDebugCli.quote(oracle)
                                + ",\"label\":"
                                + VoxelCDebugCli.quote(label)
                                + ",\"name\":"
                                + VoxelCDebugCli.quote(label)
                                + ",\"settle\":"
                                + VoxelCDebugCli.quote(settle)
                                + ",\"autoXRay\":false}";
                HttpResponse<String> res =
                        VoxelCDebugCli.post(http, port, "/api/capture/run", req, 65);
                if (res.statusCode() != 200
                        || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("compare(" + oracle + ")");
                }
                summary = "compare=" + oracle;
            }
            case "xray-batch" -> summary = executeXrayBatchStep(http, port, step, failures);
            case "snapshot-status" -> {
                String snapped = safeGetStatus(http, port);
                if (snapped.isBlank()) {
                    failures.add("statusSnapshotFailed");
                    summary = "status snapshot failed";
                } else {
                    baselineStatus[0] = snapped;
                    summary = "status snapshot captured";
                }
            }
            case "assert-status" -> {
                String curSt = safeGetStatus(http, port);
                Object rawRules = step.get("rules");
                if (!(rawRules instanceof List<?> list)) {
                    failures.add("invalidStatusRules");
                    summary = "assertStatus rules=0";
                } else {
                    @SuppressWarnings("unchecked")
                    List<Object> rules = (List<Object>) list;
                    ScenarioAssertions.evaluateStatusRules(
                            curSt, baselineStatus[0], rules, failures);
                    summary = "assertStatus rules=" + rules.size();
                }
            }
            case "export-repro" -> {
                reproPath =
                        exportRepro(
                                http,
                                port,
                                str(step, "label", stepId),
                                str(step, "mode", "SCRUBBED_CI"));
                if (reproPath.isEmpty()) {
                    failures.add("exportReproFailed");
                }
                summary = "repro=" + reproPath;
            }
            case "control" -> summary = executeControlStep(http, port, step, failures);
            case "pairwise-seam-probe" -> {
                double r0Xz = num(step, "r0Xz", 192.0);
                double r1Xz = num(step, "r1Xz", r0Xz * 2.0);
                boolean seamOk =
                        ProbeCommand.runFrozenPairwiseSeamProbe(http, port, r0Xz, r1Xz, err);
                if (!seamOk) {
                    failures.add("pairwiseSeamProbeFailed");
                }
                summary =
                        String.format(
                                Locale.ROOT,
                                "pairwiseSeam(r0=%.0f,r1=%.0f,ok=%s)",
                                r0Xz,
                                r1Xz,
                                seamOk);
            }
            case "lod-oracle-probe" ->
                    summary = executeLodOracleProbeStep(http, port, step, cliReportOnly, failures);
            default -> failures.add("unknownAction(" + action + ")");
        }

        boolean passed = failures.isEmpty();
        if (!passed
                && (exportReproOnFail || bool(step, "exportReproOnFail", false))
                && reproPath.isEmpty()) {
            reproPath = exportRepro(http, port, "fail_" + stepId, "SCRUBBED_CI");
            if (!reproPath.isEmpty()) {
                err.println("[SCENARIO_REPRO_EXPORTED] step=" + stepId + " bundle=" + reproPath);
            }
        }
        String stepDebugView = str(step, "debugViewOnFail", "").trim();
        String effectiveDebugView =
                !stepDebugView.isEmpty() ? stepDebugView : defaultDebugViewOnFail;
        if (!passed && effectiveDebugView != null && !effectiveDebugView.isBlank()) {
            debugViewPath =
                    captureDebugViewOnFail(http, port, "fail_" + stepId, effectiveDebugView);
            if (!debugViewPath.isEmpty()) {
                err.println(
                        "[SCENARIO_DEBUG_VIEW_CAPTURED] step="
                                + stepId
                                + " view="
                                + effectiveDebugView
                                + " path="
                                + debugViewPath);
            }
        }
        return new StepResult(
                stepId,
                action,
                passed,
                0L,
                List.copyOf(failures),
                summary,
                reproPath,
                debugViewPath,
                stepSeed);
    }

    private static String executeLodOracleProbeStep(
            HttpClient http,
            int port,
            Map<String, Object> step,
            boolean cliReportOnly,
            List<String> failures)
            throws Exception {
        String oracle = str(step, "oracle", "sprintFovChurn");
        boolean reportOnly = cliReportOnly || bool(step, "reportOnly", false);
        String st = safeGetStatus(http, port);
        int liveW = Math.max(1, VoxelCDebugCli.extractInt(st, "viewportWidth", 1280));
        int liveH = Math.max(1, VoxelCDebugCli.extractInt(st, "viewportHeight", 720));
        int rdChunks = Math.max(4, VoxelCDebugCli.extractInt(st, "renderDistance", 12));
        double r0Xz = num(step, "r0Xz", rdChunks * 16.0 + 16.0);
        String key = oracle.toUpperCase(Locale.ROOT).replace("-", "").replace("_", "");
        ProbeCommand.SemanticOutcome outcome =
                switch (key) {
                    case "SPRINTFOVCHURN", "SPRINTFOV" ->
                            VisualOracleProbes.runSprintFovChurnProbe(
                                    http, port, liveW, liveH, reportOnly);
                    case "UNDERROOFCAVEBFSLEAK", "CAVEBFS" ->
                            VisualOracleProbes.runUnderRoofCaveBfsLeakProbe(
                                    http, port, liveW, liveH, reportOnly);
                    case "CLEANBASEALBEDOSEAM", "BASEALBEDO" ->
                            VisualOracleProbes.runCleanBaseAlbedoSeamProbe(
                                    http, port, liveW, liveH, r0Xz, reportOnly);
                    case "STEEPSLOPECROSSLODSEAM", "STEEPSLOPE" ->
                            VisualOracleProbes.runSteepSlopeCrossLodSeamProbe(
                                    http, port, liveW, liveH, r0Xz, reportOnly);
                    case "COLDBACKWARDFRONTIER", "COLDBACKWARD" -> {
                        List<Object> orig = asList(step.get("origin"));
                        double[] origin =
                                orig.size() >= 3
                                        ? new double[] {
                                            toDouble(
                                                    orig.get(0),
                                                    ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_X),
                                            toDouble(
                                                    orig.get(1),
                                                    ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_Y),
                                            toDouble(
                                                    orig.get(2),
                                                    ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_Z)
                                        }
                                        : new double[] {
                                            ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_X,
                                            ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_Y,
                                            ColdFrontierAndFlightCommand.DEFAULT_ORIGIN_Z
                                        };
                        double speedMps =
                                num(
                                        step,
                                        "speedMps",
                                        ColdFrontierAndFlightCommand.DEFAULT_COLD_SPEED_MPS);
                        double durationSec =
                                num(
                                        step,
                                        "durationSec",
                                        ColdFrontierAndFlightCommand.DEFAULT_COLD_DURATION_SEC);
                        long stepMs = Math.max(0L, integer(step, "stepMs", 100));
                        yield ColdFrontierAndFlightCommand.runColdBackwardFrontierProbe(
                                http, port, origin, speedMps, durationSec, reportOnly, stepMs);
                    }
                    case "COLDRANDOMFLIGHT", "RANDOMFLIGHT" -> {
                        List<Object> orig = asList(step.get("origin"));
                        double[] explicitOrigin =
                                orig.size() >= 3
                                        ? new double[] {
                                            toDouble(orig.get(0), 0.0),
                                            toDouble(
                                                    orig.get(1),
                                                    ColdRandomFlightOracle.DEFAULT_ORIGIN_Y),
                                            toDouble(orig.get(2), 0.0)
                                        }
                                        : null;
                        long seed =
                                ColdRandomFlightOracle.parseSeedValue(
                                        step.get("seed"), ColdRandomFlightOracle.DEFAULT_SEED);
                        double speedMps =
                                num(step, "speedMps", ColdRandomFlightOracle.DEFAULT_SPEED_MPS);
                        double durationSec =
                                num(
                                        step,
                                        "durationSec",
                                        ColdRandomFlightOracle.DEFAULT_DURATION_SEC);
                        long stepMs = Math.max(0L, integer(step, "stepMs", 100));
                        yield ColdRandomFlightOracle.runColdRandomFlightProbe(
                                http,
                                port,
                                seed,
                                explicitOrigin,
                                speedMps,
                                durationSec,
                                reportOnly,
                                stepMs);
                    }
                    default -> {
                        failures.add("unknownLodOracle(" + oracle + ")");
                        yield new ProbeCommand.SemanticOutcome(
                                false, "{\"id\":\"UNKNOWN\",\"passed\":false}");
                    }
                };
        if (!outcome.passed() && !failures.contains("unknownLodOracle(" + oracle + ")")) {
            failures.add("lodOracleFailed(" + oracle + ")");
        }
        return "lodOracle="
                + oracle
                + "(passed="
                + outcome.passed()
                + ",reportOnly="
                + reportOnly
                + ")";
    }

    private static String executeControlStep(
            HttpClient http, int port, Map<String, Object> step, List<String> failures)
            throws Exception {
        String target = str(step, "target", "freeze").toLowerCase(Locale.ROOT);
        String route =
                switch (target) {
                    case "freeze" -> "/api/control/freeze";
                    case "freecam" -> "/api/control/freecam";
                    case "render-filter", "filter" -> "/api/control/render-filter";
                    default -> {
                        failures.add("unknownControlTarget(" + target + ")");
                        yield "";
                    }
                };
        if (route.isEmpty()) {
            return "control invalid";
        }
        Map<String, Object> body = asObject(step.get("body"));
        HttpResponse<String> res =
                VoxelCDebugCli.post(http, port, route, CliSupport.MiniJson.stringify(body), 15);
        if (res.statusCode() != 200
                || (res.body() != null && res.body().contains("\"ok\":false"))) {
            failures.add("controlFailed(" + target + ")");
        }
        return "control=" + target;
    }

    private static String executeXrayBatchStep(
            HttpClient http, int port, Map<String, Object> step, List<String> failures)
            throws Exception {
        List<Object> rawPixels = asList(step.get("pixels"));
        List<int[]> coords = new ArrayList<>(rawPixels.size());
        for (Object item : rawPixels) {
            List<Object> pair = asList(item);
            if (pair.size() >= 2) {
                coords.add(new int[] {toInt(pair.get(0), 640), toInt(pair.get(1), 360)});
            }
        }
        if (coords.isEmpty()) {
            failures.add("emptyPixels");
            return "xrayBatch=0";
        }
        String st = safeGetStatus(http, port);
        int w = Math.max(1, VoxelCDebugCli.extractInt(st, "viewportWidth", 1280));
        int h = Math.max(1, VoxelCDebugCli.extractInt(st, "viewportHeight", 720));
        String coordSpace = str(step, "coordSpace", "viewport").toLowerCase(Locale.ROOT);
        List<String> xrs =
                "720p".equals(coordSpace)
                        ? ProbeCommand.inspectPixels(http, port, coords, w, h)
                        : ProbeCommand.inspectPixelsRaw(http, port, coords, w, h);
        int nonSky = 0;
        for (String xr : xrs) {
            if (xr != null && xr.contains("\"isSky\":false")) {
                nonSky++;
            }
        }
        int minNonSky = integer(step, "minNonSky", 0);
        if (nonSky < minNonSky) {
            failures.add("xrayNonSky=" + nonSky + "<" + minNonSky);
        }
        if (step.containsKey("asserts")) {
            Object rawAsserts = step.get("asserts");
            if (!(rawAsserts instanceof List<?> list)) {
                failures.add("invalidXrayAsserts");
            } else {
                @SuppressWarnings("unchecked")
                List<Object> assertList = (List<Object>) list;
                ScenarioAssertions.evaluateXrayAsserts(xrs, assertList, failures);
            }
        }
        return "xrayBatch=" + xrs.size() + " nonSky=" + nonSky;
    }

    private static String executeFlightStep(
            HttpClient http,
            int port,
            Map<String, Object> step,
            double[] camPos,
            int vvlBefore,
            long lod0EvictBefore,
            long pausedRejectBefore,
            long uploadFailBefore,
            List<String> failures)
            throws Exception {
        Set<String> checks = stringSet(step.get("checks"));
        validateKnownChecks(checks, KNOWN_FLIGHT_CHECKS, failures);

        updateCameraPos(http, port, camPos);
        double x = num(step, "x", camPos[0]);
        double y = num(step, "y", camPos[1]);
        double z = num(step, "z", camPos[2]);
        double yaw = num(step, "yaw", 15.0);
        double pitch = num(step, "pitch", 12.0);
        double speed = Math.max(1.0, num(step, "speed", 30.0));
        double seconds = Math.max(0.05, num(step, "seconds", 10.0));
        boolean roundtrip = bool(step, "roundtrip", false);
        long stepMs = Math.max(1L, integer(step, "stepMs", 100));
        double stepDist = speed * (stepMs / 1000.0);
        int legs = roundtrip ? 2 : 1;
        int stepsPerLeg = Math.max(1, (int) Math.round((seconds * 1000.0) / stepMs));

        long skipUpTo = CliSupport.queryLatestMetricFrame(http, port);
        Map<Long, double[]> samples = new LinkedHashMap<>();
        boolean anyArenaPaused = false;
        double peakPoolUtil = 0.0;
        int peakGenPct = 0;

        for (int leg = 0; leg < legs; leg++) {
            double legYaw = (leg == 0) ? yaw : ((yaw + 180.0) % 360.0);
            double[] vec = ProbeCommand.computeFlightVector(legYaw, stepDist);
            for (int i = 0; i < stepsPerLeg; i++) {
                long t0 = System.nanoTime();
                x += vec[0];
                z += vec[1];
                String pose =
                        String.format(
                                Locale.ROOT,
                                "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"tickFreeze\":false}",
                                x,
                                y,
                                z,
                                legYaw,
                                pitch);
                VoxelCDebugCli.post(http, port, "/api/automation/pose", pose, 15);
                if ((i % 2) == 0) {
                    CliSupport.pollMetricsInto(http, port, samples, skipUpTo);
                }
                if ((i % 5) == 0) {
                    String st = safeGetStatus(http, port);
                    if (st.contains("\"arenaPaused\":true")) {
                        anyArenaPaused = true;
                    }
                    peakPoolUtil =
                            Math.max(
                                    peakPoolUtil,
                                    CliSupport.extractDouble(st, "arenaMaxPoolUtil", 0.0));
                    peakGenPct =
                            Math.max(
                                    peakGenPct,
                                    VoxelCDebugCli.extractInt(st, "generalPoolUtilPct", 0));
                }
                long elapsed = (System.nanoTime() - t0) / 1_000_000L;
                if (elapsed < stepMs) {
                    Thread.sleep(stepMs - elapsed);
                }
            }
        }
        CliSupport.pollMetricsInto(http, port, samples, skipUpTo);
        camPos[0] = x;
        camPos[1] = y;
        camPos[2] = z;
        applySettle(
                http, port, str(step, "settle", "drain"), integer(step, "settleTimeoutMs", 1500));

        String stEnd = safeGetStatus(http, port);
        peakPoolUtil =
                Math.max(peakPoolUtil, CliSupport.extractDouble(stEnd, "arenaMaxPoolUtil", 0.0));
        int maxGenPct = integer(step, "maxGeneralPoolPct", -1);
        StepDeltaSummary delta =
                evaluateStepStatusDeltas(
                        stEnd,
                        checks,
                        anyArenaPaused,
                        peakGenPct,
                        maxGenPct,
                        lod0EvictBefore,
                        pausedRejectBefore,
                        uploadFailBefore,
                        vvlBefore,
                        failures);
        peakGenPct = delta.peakGenPct();
        long deltaLod0Evict = delta.deltaLod0Evict();

        double[] frameMs = new double[samples.size()];
        double[] rtMs = new double[samples.size()];
        int idx = 0;
        for (double[] p : samples.values()) {
            frameMs[idx] = p[0];
            rtMs[idx] = p[1];
            idx++;
        }
        double low1Pct = E2aLiveEvaluator.computePercentileLowFps(frameMs, 0.99);
        double rtP99 = E2aLiveEvaluator.computePercentileMs(rtMs, 0.99);

        double minLow1Pct = num(step, "minOnePercentLowFps", -1.0);
        double maxRtP99 = num(step, "maxRtP99Ms", -1.0);
        int minSamples = Math.max(1, integer(step, "minSamples", 30));
        if ((minLow1Pct > 0.0 || maxRtP99 > 0.0) && samples.size() < minSamples) {
            failures.add("insufficientSamples(" + samples.size() + "<" + minSamples + ")");
        } else {
            if (minLow1Pct > 0.0 && low1Pct < minLow1Pct) {
                failures.add(
                        String.format(Locale.ROOT, "onePctLow=%.1f<%.1f", low1Pct, minLow1Pct));
            }
            if (maxRtP99 > 0.0 && rtP99 > maxRtP99) {
                failures.add(String.format(Locale.ROOT, "rtP99=%.2f>%.2f", rtP99, maxRtP99));
            }
        }

        return String.format(
                Locale.ROOT,
                "flight(%s %.1fs@%.0fm/s samples=%d 1%%low=%.1f rtP99=%.2fms peakUtil=%.2f peakGen=%d%% lod0Evict=%d)",
                roundtrip ? "roundtrip" : "oneway",
                seconds * legs,
                speed,
                samples.size(),
                low1Pct,
                rtP99,
                peakPoolUtil,
                peakGenPct,
                deltaLod0Evict);
    }

    private static String executeFrameAuditStep(
            HttpClient http,
            int port,
            String stepId,
            Map<String, Object> step,
            int vvlBefore,
            long lod0EvictBefore,
            long pausedRejectBefore,
            long uploadFailBefore,
            List<String> failures,
            PrintStream err)
            throws Exception {
        Set<String> checks = stringSet(step.get("checks"));
        validateKnownChecks(checks, KNOWN_AUDIT_CHECKS, failures);
        String label = str(step, "label", stepId);
        return evaluateFrameAudit(
                http,
                port,
                label,
                step,
                checks,
                vvlBefore,
                lod0EvictBefore,
                pausedRejectBefore,
                uploadFailBefore,
                failures,
                err);
    }

    static String evaluateFrameAudit(
            HttpClient http,
            int port,
            String label,
            Map<String, Object> step,
            Set<String> checks,
            int vvlBefore,
            long lod0EvictBefore,
            long pausedRejectBefore,
            long uploadFailBefore,
            List<String> failures)
            throws Exception {
        return evaluateFrameAudit(
                http,
                port,
                label,
                step,
                checks,
                vvlBefore,
                lod0EvictBefore,
                pausedRejectBefore,
                uploadFailBefore,
                failures,
                System.err);
    }

    static String evaluateFrameAudit(
            HttpClient http,
            int port,
            String label,
            Map<String, Object> step,
            Set<String> checks,
            int vvlBefore,
            long lod0EvictBefore,
            long pausedRejectBefore,
            long uploadFailBefore,
            List<String> failures,
            PrintStream err)
            throws Exception {
        boolean strict360 =
                bool(step, "strict360", false) || bool(step, "strict360Eviction", false);
        String auditBody =
                strict360
                        ? "{\"label\":" + VoxelCDebugCli.quote(label) + ",\"strict360\":true}"
                        : "{\"label\":" + VoxelCDebugCli.quote(label) + "}";
        HttpResponse<String> res =
                VoxelCDebugCli.post(http, port, "/api/inspect/frame-audit", auditBody, 65);
        String audit = res.body() == null ? "" : res.body();
        if (res.statusCode() != 200 || !audit.contains("\"ok\":true")) {
            failures.add("frameAuditHttp=" + res.statusCode());
            return "frame-audit failed";
        }
        String st = safeGetStatus(http, port);
        boolean checkAllDefault = checks.isEmpty();

        int terrainPx = VoxelCDebugCli.extractInt(audit, "terrainPixelCount", 0);
        int minTerrainPx = integer(step, "minTerrainPixels", 5_000);
        if (terrainPx < minTerrainPx) {
            failures.add("terrainPx=" + terrainPx + "<" + minTerrainPx);
        }
        int holes = VoxelCDebugCli.extractInt(audit, "interiorSkyHolePixelCount", 0);
        int moats = VoxelCDebugCli.extractInt(audit, "seamMoatSkyPixelCount", 0);
        if ((checkAllDefault || checks.contains("zeroHoles")) && (holes > 0 || moats > 0)) {
            failures.add("holes=" + holes + ",moats=" + moats);
        }
        int insideRdMacro = VoxelCDebugCli.extractInt(audit, "insideRdMacroPixelCount", 0);
        int insideRdVram = VoxelCDebugCli.extractInt(audit, "insideRdVramMacroColumns", 0);
        if ((checkAllDefault || checks.contains("zeroInsideRdMacro"))
                && (insideRdMacro > 0 || insideRdVram > 0)) {
            failures.add("insideRdMacroPx=" + insideRdMacro + ",vramCols=" + insideRdVram);
        }
        int blacks = VoxelCDebugCli.extractInt(audit, "blackSectionCount", 0);
        if ((checkAllDefault || checks.contains("zeroBlackSections")) && blacks > 0) {
            failures.add("blackSections=" + blacks);
        }
        int missingCols = VoxelCDebugCli.extractInt(audit, "missingColumns", 0);
        if ((checkAllDefault || checks.contains("zeroMissingColumns")) && missingCols > 0) {
            failures.add("missingColumns=" + missingCols);
        }

        int disallowedSlots =
                requireNonNegInt(
                        audit, "disallowedLodSlotCount", checks.contains("maxActiveLod"), failures);
        int disallowedPx =
                requireNonNegInt(
                        audit,
                        "disallowedLodPixelCount",
                        checks.contains("maxActiveLod"),
                        failures);
        if ((checkAllDefault || checks.contains("maxActiveLod"))
                && (disallowedSlots > 0 || disallowedPx > 0)) {
            failures.add("disallowedLod(slots=" + disallowedSlots + ",px=" + disallowedPx + ")");
        }
        int staleLod0Slots =
                requireNonNegInt(
                        audit,
                        "outsideRdStaleLod0SlotCount",
                        checks.contains("zeroStaleLod0"),
                        failures);
        int staleLod0Px =
                requireNonNegInt(
                        audit,
                        "outsideRdStaleLod0PixelCount",
                        checks.contains("zeroStaleLod0"),
                        failures);
        if ((checkAllDefault || checks.contains("zeroStaleLod0"))
                && (staleLod0Slots > 0 || staleLod0Px > 0)) {
            failures.add("outsideRdStaleLod0(slots=" + staleLod0Slots + ",px=" + staleLod0Px + ")");
        }
        int mixedCols =
                requireNonNegInt(
                        audit, "mixedLodColumnCount", checks.contains("zeroMixedLod"), failures);
        int ringMismatch =
                requireNonNegInt(
                        audit,
                        "lodRingMismatchSlotCount",
                        checks.contains("zeroMixedLod"),
                        failures);
        if ((checkAllDefault || checks.contains("zeroMixedLod"))
                && (mixedCols > 0 || ringMismatch > 0)) {
            failures.add(
                    "lodPatchwork(mixedCols=" + mixedCols + ",ringMismatch=" + ringMismatch + ")");
        }
        int insideRdEvicted =
                requireNonNegInt(
                        audit,
                        "insideRdEvictedSectionCount",
                        checks.contains("zeroInsideRdEvicted"),
                        failures);
        if ((checkAllDefault || checks.contains("zeroInsideRdEvicted")) && insideRdEvicted > 0) {
            failures.add("insideRdEvictedSections=" + insideRdEvicted);
        }

        if (checks.contains("zeroArenaPause")) {
            long deltaRej =
                    Math.max(
                            0L,
                            VoxelCDebugCli.extractLong(
                                            st, "pausedAdmissionRejectCount", pausedRejectBefore)
                                    - pausedRejectBefore);
            if (st.contains("\"arenaPaused\":true") || deltaRej > 0L) {
                failures.add("arenaPaused(rejects=" + deltaRej + ")");
            }
        }
        if (checks.contains("zeroLod0Evict")) {
            long deltaEv =
                    Math.max(
                            0L,
                            VoxelCDebugCli.extractLong(
                                            st, "lod0PressureEvictionCount", lod0EvictBefore)
                                    - lod0EvictBefore);
            if (deltaEv > 0L) {
                failures.add("lod0Evictions=" + deltaEv);
            }
        }
        if (checks.contains("zeroUploadFail")) {
            long deltaFail =
                    Math.max(
                            0L,
                            VoxelCDebugCli.extractLong(st, "uploadFailedCount", uploadFailBefore)
                                    - uploadFailBefore);
            if (deltaFail > 0L) {
                failures.add("uploadFailures=" + deltaFail);
            }
        }
        if (checks.contains("zeroVvl")
                && VoxelCDebugCli.extractInt(st, "vvlVoxelCErrorCount", vvlBefore) > vvlBefore) {
            failures.add("newVvlErrors");
        }
        if (checks.contains("zeroLocalMem")) {
            String isa = VoxelCDebugCli.get(http, port, "/api/shader-isa", 20).body();
            long localMem = CliSupport.maxLocalMem(isa);
            if (localMem > 0L) {
                failures.add("localMemBytes=" + localMem);
            }
        }
        if (!failures.isEmpty()) {
            CliSupport.captureFourLayerForensics(http, port, label, audit, err);
        }
        return String.format(
                Locale.ROOT,
                "audit(terrainPx=%d holes=%d moats=%d disLod=%d staleL0=%d mixed=%d ringMis=%d rdEvict=%d)",
                terrainPx,
                holes,
                moats,
                Math.max(0, disallowedSlots),
                Math.max(0, staleLod0Slots),
                Math.max(0, mixedCols),
                Math.max(0, ringMismatch),
                Math.max(0, insideRdEvicted));
    }

    static void validateKnownChecks(Set<String> checks, Set<String> known, List<String> failures) {
        for (String chk : checks) {
            if (!known.contains(chk)) {
                failures.add("unknownCheck(" + chk + ")");
            }
        }
    }

    private static int requireNonNegInt(
            String json, String key, boolean strictPresent, List<String> failures) {
        int val = VoxelCDebugCli.extractInt(json, key, -1);
        if (val < 0) {
            if (strictPresent) {
                failures.add("missingField(" + key + ")");
            }
            return 0;
        }
        return val;
    }

    static void applySettle(HttpClient http, int port, String settle, int timeoutMs)
            throws Exception {
        switch (settle == null ? "none" : settle.toLowerCase(Locale.ROOT)) {
            case "pendingzero", "pending-zero" ->
                    ProbeCommand.waitForPendingZero(http, port, timeoutMs);
            case "steady" ->
                    VoxelCDebugCli.post(
                            http,
                            port,
                            "/api/automation/await-steady",
                            "{\"minSteadyFrames\":3}",
                            35);
            case "drain" -> CliSupport.awaitPoseDrain(http, port, Math.max(50L, timeoutMs));
            default -> {
                // none
            }
        }
    }

    private static String exportRepro(HttpClient http, int port, String label, String mode) {
        try {
            String body =
                    "{\"label\":"
                            + VoxelCDebugCli.quote(label)
                            + ",\"mode\":"
                            + VoxelCDebugCli.quote(mode)
                            + ",\"hiZMode\":\"SINGLE_FRAME_HIZ0\",\"maxSections\":16}";
            HttpResponse<String> res =
                    VoxelCDebugCli.post(http, port, "/api/capture/repro", body, 60);
            String resp = res.body() == null ? "" : res.body();
            if (res.statusCode() == 200 && !resp.contains("\"ok\":false")) {
                Matcher m =
                        Pattern.compile("\"(?:outputPath|bundlePath|path)\"\\s*:\\s*\"([^\"]+)\"")
                                .matcher(resp);
                return m.find() ? m.group(1) : "exported:" + label;
            }
        } catch (Exception _) {
            // Best effort repro export
        }
        return "";
    }

    private static String captureDebugViewOnFail(
            HttpClient http, int port, String label, String viewSpec) {
        try {
            String body =
                    "{\"mode\":\"views\",\"view\":"
                            + VoxelCDebugCli.quote(viewSpec)
                            + ",\"label\":"
                            + VoxelCDebugCli.quote(label)
                            + ",\"ruler\":true,\"includeHand\":false}";
            HttpResponse<String> res =
                    VoxelCDebugCli.post(http, port, "/api/capture/run", body, 60);
            String resp = res.body() == null ? "" : res.body();
            if (res.statusCode() == 200 && !resp.contains("\"ok\":false")) {
                Map<String, Object> parsed = asObject(CliSupport.MiniJson.parse(resp));
                String gridPath = str(parsed, "gridPath", "");
                if (!gridPath.isEmpty()) {
                    return gridPath;
                }
                List<Object> written = asList(parsed.get("writtenFiles"));
                if (!written.isEmpty()
                        && written.getFirst() instanceof String first
                        && !first.isBlank()) {
                    return first;
                }
                String outDir = str(parsed, "outputDir", "");
                if (!outDir.isEmpty()) {
                    return outDir;
                }
                return "captured:" + label;
            }
        } catch (Exception _) {
            // Best effort debug view capture on failure
        }
        return "";
    }

    private static double[] readCurrentCamera(HttpClient http, int port) {
        double[] pos = {0.5, 132.0, 0.5};
        updateCameraPos(http, port, pos);
        return pos;
    }

    static void updateCameraPos(HttpClient http, int port, double[] pos) {
        String st = safeGetStatus(http, port);
        double cx = CliSupport.extractDouble(st, "camX", Double.NaN);
        double cy = CliSupport.extractDouble(st, "camY", Double.NaN);
        double cz = CliSupport.extractDouble(st, "camZ", Double.NaN);
        if (Double.isFinite(cx) && Double.isFinite(cy) && Double.isFinite(cz)) {
            pos[0] = cx;
            pos[1] = cy;
            pos[2] = cz;
        }
    }

    static String safeGetStatus(HttpClient http, int port) {
        try {
            HttpResponse<String> res = VoxelCDebugCli.get(http, port, "/api/automation/status", 10);
            return res.body() == null ? "" : res.body();
        } catch (Exception _) {
            return "";
        }
    }

    static Path resolveScenarioPath(Path repoRoot, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Path direct = Path.of(raw);
        if (Files.isRegularFile(direct)) {
            return direct.toAbsolutePath().normalize();
        }
        Path rel = repoRoot.resolve(raw);
        if (Files.isRegularFile(rel)) {
            return rel.toAbsolutePath().normalize();
        }
        Path preset =
                repoRoot.resolve("tools/scenarios")
                        .resolve(raw.endsWith(".json") ? raw : (raw + ".json"));
        return Files.isRegularFile(preset) ? preset.toAbsolutePath().normalize() : null;
    }

    private static String formatReportJson(
            String name,
            Path path,
            boolean passed,
            boolean launched,
            boolean teardownVerified,
            boolean abortedEarly,
            long totalMs,
            List<StepResult> results) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ok\":")
                .append(passed)
                .append(",\"passed\":")
                .append(passed)
                .append(",\"scenario\":")
                .append(VoxelCDebugCli.quote(name))
                .append(",\"path\":")
                .append(VoxelCDebugCli.quote(path.toString()))
                .append(",\"launched\":")
                .append(launched)
                .append(",\"teardownVerified\":")
                .append(teardownVerified)
                .append(",\"abortedEarly\":")
                .append(abortedEarly)
                .append(",\"totalDurationMs\":")
                .append(totalMs)
                .append(",\"steps\":[");
        for (int i = 0; i < results.size(); i++) {
            StepResult r = results.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"id\":")
                    .append(VoxelCDebugCli.quote(r.id()))
                    .append(",\"action\":")
                    .append(VoxelCDebugCli.quote(r.action()))
                    .append(",\"passed\":")
                    .append(r.passed())
                    .append(",\"durationMs\":")
                    .append(r.durationMs())
                    .append(",\"summary\":")
                    .append(VoxelCDebugCli.quote(r.summary()));
            if (!r.reproPath().isEmpty()) {
                sb.append(",\"reproPath\":").append(VoxelCDebugCli.quote(r.reproPath()));
            }
            if (!r.debugViewPath().isEmpty()) {
                sb.append(",\"debugViewPath\":").append(VoxelCDebugCli.quote(r.debugViewPath()));
            }
            if (r.seed() != null) {
                sb.append(",\"seed\":").append(r.seed());
            }
            sb.append(",\"failures\":")
                    .append(CliSupport.quoteStringList(r.failures()))
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    private static String firstPositional(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.startsWith("--")) {
                if (!isRunnerBoolFlag(a)) {
                    i++;
                }
            } else {
                return a;
            }
        }
        return "";
    }

    private static boolean isRunnerBoolFlag(String flag) {
        return switch (flag) {
            case "--list",
                    "--launch",
                    "--keep-running",
                    "--no-fail-fast",
                    "--vvl",
                    "--no-vvl",
                    "--export-repro-on-fail",
                    "--report-only" ->
                    true;
            default -> false;
        };
    }

    private static Set<String> parseCsvFilter(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        for (String p : raw.split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return Set.copyOf(out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object o) {
        return (o instanceof Map<?, ?> m) ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return (o instanceof List<?> l) ? (List<Object>) l : List.of();
    }

    static String str(Map<String, Object> m, String key, String def) {
        Object v = m.get(key);
        return v instanceof String s ? s : def;
    }

    static boolean bool(Map<String, Object> m, String key, boolean def) {
        Object v = m.get(key);
        return v instanceof Boolean b ? b : def;
    }

    static int integer(Map<String, Object> m, String key, int def) {
        return toInt(m.get(key), def);
    }

    static long longVal(Map<String, Object> m, String key, long def) {
        Object v = m.get(key);
        return v instanceof Number n ? n.longValue() : def;
    }

    private static int toInt(Object v, int def) {
        return v instanceof Number n ? n.intValue() : def;
    }

    private static double toDouble(Object v, double def) {
        return v instanceof Number n ? n.doubleValue() : def;
    }

    static double num(Map<String, Object> m, String key, double def) {
        Object v = m.get(key);
        return v instanceof Number n ? n.doubleValue() : def;
    }

    static Set<String> stringSet(Object o) {
        Set<String> out = new LinkedHashSet<>();
        for (Object item : asList(o)) {
            if (item instanceof String s && !s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    /** Summary of end-of-step arena and VVL delta evaluation shared by flight and fuzz steps. */
    record StepDeltaSummary(int peakGenPct, long deltaLod0Evict) {}

    static StepDeltaSummary evaluateStepStatusDeltas(
            String stEnd,
            Set<String> checks,
            boolean anyArenaPaused,
            int peakGenPct,
            int maxGenPct,
            long lod0EvictBefore,
            long pausedRejectBefore,
            long uploadFailBefore,
            int vvlBefore,
            List<String> failures) {
        if (stEnd.contains("\"arenaPaused\":true")) {
            anyArenaPaused = true;
        }
        peakGenPct =
                Math.max(peakGenPct, VoxelCDebugCli.extractInt(stEnd, "generalPoolUtilPct", 0));
        long deltaLod0Evict =
                Math.max(
                        0L,
                        VoxelCDebugCli.extractLong(
                                        stEnd, "lod0PressureEvictionCount", lod0EvictBefore)
                                - lod0EvictBefore);
        long deltaPausedRejects =
                Math.max(
                        0L,
                        VoxelCDebugCli.extractLong(
                                        stEnd, "pausedAdmissionRejectCount", pausedRejectBefore)
                                - pausedRejectBefore);
        long deltaUploadFails =
                Math.max(
                        0L,
                        VoxelCDebugCli.extractLong(stEnd, "uploadFailedCount", uploadFailBefore)
                                - uploadFailBefore);
        int deltaVvl =
                Math.max(
                        0,
                        VoxelCDebugCli.extractInt(stEnd, "vvlVoxelCErrorCount", vvlBefore)
                                - vvlBefore);
        if (checks.contains("zeroArenaPause") && (anyArenaPaused || deltaPausedRejects > 0L)) {
            failures.add(
                    "arenaPaused(any="
                            + anyArenaPaused
                            + ",rejects="
                            + deltaPausedRejects
                            + ",peakGenPct="
                            + peakGenPct
                            + ")");
        }
        if (checks.contains("zeroLod0Evict") && deltaLod0Evict > 0L) {
            failures.add("lod0PressureEvictions=" + deltaLod0Evict);
        }
        if (checks.contains("zeroUploadFail") && deltaUploadFails > 0L) {
            failures.add("uploadFailedCount=" + deltaUploadFails);
        }
        if (checks.contains("zeroVvl") && deltaVvl > 0) {
            failures.add("vvlErrors=" + deltaVvl);
        }
        if (maxGenPct > 0 && peakGenPct > maxGenPct) {
            failures.add("peakGenPoolPct=" + peakGenPct + ">" + maxGenPct);
        }
        return new StepDeltaSummary(peakGenPct, deltaLod0Evict);
    }
}
