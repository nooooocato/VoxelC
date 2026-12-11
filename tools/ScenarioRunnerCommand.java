import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
 * Dependency-free JDK 25 JSON-driven, on-demand verification scenario runner ({@code run-scenario}).
 *
 * <p>Reuses existing client primitives ({@code /api/automation/bookmarks}, {@code /api/automation/scenario},
 * {@code /api/automation/pose}, {@code /api/automation/command}, {@code /api/automation/world-action},
 * {@code /api/config}, {@code /api/capture/probe}, {@code /api/inspect/frame-audit}, {@code /api/inspect/pixel},
 * {@code /api/capture/run}, {@code /api/capture/repro}) instead of duplicating hardcoded Java test loops.
 * Supports {@code --only}, {@code --list}, {@code --launch}, {@code --export-repro-on-fail}, roundtrip flight
 * trajectories, and declarative structural LOD + Arena pressure invariants.
 */
public final class ScenarioRunnerCommand {

    private static final Pattern METRIC_SAMPLE_PATTERN = Pattern.compile(
            "\"frameIndex\":(\\d+).*?\"frameIntervalMs\":(null|[0-9.]+).*?\"cpuTotalMs\":([0-9.]+)");

    private ScenarioRunnerCommand() {
    }

    /** Offline {@code --list} handler inspecting scenario JSON steps without contacting a live client. */
    static int handleListOffline(Path repoRoot, List<String> args, PrintStream out, PrintStream err) throws Exception {
        Path specPath = resolveScenarioPath(repoRoot, firstPositional(args));
        if (specPath == null) {
            err.println("Usage: run-scenario <scenario.json | presetName> [--list] [--only id1,id2] [--launch] [--rd N] [--no-fail-fast] [--export-repro-on-fail] [--out FILE]");
            return 2;
        }
        Map<String, Object> spec = asObject(MiniJson.parse(Files.readString(specPath, StandardCharsets.UTF_8)));
        String name = str(spec, "name", specPath.getFileName().toString());
        String desc = str(spec, "description", "");
        List<Object> steps = asList(spec.get("steps"));
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"scenario\":").append(VoxelCDebugCli.quote(name))
                .append(",\"path\":").append(VoxelCDebugCli.quote(specPath.toString()))
                .append(",\"description\":").append(VoxelCDebugCli.quote(desc))
                .append(",\"stepCount\":").append(steps.size())
                .append(",\"steps\":[");
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> step = asObject(steps.get(i));
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"id\":").append(VoxelCDebugCli.quote(str(step, "id", "step_" + (i + 1))))
                    .append(",\"action\":").append(VoxelCDebugCli.quote(str(step, "action", "")));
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
            HttpClient http, int port, VoxelCDebugCli.InstanceInfo inst, Path instanceFile, Path repoRoot,
            List<String> args, PrintStream out, PrintStream err) throws Exception {
        if (args.contains("--list")) {
            return handleListOffline(repoRoot, args, out, err);
        }
        Path specPath = resolveScenarioPath(repoRoot, firstPositional(args));
        if (specPath == null) {
            err.println("Scenario JSON not found. Pass a file path or preset under tools/scenarios/ (e.g. forest_roundtrip_rd16, u1_watertight, quick_smoke).");
            return 2;
        }

        Map<String, Object> spec = asObject(MiniJson.parse(Files.readString(specPath, StandardCharsets.UTF_8)));
        String scenarioName = str(spec, "name", specPath.getFileName().toString());
        Map<String, Object> defaults = asObject(spec.get("defaults"));
        List<Object> rawSteps = asList(spec.get("steps"));
        if (rawSteps.isEmpty()) {
            err.println("Scenario JSON has no 'steps': " + specPath);
            return 2;
        }

        Set<String> onlyFilter = parseCsvFilter(VoxelCDebugCli.parseStrOpt(args, "--only", ""));
        boolean launch = args.contains("--launch");
        boolean keepRunning = args.contains("--keep-running");
        boolean failFast = !args.contains("--no-fail-fast") && bool(defaults, "failFast", true);
        boolean exportReproOnFail = args.contains("--export-repro-on-fail") || bool(defaults, "exportReproOnFail", false);
        int rd = VoxelCDebugCli.parseIntOpt(args, "--rd", integer(defaults, "rd", 0));
        String size = VoxelCDebugCli.parseStrOpt(args, "--size", str(defaults, "size", "1280x720"));
        boolean useVvl = args.contains("--vvl") || (!args.contains("--no-vvl") && bool(defaults, "vvl", true));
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
                launched = spawnClient(repoRoot, nonce, size, rd, useVvl);
                waitForInstanceFile(instanceFile, 150_000L);
                VoxelCDebugCli.InstanceInfo liveInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
                livePort = liveInst != null && liveInst.port() > 0 ? liveInst.port() : port;
                ByteArrayOutputStream sinkOut = new ByteArrayOutputStream();
                int readyCode = VoxelCDebugCli.handleWaitReady(
                        http, instanceFile, livePort, List.of("--timeout", "180"), launched, null,
                        new PrintStream(sinkOut, true, StandardCharsets.UTF_8), err);
                if (readyCode != 0) {
                    err.println("[SCENARIO_LAUNCH_FAILED] wait-ready exited with " + readyCode);
                    return readyCode;
                }
            }

            // Track live camera coordinates & baseline counters across steps
            double[] camPos = readCurrentCamera(http, livePort);
            for (int i = 0; i < rawSteps.size(); i++) {
                Map<String, Object> step = asObject(rawSteps.get(i));
                String stepId = str(step, "id", "step_" + (i + 1));
                if (!onlyFilter.isEmpty() && !onlyFilter.contains(stepId)) {
                    continue;
                }
                long t0 = System.nanoTime();
                StepResult res = executeStep(http, livePort, stepId, step, camPos, exportReproOnFail, err);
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
                VoxelCDebugCli.InstanceInfo tearInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
                if (tearInst == null) {
                    tearInst = inst;
                }
                try {
                    ByteArrayOutputStream sdOut = new ByteArrayOutputStream();
                    int sdCode = VoxelCDebugCli.handleShutdown(http, livePort, tearInst, instanceFile,
                            new PrintStream(sdOut, true, StandardCharsets.UTF_8), err);
                    teardownVerified = sdCode == 0
                            && sdOut.toString(StandardCharsets.UTF_8).contains("\"teardownVerified\":true");
                } catch (Exception ex) {
                    teardownVerified = false;
                    err.println("[SCENARIO_TEARDOWN_WARN] " + ex.getMessage());
                } finally {
                    if (launched != null && launched.isAlive()) {
                        launched.descendants().forEach(ProcessHandle::destroyForcibly);
                        launched.destroyForcibly();
                    }
                }
            }
        }

        boolean passed = !results.isEmpty() && allPassed && (!launch || keepRunning || teardownVerified);
        long totalMs = (System.nanoTime() - suiteStartNs) / 1_000_000L;
        String reportJson = formatReportJson(
                scenarioName, specPath, passed, launch, teardownVerified, abortedEarly, totalMs, results);
        if (!outArg.isBlank()) {
            Path outPath = Path.of(outArg).toAbsolutePath().normalize();
            if (outPath.getParent() != null) {
                Files.createDirectories(outPath.getParent());
            }
            Files.writeString(outPath, reportJson + "\n", StandardCharsets.UTF_8);
        }
        out.println(reportJson);
        if (!passed) {
            err.println("[SCENARIO_FAILED] Scenario '" + scenarioName + "' failed (" + results.size() + " step(s) run)");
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
            String reproPath) {
        StepResult withDurationMs(long ms) {
            return new StepResult(id, action, passed, ms, failures, summary, reproPath);
        }
    }

    private static StepResult executeStep(
            HttpClient http, int port, String stepId, Map<String, Object> step,
            double[] camPos, boolean exportReproOnFail, PrintStream err) throws Exception {
        String action = str(step, "action", "").toLowerCase(Locale.ROOT);
        List<String> failures = new ArrayList<>();
        String summary = "";
        String reproPath = "";

        String statusBefore = safeGetStatus(http, port);
        int vvlBefore = VoxelCDebugCli.extractInt(statusBefore, "vvlVoxelCErrorCount", 0);
        long lod0EvictBefore = VoxelCDebugCli.extractLong(statusBefore, "lod0PressureEvictionCount", 0L);
        long pausedRejectBefore = VoxelCDebugCli.extractLong(statusBefore, "pausedAdmissionRejectCount", 0L);
        long uploadFailBefore = VoxelCDebugCli.extractLong(statusBefore, "uploadFailedCount", 0L);

        switch (action) {
            case "config" -> {
                Map<String, Object> body = asObject(step.get("body"));
                HttpResponse<String> res = VoxelCDebugCli.post(http, port, "/api/config", MiniJson.stringify(body), 15);
                if (res.statusCode() != 200 || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("configHttp=" + res.statusCode());
                }
                summary = "config applied";
            }
            case "bookmark" -> {
                String id = str(step, "bookmark", str(step, "id", ""));
                HttpResponse<String> res = VoxelCDebugCli.post(
                        http, port, "/api/automation/bookmarks",
                        "{\"action\":\"goto\",\"id\":" + VoxelCDebugCli.quote(id) + "}", 45);
                if (res.statusCode() != 200 || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("bookmarkGoto(" + id + ")");
                }
                applySettle(http, port, str(step, "settle", "pendingZero"), integer(step, "settleTimeoutMs", 25_000));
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
                HttpResponse<String> res = VoxelCDebugCli.post(
                        http, port, "/api/automation/scenario", MiniJson.stringify(req), 45);
                if (res.statusCode() != 200 || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("scenario(" + preset + ")");
                }
                applySettle(http, port, str(step, "settle", "pendingZero"), integer(step, "settleTimeoutMs", 25_000));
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
                String poseBody = String.format(Locale.ROOT,
                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"fov\":%d,"
                                + "\"timeOfDay\":%d,\"weather\":%s,\"tickFreeze\":%s}",
                        x, y, z, yaw, pitch, integer(step, "fov", 70),
                        integer(step, "timeOfDay", 6000),
                        VoxelCDebugCli.quote(str(step, "weather", "clear")), tickFreeze);
                HttpResponse<String> res = VoxelCDebugCli.post(http, port, "/api/automation/pose", poseBody, 30);
                if (res.statusCode() != 200 || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("poseHttp=" + res.statusCode());
                }
                camPos[0] = x;
                camPos[1] = y;
                camPos[2] = z;
                applySettle(http, port, str(step, "settle", "pendingZero"), integer(step, "settleTimeoutMs", 25_000));
                summary = String.format(Locale.ROOT, "pose(%.1f,%.1f,%.1f yaw=%.0f)", x, y, z, yaw);
            }
            case "cmd" -> {
                String cmd = str(step, "command", "");
                HttpResponse<String> res = VoxelCDebugCli.post(
                        http, port, "/api/automation/command",
                        "{\"command\":" + VoxelCDebugCli.quote(cmd) + "}", 30);
                if (res.statusCode() != 200 || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("cmd(" + cmd + ")");
                }
                summary = "cmd=" + cmd;
            }
            case "world" -> {
                Map<String, Object> body = asObject(step.get("body"));
                HttpResponse<String> res = VoxelCDebugCli.post(
                        http, port, "/api/automation/world-action", MiniJson.stringify(body), 30);
                if (res.statusCode() != 200 || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("worldActionFailed");
                }
                summary = "worldAction";
            }
            case "flight" -> {
                summary = executeFlightStep(
                        http, port, step, camPos, vvlBefore, lod0EvictBefore, pausedRejectBefore, uploadFailBefore, failures);
            }
            case "probe" -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("schema", 1);
                body.put("frames", integer(step, "frames", 24));
                body.put("yawDegPerFrame", num(step, "yawDegPerFrame", 0.0));
                body.put("pitchDegPerFrame", num(step, "pitchDegPerFrame", 0.0));
                body.put("moveVecPerFrame", step.containsKey("moveVecPerFrame")
                        ? step.get("moveVecPerFrame") : List.of(0.0, 0.0, 0.0));
                body.put("settle", str(step, "settle", "steady"));
                body.put("oracles", step.containsKey("oracles")
                        ? step.get("oracles") : List.of("abaFlicker", "rotationalHole", "flash"));
                body.put("label", str(step, "label", stepId));
                HttpResponse<String> res = VoxelCDebugCli.post(
                        http, port, "/api/capture/probe", MiniJson.stringify(body), 65);
                String resp = res.body() == null ? "" : res.body();
                if (res.statusCode() != 200 || resp.contains("\"ok\":false") || resp.contains("\"passed\":false")) {
                    failures.add("probeFailed(aba=" + VoxelCDebugCli.extractInt(resp, "abaFlickerCount", -1)
                            + ",rotHole=" + VoxelCDebugCli.extractInt(resp, "rotationalHoleCount", -1)
                            + ",flash=" + VoxelCDebugCli.extractInt(resp, "flashCount", -1) + ")");
                }
                if (VoxelCDebugCli.extractInt(resp, "vvlVoxelCErrorCount", 0) > vvlBefore) {
                    failures.add("newVvlErrors");
                }
                summary = "probe frames=" + integer(step, "frames", 24);
            }
            case "frame-audit" -> {
                applySettle(http, port, str(step, "settle", "none"), integer(step, "settleTimeoutMs", 25_000));
                summary = executeFrameAuditStep(
                        http, port, stepId, step, vvlBefore, lod0EvictBefore, pausedRejectBefore, uploadFailBefore, failures);
            }
            case "compare" -> {
                String oracle = str(step, "oracle", "vanilla");
                String label = str(step, "label", stepId);
                String settle = str(step, "settle", "steady");
                String req = "{\"mode\":\"compare\",\"oracle\":" + VoxelCDebugCli.quote(oracle)
                        + ",\"label\":" + VoxelCDebugCli.quote(label)
                        + ",\"name\":" + VoxelCDebugCli.quote(label)
                        + ",\"settle\":" + VoxelCDebugCli.quote(settle) + ",\"autoXRay\":false}";
                HttpResponse<String> res = VoxelCDebugCli.post(http, port, "/api/capture/run", req, 65);
                if (res.statusCode() != 200 || (res.body() != null && res.body().contains("\"ok\":false"))) {
                    failures.add("compare(" + oracle + ")");
                }
                summary = "compare=" + oracle;
            }
            case "xray-batch" -> {
                List<Object> rawPixels = asList(step.get("pixels"));
                List<int[]> coords = new ArrayList<>(rawPixels.size());
                for (Object item : rawPixels) {
                    List<Object> pair = asList(item);
                    if (pair.size() >= 2) {
                        coords.add(new int[]{toInt(pair.get(0), 640), toInt(pair.get(1), 360)});
                    }
                }
                String st = safeGetStatus(http, port);
                int w = Math.max(1, VoxelCDebugCli.extractInt(st, "viewportWidth", 1280));
                int h = Math.max(1, VoxelCDebugCli.extractInt(st, "viewportHeight", 720));
                List<String> xrs = ProbeCommand.inspectPixels(http, port, coords, w, h);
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
                summary = "xrayBatch=" + xrs.size() + " nonSky=" + nonSky;
            }
            case "export-repro" -> {
                reproPath = exportRepro(http, port, str(step, "label", stepId), str(step, "mode", "SCRUBBED_CI"));
                if (reproPath.isEmpty()) {
                    failures.add("exportReproFailed");
                }
                summary = "repro=" + reproPath;
            }
            default -> failures.add("unknownAction(" + action + ")");
        }

        boolean passed = failures.isEmpty();
        if (!passed && (exportReproOnFail || bool(step, "exportReproOnFail", false)) && reproPath.isEmpty()) {
            reproPath = exportRepro(http, port, "fail_" + stepId, "SCRUBBED_CI");
            if (!reproPath.isEmpty()) {
                err.println("[SCENARIO_REPRO_EXPORTED] step=" + stepId + " bundle=" + reproPath);
            }
        }
        return new StepResult(stepId, action, passed, 0L, List.copyOf(failures), summary, reproPath);
    }

    private static String executeFlightStep(
            HttpClient http, int port, Map<String, Object> step, double[] camPos,
            int vvlBefore, long lod0EvictBefore, long pausedRejectBefore, long uploadFailBefore,
            List<String> failures) throws Exception {
        updateCameraPos(http, port, camPos);
        double x = num(step, "x", camPos[0]);
        double y = num(step, "y", camPos[1]);
        double z = num(step, "z", camPos[2]);
        double yaw = num(step, "yaw", 15.0);
        double pitch = num(step, "pitch", 12.0);
        double speed = Math.max(1.0, num(step, "speed", 30.0));
        int seconds = Math.max(2, integer(step, "seconds", 10));
        boolean roundtrip = bool(step, "roundtrip", false);
        long stepMs = Math.max(50L, integer(step, "stepMs", 100));
        double stepDist = speed * (stepMs / 1000.0);
        int legs = roundtrip ? 2 : 1;
        int stepsPerLeg = Math.max(1, (int) Math.round((seconds * 1000.0) / stepMs));

        long skipUpTo = queryLatestMetricFrame(http, port);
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
                String pose = String.format(Locale.ROOT,
                        "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"tickFreeze\":false}",
                        x, y, z, legYaw, pitch);
                VoxelCDebugCli.post(http, port, "/api/automation/pose", pose, 15);
                if ((i % 2) == 0) {
                    pollMetricsInto(http, port, samples, skipUpTo);
                }
                if ((i % 5) == 0) {
                    String st = safeGetStatus(http, port);
                    if (st.contains("\"arenaPaused\":true")) {
                        anyArenaPaused = true;
                    }
                    peakPoolUtil = Math.max(peakPoolUtil, extractDouble(st, "arenaMaxPoolUtil", 0.0));
                    peakGenPct = Math.max(peakGenPct, VoxelCDebugCli.extractInt(st, "generalPoolUtilPct", 0));
                }
                long elapsed = (System.nanoTime() - t0) / 1_000_000L;
                if (elapsed < stepMs) {
                    Thread.sleep(stepMs - elapsed);
                }
            }
        }
        camPos[0] = x;
        camPos[1] = y;
        camPos[2] = z;
        applySettle(http, port, str(step, "settle", "drain"), integer(step, "settleTimeoutMs", 1500));

        String stEnd = safeGetStatus(http, port);
        if (stEnd.contains("\"arenaPaused\":true")) {
            anyArenaPaused = true;
        }
        peakPoolUtil = Math.max(peakPoolUtil, extractDouble(stEnd, "arenaMaxPoolUtil", 0.0));
        peakGenPct = Math.max(peakGenPct, VoxelCDebugCli.extractInt(stEnd, "generalPoolUtilPct", 0));
        long deltaLod0Evict = Math.max(0L, VoxelCDebugCli.extractLong(stEnd, "lod0PressureEvictionCount", lod0EvictBefore) - lod0EvictBefore);
        long deltaPausedRejects = Math.max(0L, VoxelCDebugCli.extractLong(stEnd, "pausedAdmissionRejectCount", pausedRejectBefore) - pausedRejectBefore);
        long deltaUploadFails = Math.max(0L, VoxelCDebugCli.extractLong(stEnd, "uploadFailedCount", uploadFailBefore) - uploadFailBefore);
        int deltaVvl = Math.max(0, VoxelCDebugCli.extractInt(stEnd, "vvlVoxelCErrorCount", vvlBefore) - vvlBefore);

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

        Set<String> checks = stringSet(step.get("checks"));
        if (checks.contains("zeroArenaPause") && (anyArenaPaused || deltaPausedRejects > 0L)) {
            failures.add("arenaPaused(any=" + anyArenaPaused + ",rejects=" + deltaPausedRejects + ",peakGenPct=" + peakGenPct + ")");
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
        int maxGenPct = integer(step, "maxGeneralPoolPct", -1);
        if (maxGenPct > 0 && peakGenPct > maxGenPct) {
            failures.add("peakGenPoolPct=" + peakGenPct + ">" + maxGenPct);
        }
        double minLow1Pct = num(step, "minOnePercentLowFps", -1.0);
        if (minLow1Pct > 0.0 && samples.size() >= 30 && low1Pct < minLow1Pct) {
            failures.add(String.format(Locale.ROOT, "onePctLow=%.1f<%.1f", low1Pct, minLow1Pct));
        }
        double maxRtP99 = num(step, "maxRtP99Ms", -1.0);
        if (maxRtP99 > 0.0 && samples.size() >= 30 && rtP99 > maxRtP99) {
            failures.add(String.format(Locale.ROOT, "rtP99=%.2f>%.2f", rtP99, maxRtP99));
        }

        return String.format(Locale.ROOT,
                "flight(%s %ds@%.0fm/s samples=%d 1%%low=%.1f rtP99=%.2fms peakUtil=%.2f peakGen=%d%% lod0Evict=%d)",
                roundtrip ? "roundtrip" : "oneway", seconds * legs, speed,
                samples.size(), low1Pct, rtP99, peakPoolUtil, peakGenPct, deltaLod0Evict);
    }

    private static String executeFrameAuditStep(
            HttpClient http, int port, String stepId, Map<String, Object> step,
            int vvlBefore, long lod0EvictBefore, long pausedRejectBefore, long uploadFailBefore,
            List<String> failures) throws Exception {
        String label = str(step, "label", stepId);
        HttpResponse<String> res = VoxelCDebugCli.post(
                http, port, "/api/inspect/frame-audit",
                "{\"label\":" + VoxelCDebugCli.quote(label) + "}", 65);
        String audit = res.body() == null ? "" : res.body();
        if (res.statusCode() != 200 || !audit.contains("\"ok\":true")) {
            failures.add("frameAuditHttp=" + res.statusCode());
            return "frame-audit failed";
        }
        String st = safeGetStatus(http, port);
        Set<String> checks = stringSet(step.get("checks"));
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
        if ((checkAllDefault || checks.contains("zeroInsideRdMacro")) && (insideRdMacro > 0 || insideRdVram > 0)) {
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
        int disallowedSlots = VoxelCDebugCli.extractInt(audit, "disallowedLodSlotCount", 0);
        int disallowedPx = VoxelCDebugCli.extractInt(audit, "disallowedLodPixelCount", 0);
        if ((checkAllDefault || checks.contains("maxActiveLod")) && (disallowedSlots > 0 || disallowedPx > 0)) {
            failures.add("disallowedLod(slots=" + disallowedSlots + ",px=" + disallowedPx + ")");
        }
        int staleLod0Slots = VoxelCDebugCli.extractInt(audit, "outsideRdStaleLod0SlotCount", 0);
        int staleLod0Px = VoxelCDebugCli.extractInt(audit, "outsideRdStaleLod0PixelCount", 0);
        if ((checkAllDefault || checks.contains("zeroStaleLod0")) && (staleLod0Slots > 0 || staleLod0Px > 0)) {
            failures.add("outsideRdStaleLod0(slots=" + staleLod0Slots + ",px=" + staleLod0Px + ")");
        }
        int mixedCols = VoxelCDebugCli.extractInt(audit, "mixedLodColumnCount", 0);
        int ringMismatch = VoxelCDebugCli.extractInt(audit, "lodRingMismatchSlotCount", 0);
        if ((checkAllDefault || checks.contains("zeroMixedLod")) && (mixedCols > 0 || ringMismatch > 0)) {
            failures.add("lodPatchwork(mixedCols=" + mixedCols + ",ringMismatch=" + ringMismatch + ")");
        }
        int insideRdEvicted = VoxelCDebugCli.extractInt(audit, "insideRdEvictedSectionCount", 0);
        if ((checkAllDefault || checks.contains("zeroInsideRdEvicted")) && insideRdEvicted > 0) {
            failures.add("insideRdEvictedSections=" + insideRdEvicted);
        }
        if (checks.contains("zeroArenaPause")) {
            long deltaRej = Math.max(0L, VoxelCDebugCli.extractLong(st, "pausedAdmissionRejectCount", pausedRejectBefore) - pausedRejectBefore);
            if (st.contains("\"arenaPaused\":true") || deltaRej > 0L) {
                failures.add("arenaPaused(rejects=" + deltaRej + ")");
            }
        }
        if (checks.contains("zeroLod0Evict")) {
            long deltaEv = Math.max(0L, VoxelCDebugCli.extractLong(st, "lod0PressureEvictionCount", lod0EvictBefore) - lod0EvictBefore);
            if (deltaEv > 0L) {
                failures.add("lod0Evictions=" + deltaEv);
            }
        }
        if (checks.contains("zeroUploadFail")) {
            long deltaFail = Math.max(0L, VoxelCDebugCli.extractLong(st, "uploadFailedCount", uploadFailBefore) - uploadFailBefore);
            if (deltaFail > 0L) {
                failures.add("uploadFailures=" + deltaFail);
            }
        }
        if (checks.contains("zeroVvl") && VoxelCDebugCli.extractInt(st, "vvlVoxelCErrorCount", vvlBefore) > vvlBefore) {
            failures.add("newVvlErrors");
        }
        if (checks.contains("zeroLocalMem")) {
            String isa = VoxelCDebugCli.get(http, port, "/api/shader-isa", 20).body();
            long localMem = maxLocalMem(isa);
            if (localMem > 0L) {
                failures.add("localMemBytes=" + localMem);
            }
        }
        return String.format(Locale.ROOT,
                "audit(terrainPx=%d holes=%d moats=%d disLod=%d staleL0=%d mixed=%d ringMis=%d rdEvict=%d)",
                terrainPx, holes, moats, disallowedSlots, staleLod0Slots, mixedCols, ringMismatch, insideRdEvicted);
    }

    private static void applySettle(HttpClient http, int port, String settle, int timeoutMs) throws Exception {
        switch (settle == null ? "none" : settle.toLowerCase(Locale.ROOT)) {
            case "pendingzero", "pending-zero" -> ProbeCommand.waitForPendingZero(http, port, timeoutMs);
            case "steady" -> VoxelCDebugCli.post(http, port, "/api/automation/await-steady", "{\"minSteadyFrames\":3}", 35);
            case "drain" -> ProbeCommand.awaitPoseDrain(http, port, Math.max(300L, timeoutMs));
            default -> {
                // none
            }
        }
    }

    private static String exportRepro(HttpClient http, int port, String label, String mode) {
        try {
            String body = "{\"label\":" + VoxelCDebugCli.quote(label)
                    + ",\"mode\":" + VoxelCDebugCli.quote(mode)
                    + ",\"hiZMode\":\"SINGLE_FRAME_HIZ0\",\"maxSections\":16}";
            HttpResponse<String> res = VoxelCDebugCli.post(http, port, "/api/capture/repro", body, 60);
            String resp = res.body() == null ? "" : res.body();
            if (res.statusCode() == 200 && !resp.contains("\"ok\":false")) {
                Matcher m = Pattern.compile("\"(?:outputPath|bundlePath|path)\"\\s*:\\s*\"([^\"]+)\"").matcher(resp);
                return m.find() ? m.group(1) : "exported:" + label;
            }
        } catch (Exception _) {
            // Best effort repro export
        }
        return "";
    }

    private static double[] readCurrentCamera(HttpClient http, int port) {
        double[] pos = {0.5, 132.0, 0.5};
        updateCameraPos(http, port, pos);
        return pos;
    }

    private static void updateCameraPos(HttpClient http, int port, double[] pos) {
        String st = safeGetStatus(http, port);
        double cx = extractDouble(st, "camX", Double.NaN);
        double cy = extractDouble(st, "camY", Double.NaN);
        double cz = extractDouble(st, "camZ", Double.NaN);
        if (Double.isFinite(cx) && Double.isFinite(cy) && Double.isFinite(cz)) {
            pos[0] = cx;
            pos[1] = cy;
            pos[2] = cz;
        }
    }

    private static String safeGetStatus(HttpClient http, int port) {
        try {
            HttpResponse<String> res = VoxelCDebugCli.get(http, port, "/api/automation/status", 10);
            return res.body() == null ? "" : res.body();
        } catch (Exception _) {
            return "";
        }
    }

    private static long queryLatestMetricFrame(HttpClient http, int port) {
        try {
            String body = VoxelCDebugCli.get(http, port, "/api/metrics", 10).body();
            if (body == null) return -1L;
            long max = -1L;
            Matcher m = METRIC_SAMPLE_PATTERN.matcher(body);
            while (m.find()) {
                max = Math.max(max, Long.parseLong(m.group(1)));
            }
            return max;
        } catch (Exception _) {
            return -1L;
        }
    }

    private static void pollMetricsInto(HttpClient http, int port, Map<Long, double[]> out, long skipUpTo) {
        try {
            String body = VoxelCDebugCli.get(http, port, "/api/metrics", 10).body();
            if (body == null) return;
            Matcher m = METRIC_SAMPLE_PATTERN.matcher(body);
            while (m.find()) {
                long fi = Long.parseLong(m.group(1));
                if (fi <= skipUpTo) continue;
                double interval = "null".equals(m.group(2)) ? 0.0 : Double.parseDouble(m.group(2));
                double cpu = Double.parseDouble(m.group(3));
                out.putIfAbsent(fi, new double[]{interval, cpu});
            }
        } catch (Exception _) {
            // Transient poll hiccup ignored
        }
    }

    private static long maxLocalMem(String isaJson) {
        if (isaJson == null) return 0L;
        long max = 0L;
        Matcher m = Pattern.compile("\"(?:explicitSpillBytes|localMemoryBytes)\"\\s*:\\s*(\\d+)").matcher(isaJson);
        while (m.find()) {
            max = Math.max(max, Long.parseLong(m.group(1)) & 0xFFFFFFFFL);
        }
        return max;
    }

    private static Process spawnClient(Path repoRoot, String nonce, String size, int rd, boolean useVvl) throws IOException {
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String gradle = win ? repoRoot.resolve("gradlew.bat").toString() : "./gradlew";
        String task = useVvl ? ":voxelc-adapter:runClientVvl" : ":voxelc-adapter:runClientWithAgent";
        List<String> cmd = new ArrayList<>(List.of(
                gradle, task,
                "-Dvoxelc.automation=true",
                "-Dvoxelc.automationSize=" + size,
                "-Dvoxelc.e2a.nonce=" + nonce,
                "-Dvoxelc.e2a.parentPid=" + ProcessHandle.current().pid(),
                "--max-workers=2"));
        if (rd > 0) {
            cmd.add("-Dvoxelc.automation.renderDistance=" + rd);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repoRoot.toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        return pb.start();
    }

    private static void waitForInstanceFile(Path file, long timeoutMs) throws InterruptedException {
        for (long end = System.currentTimeMillis() + timeoutMs; System.currentTimeMillis() < end; ) {
            if (VoxelCDebugCli.readInstanceInfo(file) != null) {
                return;
            }
            Thread.sleep(400L);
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
        Path preset = repoRoot.resolve("tools/scenarios").resolve(raw.endsWith(".json") ? raw : (raw + ".json"));
        return Files.isRegularFile(preset) ? preset.toAbsolutePath().normalize() : null;
    }

    private static String formatReportJson(
            String name, Path path, boolean passed, boolean launched, boolean teardownVerified,
            boolean abortedEarly, long totalMs, List<StepResult> results) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ok\":").append(passed)
                .append(",\"passed\":").append(passed)
                .append(",\"scenario\":").append(VoxelCDebugCli.quote(name))
                .append(",\"path\":").append(VoxelCDebugCli.quote(path.toString()))
                .append(",\"launched\":").append(launched)
                .append(",\"teardownVerified\":").append(teardownVerified)
                .append(",\"abortedEarly\":").append(abortedEarly)
                .append(",\"totalDurationMs\":").append(totalMs)
                .append(",\"steps\":[");
        for (int i = 0; i < results.size(); i++) {
            StepResult r = results.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(VoxelCDebugCli.quote(r.id()))
                    .append(",\"action\":").append(VoxelCDebugCli.quote(r.action()))
                    .append(",\"passed\":").append(r.passed())
                    .append(",\"durationMs\":").append(r.durationMs())
                    .append(",\"summary\":").append(VoxelCDebugCli.quote(r.summary()));
            if (!r.reproPath().isEmpty()) {
                sb.append(",\"reproPath\":").append(VoxelCDebugCli.quote(r.reproPath()));
            }
            sb.append(",\"failures\":[");
            for (int j = 0; j < r.failures().size(); j++) {
                if (j > 0) sb.append(',');
                sb.append(VoxelCDebugCli.quote(r.failures().get(j)));
            }
            sb.append("]}");
        }
        sb.append("]}");
        return sb.toString();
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
            case "--list", "--launch", "--keep-running", "--no-fail-fast",
                    "--vvl", "--no-vvl", "--export-repro-on-fail" -> true;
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

    private static String str(Map<String, Object> m, String key, String def) {
        Object v = m.get(key);
        return v instanceof String s ? s : def;
    }

    private static boolean bool(Map<String, Object> m, String key, boolean def) {
        Object v = m.get(key);
        return v instanceof Boolean b ? b : def;
    }

    private static int integer(Map<String, Object> m, String key, int def) {
        return toInt(m.get(key), def);
    }

    private static int toInt(Object v, int def) {
        return v instanceof Number n ? n.intValue() : def;
    }

    private static double num(Map<String, Object> m, String key, double def) {
        Object v = m.get(key);
        return v instanceof Number n ? n.doubleValue() : def;
    }

    private static Set<String> stringSet(Object o) {
        Set<String> out = new LinkedHashSet<>();
        for (Object item : asList(o)) {
            if (item instanceof String s && !s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private static double extractDouble(String json, String key, double def) {
        if (json == null) return def;
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)").matcher(json);
        return m.find() ? Double.parseDouble(m.group(1)) : def;
    }

    /** Minimal strict RFC 8259 JSON parser & serializer (zero external dependencies for JDK 25 tools). */
    static final class MiniJson {
        private final String src;
        private int pos;

        private MiniJson(String src) {
            this.src = src == null ? "" : src;
        }

        static Object parse(String text) {
            MiniJson p = new MiniJson(text);
            Object val = p.parseValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException("Unexpected trailing JSON content at offset " + p.pos);
            }
            return val;
        }

        @SuppressWarnings("unchecked")
        static String stringify(Object val) {
            if (val == null) return "null";
            if (val instanceof String s) return VoxelCDebugCli.quote(s);
            if (val instanceof Boolean || val instanceof Number) return val.toString();
            if (val instanceof Map<?, ?> m) {
                StringBuilder sb = new StringBuilder("{");
                boolean first = true;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append(VoxelCDebugCli.quote(String.valueOf(e.getKey())))
                            .append(':').append(stringify(e.getValue()));
                }
                return sb.append('}').toString();
            }
            if (val instanceof List<?> l) {
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < l.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(stringify(l.get(i)));
                }
                return sb.append(']').toString();
            }
            return VoxelCDebugCli.quote(String.valueOf(val));
        }

        private Object parseValue() {
            skipWs();
            if (pos >= src.length()) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> expectLiteral("true", Boolean.TRUE);
                case 'f' -> expectLiteral("false", Boolean.FALSE);
                case 'n' -> expectLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < src.length()) {
                skipWs();
                String key = parseString();
                skipWs();
                if (pos >= src.length() || src.charAt(pos++) != ':') {
                    throw new IllegalArgumentException("Expected ':' at offset " + pos);
                }
                map.put(key, parseValue());
                skipWs();
                if (pos >= src.length()) throw new IllegalArgumentException("Unterminated JSON object");
                char sep = src.charAt(pos++);
                if (sep == '}') return map;
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or '}' at offset " + (pos - 1));
            }
            throw new IllegalArgumentException("Unterminated JSON object");
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < src.length()) {
                list.add(parseValue());
                skipWs();
                if (pos >= src.length()) throw new IllegalArgumentException("Unterminated JSON array");
                char sep = src.charAt(pos++);
                if (sep == ']') return list;
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or ']' at offset " + (pos - 1));
            }
            throw new IllegalArgumentException("Unterminated JSON array");
        }

        private String parseString() {
            if (pos >= src.length() || src.charAt(pos++) != '"') {
                throw new IllegalArgumentException("Expected '\"' at offset " + pos);
            }
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= src.length()) throw new IllegalArgumentException("Incomplete escape sequence");
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            String hex = src.substring(pos, pos + 4);
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < src.length() && src.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    if ((c == '+' || c == '-') && pos > start
                            && src.charAt(pos - 1) != 'e' && src.charAt(pos - 1) != 'E') {
                        break;
                    }
                    isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            String tok = src.substring(start, pos);
            if (tok.isEmpty()) throw new IllegalArgumentException("Expected JSON value at offset " + start);
            return isFloat ? Double.parseDouble(tok) : Long.parseLong(tok);
        }

        private Object expectLiteral(String lit, Object val) {
            if (!src.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Expected '" + lit + "' at offset " + pos);
            }
            pos += lit.length();
            return val;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
