import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cold unbaked-frontier high-speed backward flight oracle ({@code COLD_BACKWARD_FRONTIER}) and
 * lightweight recorded flight-track replayer ({@code flight-replay}).
 */
final class ColdFrontierAndFlightCommand {

    static final double DEFAULT_ORIGIN_X = 2400.0;
    static final double DEFAULT_ORIGIN_Y = 140.0;
    static final double DEFAULT_ORIGIN_Z = 2400.0;
    static final double DEFAULT_COLD_SPEED_MPS = 75.0;
    static final double DEFAULT_COLD_DURATION_SEC = 7.0;

    private ColdFrontierAndFlightCommand() {
    }

    static double[] parseOriginOpt(List<String> args, double[] def) {
        String raw = VoxelCDebugCli.parseStrOpt(args, "--origin", "");
        if (raw.isBlank()) {
            return def;
        }
        String[] parts = raw.split(",");
        if (parts.length != 3) {
            throw new IllegalArgumentException("--origin must be X,Y,Z (got " + raw + ")");
        }
        double[] out = new double[3];
        for (int i = 0; i < 3; i++) {
            out[i] = Double.parseDouble(parts[i].trim());
            if (!Double.isFinite(out[i])) {
                throw new IllegalArgumentException("--origin coordinates must be finite");
            }
        }
        return out;
    }

    static ProbeCommand.SemanticOutcome runColdBackwardFrontierProbe(
            HttpClient http, int port, double[] origin, double speedMps, double durationSec,
            boolean reportOnly, long stepMs) throws Exception {
        double ox = origin != null && origin.length >= 3 ? origin[0] : DEFAULT_ORIGIN_X;
        double oy = origin != null && origin.length >= 3 ? origin[1] : DEFAULT_ORIGIN_Y;
        double oz = origin != null && origin.length >= 3 ? origin[2] : DEFAULT_ORIGIN_Z;
        double speed = Math.max(30.0, speedMps);
        double dur = Math.clamp(durationSec, 1.0, 20.0);
        int totalSteps = Math.max(6, (int) Math.round(dur * 10.0));
        double yaw = 35.0;
        double pitch = 24.0;

        ProbeCommand.setPoseOnly(http, port, ox, oy, oz, yaw, pitch, false);
        if (stepMs > 0L) {
            Thread.sleep(Math.min(250L, stepMs * 2L));
        }

        String startSt = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
        int vvlStart = VoxelCDebugCli.extractInt(startSt, "vvlVoxelCErrorCount", 0);
        int pendingStart = Math.max(0, VoxelCDebugCli.extractInt(startSt, "terrainPendingCount", 0));
        int pendingPeak = pendingStart;
        int pendingEnd = pendingStart;
        int maxOverdueLod1 = Math.max(0, VoxelCDebugCli.extractInt(startSt, "horizonOverdueLod1Count", 0));
        int maxDirtyRegions = Math.max(0, VoxelCDebugCli.extractInt(startSt, "vclodDirtyRegions", 0));
        int prevResident = VoxelCDebugCli.extractInt(startSt, "residentSections", -1);
        int minResident = prevResident >= 0 ? prevResident : Integer.MAX_VALUE;
        int maxResidentDrop = 0;

        int abaMax = 0;
        int flashMax = 0;
        int rotHoleMax = 0;
        int probesChecked = 0;
        int probeFailures = 0;
        int stepsSampled = 0;
        int vvlMax = vvlStart;
        long firstLagMs = -1L;
        long lastLagMs = -1L;
        long flightStartNs = System.nanoTime();

        double stepDist = speed * 0.1;
        double[] backStep = VisualOracleProbes.computeBackwardFlightVector(yaw, stepDist);
        double[] backPerFrame = VisualOracleProbes.computeBackwardFlightVector(yaw, speed / 60.0);
        double x = ox;
        double z = oz;

        int cp1 = Math.max(2, totalSteps / 4);
        int cp2 = Math.max(cp1 + 1, totalSteps / 2);
        int cp3 = Math.max(cp2 + 1, (3 * totalSteps) / 4);

        for (int i = 1; i <= totalSteps; i++) {
            long t0 = System.nanoTime();
            x += backStep[0];
            z += backStep[1];
            VoxelCDebugCli.post(http, port, "/api/automation/pose", String.format(Locale.ROOT,
                    "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"tickFreeze\":false}",
                    x, oy, z, yaw, pitch), 15);
            String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
            stepsSampled++;
            int pending = Math.max(0, VoxelCDebugCli.extractInt(st, "terrainPendingCount", 0));
            int overdue = Math.max(0, VoxelCDebugCli.extractInt(st, "horizonOverdueLod1Count", 0));
            int dirty = Math.max(0, VoxelCDebugCli.extractInt(st, "vclodDirtyRegions", 0));
            int res = VoxelCDebugCli.extractInt(st, "residentSections", -1);
            vvlMax = Math.max(vvlMax, VoxelCDebugCli.extractInt(st, "vvlVoxelCErrorCount", vvlStart));
            pendingPeak = Math.max(pendingPeak, pending);
            pendingEnd = pending;
            maxOverdueLod1 = Math.max(maxOverdueLod1, overdue);
            maxDirtyRegions = Math.max(maxDirtyRegions, dirty);
            if (res >= 0) {
                minResident = Math.min(minResident, res);
                if (prevResident >= 0 && res < prevResident) {
                    maxResidentDrop = Math.max(maxResidentDrop, prevResident - res);
                }
                prevResident = res;
            }
            if (pending > 0 || overdue > 0) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - flightStartNs) / 1_000_000L);
                if (firstLagMs < 0L) {
                    firstLagMs = elapsedMs;
                }
                lastLagMs = elapsedMs;
            }

            if (i == cp1 || i == cp2 || i == cp3) {
                String probeReq = String.format(Locale.ROOT,
                        "{\"schema\":1,\"frames\":32,\"yawDegPerFrame\":0.0,\"pitchDegPerFrame\":0.0,"
                                + "\"moveVecPerFrame\":[%.4f,0.0,%.4f],\"settle\":\"none\","
                                + "\"oracles\":[\"abaFlicker\",\"flash\",\"rotationalHole\"],\"label\":%s}",
                        backPerFrame[0], backPerFrame[1], VoxelCDebugCli.quote("cold_back_cp" + i));
                ProbeSample sample = parseProbeResponse(
                        VoxelCDebugCli.post(http, port, "/api/capture/probe", probeReq, 65));
                if (sample.parsed()) {
                    probesChecked++;
                    abaMax = Math.max(abaMax, sample.abaFlicker());
                    flashMax = Math.max(flashMax, sample.flash());
                    rotHoleMax = Math.max(rotHoleMax, sample.rotationalHole());
                }
                if (sample.failed()) {
                    probeFailures++;
                }
                x += backPerFrame[0] * 32.0;
                z += backPerFrame[1] * 32.0;
            }
            if (stepMs > 0L) {
                long usedMs = (System.nanoTime() - t0) / 1_000_000L;
                if (usedMs < stepMs) {
                    Thread.sleep(stepMs - usedMs);
                }
            }
        }

        if (minResident == Integer.MAX_VALUE) {
            minResident = -1;
        }
        long bakeLagMs = firstLagMs >= 0L ? Math.max(0L, lastLagMs - firstLagMs) : 0L;
        int vvlErrors = Math.max(0, vvlMax - vvlStart);
        String pendingTrend = pendingPeak > pendingStart && pendingEnd < pendingPeak
                ? "spiked_and_draining"
                : (pendingEnd > pendingStart ? "growing" : "steady");
        boolean strictPassed = stepsSampled >= totalSteps
                && probesChecked >= 2
                && probeFailures == 0
                && abaMax == 0
                && flashMax == 0
                && rotHoleMax == 0
                && vvlErrors == 0;
        boolean passed = reportOnly ? (stepsSampled > 0 && probesChecked > 0) : strictPassed;
        String json = String.format(Locale.ROOT,
                "{\"id\":\"COLD_BACKWARD_FRONTIER\",\"passed\":%s,\"strictPassed\":%s,\"reportOnly\":%s,"
                        + "\"origin\":[%.1f,%.1f,%.1f],\"speedMps\":%.1f,\"durationSec\":%.1f,"
                        + "\"stepsSampled\":%d,\"probesChecked\":%d,\"probeFailures\":%d,"
                        + "\"abaFlickerMax\":%d,\"flashMax\":%d,\"rotHoleMax\":%d,"
                        + "\"maxOverdueLod1\":%d,\"minResidentSections\":%d,\"maxDirtyRegions\":%d,"
                        + "\"pendingStart\":%d,\"pendingPeak\":%d,\"pendingEnd\":%d,\"pendingTrend\":%s,"
                        + "\"bakeLagMs\":%d,\"residentDeltaMaxDrop\":%d,\"vvlErrors\":%d}",
                passed, strictPassed, reportOnly, ox, oy, oz, speed, dur,
                stepsSampled, probesChecked, probeFailures,
                abaMax, flashMax, rotHoleMax, maxOverdueLod1, minResident, maxDirtyRegions,
                pendingStart, pendingPeak, pendingEnd, VoxelCDebugCli.quote(pendingTrend),
                bakeLagMs, maxResidentDrop, vvlErrors);
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static int handleFlightReplay(
            HttpClient http, int port, Path repoRoot, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        return handleFlightReplay(http, port, repoRoot, args, out, err, Long.MAX_VALUE);
    }

    static int handleFlightReplay(
            HttpClient http, int port, Path repoRoot, List<String> args,
            PrintStream out, PrintStream err, long maxSleepCapMs) throws Exception {
        List<String> pos = VoxelCDebugCli.positionalArgs(args);
        if (pos.isEmpty()) {
            err.println("Usage: flight-replay <name|path.json> [--probe] [--speed-scale 1.0]");
            return 2;
        }
        boolean runProbes = args.contains("--probe");
        double speedScale = Double.parseDouble(VoxelCDebugCli.parseStrOpt(args, "--speed-scale", "1.0"));
        if (!Double.isFinite(speedScale) || speedScale <= 0.0) {
            throw new IllegalArgumentException("--speed-scale must be > 0");
        }
        String target = pos.getFirst();
        Path trackPath = Path.of(target);
        if (!Files.isRegularFile(trackPath)) {
            String safe = target.endsWith(".json") ? target : target + ".json";
            trackPath = repoRoot.resolve("voxelc-adapter/run/voxelc-automation/flights").resolve(safe);
        }
        if (!Files.isRegularFile(trackPath)) {
            err.println("[FLIGHT_NOT_FOUND] Track not found: " + trackPath);
            return 1;
        }

        Map<String, Object> root = CliSupport.parseJsonObject(Files.readString(trackPath, StandardCharsets.UTF_8));
        String name = CliSupport.jsonStr(root, "name", trackPath.getFileName().toString());
        List<Object> kfs = CliSupport.jsonList(root, "keyframes");
        if (kfs.isEmpty()) {
            err.println("[FLIGHT_EMPTY] No keyframes in track: " + trackPath);
            return 1;
        }

        int probesRun = 0;
        int probeFailures = 0;
        int abaMax = 0;
        int flashMax = 0;
        int rotHoleMax = 0;
        long prevT = 0L;
        long lastProbeT = 0L;

        for (int i = 0; i < kfs.size(); i++) {
            @SuppressWarnings("unchecked")
            Map<String, Object> kf = kfs.get(i) instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            long tMs = CliSupport.jsonLong(kf, "tMs", i * 50L);
            if (i > 0 && tMs > prevT) {
                long sleepMs = Math.min(maxSleepCapMs, Math.round((tMs - prevT) / speedScale));
                if (sleepMs > 0L) {
                    Thread.sleep(sleepMs);
                }
            }
            prevT = tMs;
            String pose = String.format(Locale.ROOT,
                    "{\"x\":%.4f,\"y\":%.4f,\"z\":%.4f,\"yaw\":%.3f,\"pitch\":%.3f,\"tickFreeze\":false}",
                    CliSupport.jsonDouble(kf, "x", 0.0),
                    CliSupport.jsonDouble(kf, "y", 64.0),
                    CliSupport.jsonDouble(kf, "z", 0.0),
                    CliSupport.jsonDouble(kf, "yaw", 0.0),
                    CliSupport.jsonDouble(kf, "pitch", 0.0));
            VoxelCDebugCli.post(http, port, "/api/automation/pose", pose, 15);
            if (runProbes && i > 0 && ((tMs - lastProbeT) >= 2000L || i == kfs.size() - 1)) {
                lastProbeT = tMs;
                String req = "{\"schema\":1,\"frames\":16,\"yawDegPerFrame\":0.0,\"pitchDegPerFrame\":0.0,"
                        + "\"moveVecPerFrame\":[0.0,0.0,0.0],\"settle\":\"none\","
                        + "\"oracles\":[\"abaFlicker\",\"flash\",\"rotationalHole\"],\"label\":"
                        + VoxelCDebugCli.quote("flight_" + name + "_" + i) + "}";
                ProbeSample sample = parseProbeResponse(
                        VoxelCDebugCli.post(http, port, "/api/capture/probe", req, 65));
                if (sample.parsed()) {
                    probesRun++;
                    abaMax = Math.max(abaMax, sample.abaFlicker());
                    flashMax = Math.max(flashMax, sample.flash());
                    rotHoleMax = Math.max(rotHoleMax, sample.rotationalHole());
                }
                if (sample.failed()) {
                    probeFailures++;
                }
            }
        }
        boolean ok = !runProbes || (probesRun > 0 && probeFailures == 0 && abaMax == 0 && flashMax == 0 && rotHoleMax == 0);
        out.println(String.format(Locale.ROOT,
                "{\"ok\":%s,\"track\":%s,\"keyframes\":%d,\"speedScale\":%.2f,"
                        + "\"probed\":%s,\"probesRun\":%d,\"probeFailures\":%d,"
                        + "\"abaFlickerMax\":%d,\"flashMax\":%d,\"rotHoleMax\":%d}",
                ok, VoxelCDebugCli.quote(name), kfs.size(), speedScale,
                runProbes, probesRun, probeFailures, abaMax, flashMax, rotHoleMax));
        return ok ? 0 : 1;
    }

    private record ProbeSample(boolean parsed, boolean failed, int abaFlicker, int flash, int rotationalHole) {
    }

    private static ProbeSample parseProbeResponse(HttpResponse<String> httpResp) {
        if (httpResp == null || httpResp.statusCode() < 200 || httpResp.statusCode() >= 300) {
            return new ProbeSample(false, true, 0, 0, 0);
        }
        String body = httpResp.body();
        int abaRaw = VoxelCDebugCli.extractInt(body, "abaFlickerCount", -1);
        int flRaw = VoxelCDebugCli.extractInt(body, "flashCount", -1);
        int rotRaw = VoxelCDebugCli.extractInt(body, "rotationalHoleCount", -1);
        if (abaRaw < 0 && flRaw < 0 && rotRaw < 0) {
            return new ProbeSample(false, true, 0, 0, 0);
        }
        int aba = Math.max(0, abaRaw);
        int fl = Math.max(0, flRaw);
        int rot = Math.max(0, rotRaw);
        boolean failed = !CliSupport.extractBool(body, "ok", true)
                || !CliSupport.extractBool(body, "passed", true)
                || aba > 0 || fl > 0 || rot > 0;
        return new ProbeSample(true, failed, aba, fl, rot);
    }
}
