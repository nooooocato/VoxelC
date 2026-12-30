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
    static final double DEFAULT_COLD_SPEED_MPS = 45.0;
    static final double DEFAULT_COLD_DURATION_SEC = 5.0;

    static final int DEFAULT_COLD_RD_CHUNKS = 16;
    static final int COLD_STARTUP_MIN_RESIDENT_FLOOR = 512;
    static final int COLD_STARTUP_MIN_RESIDENT_CEIL = 2048;
    static final int COLD_STARTUP_SETTLED_PENDING_MAX = 256;
    static final int COLD_STARTUP_QUIESCENT_PENDING_MAX = 16;
    static final int COLD_STARTUP_MAX_QUIESCENT_GROWTH = 128;
    static final int COLD_STARTUP_HIGH_RD_THRESHOLD = 14;
    static final int COLD_STARTUP_LARGE_RD_THRESHOLD = 16;
    static final long COLD_STARTUP_WAIT_TIMEOUT_MS = 20_000L;
    static final long COLD_STARTUP_HIGH_RD_WAIT_TIMEOUT_MS = 45_000L;
    static final long COLD_STARTUP_LARGE_RD_WAIT_TIMEOUT_MS = 60_000L;
    static final long COLD_STARTUP_POLL_MS = 150L;

    static final int COLD_FLIGHT_PROBE_FRAMES = 32;
    static final long COLD_POST_FLIGHT_SETTLE_MS = 1_000L;
    static final long COLD_POST_FLIGHT_DRAIN_TIMEOUT_MS = 15_000L;
    static final int COLD_YAW_SWEEP_FRAMES = 16;
    static final double COLD_YAW_SWEEP_START_OFFSET_DEG = 36.0;
    static final double COLD_YAW_SWEEP_DEG_PER_FRAME = 2.5;

    /**
     * Blueprint §1 transient in-flight ring mismatch ceiling during active 45 m/s flight (settled
     * requires 0).
     */
    static final int COLD_IN_FLIGHT_MAX_RING_MISMATCH_SLOTS =
            E2aGateThresholds.MAX_FAST_FLIGHT_FWD_RING_MIS;

    static final long RADIAL_FIRST_ARRIVAL_TIMEOUT_MS = 12_000L;
    static final long RADIAL_RAMP_UP_WINDOW_MS = 6_000L;
    static final long RADIAL_MAX_TOTAL_WAIT_MS = 18_000L;
    static final int RADIAL_TARGET_SAMPLES = 150;

    private ColdFrontierAndFlightCommand() {}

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

    static int computeStartupMinResidentSections(int rdChunks) {
        int clampedRd = Math.max(4, rdChunks);
        return (int)
                Math.clamp(
                        (long) clampedRd * clampedRd * 6L,
                        COLD_STARTUP_MIN_RESIDENT_FLOOR,
                        COLD_STARTUP_MIN_RESIDENT_CEIL);
    }

    static long computeStartupWaitTimeoutMs(int rdChunks) {
        if (rdChunks >= COLD_STARTUP_LARGE_RD_THRESHOLD) {
            return COLD_STARTUP_LARGE_RD_WAIT_TIMEOUT_MS;
        }
        if (rdChunks >= COLD_STARTUP_HIGH_RD_THRESHOLD) {
            return COLD_STARTUP_HIGH_RD_WAIT_TIMEOUT_MS;
        }
        return COLD_STARTUP_WAIT_TIMEOUT_MS;
    }

    static int computeStartupMaxPolls(long timeoutMs, long effectiveStepMs) {
        long step = Math.max(1L, effectiveStepMs);
        return (int) Math.max(12L, (timeoutMs + step - 1L) / step);
    }

    record FlightPlan(int totalSteps, int cp1, int cp2, int cp3, double plannedTotalDistM) {}

    static FlightPlan planBackwardFlight(int rdChunks, double speedMps, double durationSec) {
        double probeTimeSec = 3.0 * (COLD_FLIGHT_PROBE_FRAMES / 60.0);
        double stepDurSec = Math.max(1.0, durationSec - probeTimeSec);
        int totalSteps = Math.max(10, (int) Math.round(stepDurSec * 10.0));
        double stepDist = speedMps * 0.1;
        double probeDist = speedMps * (COLD_FLIGHT_PROBE_FRAMES / 60.0);
        int clampedRd = Math.max(4, rdChunks);
        double minAuditDistM = clampedRd * 16.0 * 0.62;
        double maxAuditDistM = clampedRd * 16.0 * 0.96;
        int rawCp1 = (int) Math.ceil((minAuditDistM - probeDist) / stepDist);
        int rawCp3 = (int) Math.floor((maxAuditDistM - 3.0 * probeDist) / stepDist);
        int cp3 = Math.clamp(rawCp3, 4, totalSteps);
        int cp1 = Math.clamp(rawCp1, 2, Math.max(2, cp3 - 2));
        int cp2 = Math.clamp((cp1 + cp3) / 2, cp1 + 1, Math.max(cp1 + 1, cp3 - 1));
        double plannedTotalDistM = totalSteps * stepDist + 3.0 * probeDist;
        return new FlightPlan(totalSteps, cp1, cp2, cp3, plannedTotalDistM);
    }

    static ProbeCommand.SemanticOutcome runColdBackwardFrontierProbe(
            HttpClient http,
            int port,
            double[] origin,
            double speedMps,
            double durationSec,
            boolean reportOnly,
            long stepMs)
            throws Exception {
        double ox = origin != null && origin.length >= 3 ? origin[0] : DEFAULT_ORIGIN_X;
        double oy = origin != null && origin.length >= 3 ? origin[1] : DEFAULT_ORIGIN_Y;
        double oz = origin != null && origin.length >= 3 ? origin[2] : DEFAULT_ORIGIN_Z;
        double speed = Math.max(30.0, speedMps);
        double dur = Math.clamp(durationSec, 1.0, 20.0);
        double yaw = 35.0;
        double pitch = 24.0;

        ProbeCommand.setPoseOnly(http, port, ox, oy, oz, yaw, pitch, false);
        StartupWaitResult startup = awaitColdStartTerrain(http, port, ox, oz, stepMs);
        FlightPlan plan = planBackwardFlight(startup.rdChunks(), speed, dur);
        int totalSteps = plan.totalSteps();

        String startSt = startup.statusBody();
        int vvlStart = VoxelCDebugCli.extractInt(startSt, "vvlVoxelCErrorCount", 0);
        int pendingStart =
                Math.max(0, VoxelCDebugCli.extractInt(startSt, "terrainPendingCount", 0));
        int pendingPeak = pendingStart;
        int pendingEnd = pendingStart;
        int maxOverdueLod1 =
                Math.max(0, VoxelCDebugCli.extractInt(startSt, "horizonOverdueLod1Count", 0));
        int maxDirtyRegions =
                Math.max(0, VoxelCDebugCli.extractInt(startSt, "vclodDirtyRegions", 0));
        int prevResident = VoxelCDebugCli.extractInt(startSt, "residentSections", -1);
        int minResident = prevResident >= 0 ? prevResident : Integer.MAX_VALUE;
        int maxResidentDrop = 0;

        int abaMax = 0;
        int flashMax = 0;
        int rotHoleMax = 0;
        int probesChecked = 0;
        int probeFailures = 0;
        int auditsChecked = 0;
        int auditFailures = 0;
        int auditHolePxMax = 0;
        int auditMoatPxMax = 0;
        int auditMissingColsMax = 0;
        int auditInFrustumMissingColsMax = 0;
        int auditUnbakedMoatColsMax = 0;
        int auditStaleLod0SlotsMax = 0;
        int auditStaleLod0PxMax = 0;
        String firstStaleLod0Sample = "";
        int auditRetainedHandoffLod0SlotsMax = 0;
        int auditMixedLodColsMax = 0;
        int auditRingMisSlotsMax = 0;
        int auditInsideRdMacroPxMax = 0;
        int auditBlackSectionsMax = 0;
        int auditInsideRdVramMacroColsMax = 0;
        int auditInFrustumInsideRdVramMacroColsMax = 0;
        int auditDisallowedLodSlotsMax = 0;
        int auditInsideRdEvictedMax = 0;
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

        int cp1 = plan.cp1();
        int cp2 = plan.cp2();
        int cp3 = plan.cp3();

        for (int i = 1; i <= totalSteps; i++) {
            long t0 = System.nanoTime();
            x += backStep[0];
            z += backStep[1];
            VoxelCDebugCli.post(
                    http,
                    port,
                    "/api/automation/pose",
                    String.format(
                            Locale.ROOT,
                            "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"tickFreeze\":false}",
                            x,
                            oy,
                            z,
                            yaw,
                            pitch),
                    15);
            String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
            stepsSampled++;
            int pending = Math.max(0, VoxelCDebugCli.extractInt(st, "terrainPendingCount", 0));
            int overdue = Math.max(0, VoxelCDebugCli.extractInt(st, "horizonOverdueLod1Count", 0));
            int dirty = Math.max(0, VoxelCDebugCli.extractInt(st, "vclodDirtyRegions", 0));
            int res = VoxelCDebugCli.extractInt(st, "residentSections", -1);
            vvlMax =
                    Math.max(
                            vvlMax, VoxelCDebugCli.extractInt(st, "vvlVoxelCErrorCount", vvlStart));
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
                String probeReq =
                        String.format(
                                Locale.ROOT,
                                "{\"schema\":1,\"frames\":%d,\"yawDegPerFrame\":0.0,\"pitchDegPerFrame\":0.0,"
                                        + "\"moveVecPerFrame\":[%.4f,0.0,%.4f],\"settle\":\"none\","
                                        + "\"oracles\":[\"abaFlicker\",\"flash\",\"rotationalHole\"],\"label\":%s}",
                                COLD_FLIGHT_PROBE_FRAMES,
                                backPerFrame[0],
                                backPerFrame[1],
                                VoxelCDebugCli.quote("cold_back_cp" + i));
                ProbeSample sample =
                        parseProbeResponse(
                                VoxelCDebugCli.post(
                                        http, port, "/api/capture/probe", probeReq, 65));
                if (sample.parsed()) {
                    probesChecked++;
                    abaMax = Math.max(abaMax, sample.abaFlicker());
                    flashMax = Math.max(flashMax, sample.flash());
                    rotHoleMax = Math.max(rotHoleMax, sample.rotationalHole());
                }
                if (sample.failed()) {
                    probeFailures++;
                }
                x += backPerFrame[0] * COLD_FLIGHT_PROBE_FRAMES;
                z += backPerFrame[1] * COLD_FLIGHT_PROBE_FRAMES;

                String auditReq =
                        "{\"label\":"
                                + VoxelCDebugCli.quote("cold_back_audit_cp" + i)
                                + ",\"strict360\":false,\"checkUnbakedMoats\":true}";
                AuditSample audit =
                        parseAuditResponse(
                                VoxelCDebugCli.post(
                                        http, port, "/api/inspect/frame-audit", auditReq, 45),
                                true);
                if (audit.parsed()) {
                    auditsChecked++;
                    auditHolePxMax = Math.max(auditHolePxMax, audit.holePx());
                    auditMoatPxMax = Math.max(auditMoatPxMax, audit.moatPx());
                    auditMissingColsMax = Math.max(auditMissingColsMax, audit.missingCols());
                    auditInFrustumMissingColsMax =
                            Math.max(auditInFrustumMissingColsMax, audit.inFrustumMissingCols());
                    auditUnbakedMoatColsMax =
                            Math.max(auditUnbakedMoatColsMax, audit.unbakedMoatCols());
                    auditStaleLod0SlotsMax =
                            Math.max(auditStaleLod0SlotsMax, audit.staleLod0Slots());
                    auditStaleLod0PxMax = Math.max(auditStaleLod0PxMax, audit.staleLod0Px());
                    if (audit.staleLod0Slots() > 0 && !audit.firstStaleSample().isEmpty()) {
                        if (firstStaleLod0Sample.isEmpty()) {
                            firstStaleLod0Sample = audit.firstStaleSample();
                        }
                        System.err.printf(
                                Locale.ROOT,
                                "[COLD_BACKWARD_FRONTIER] cp=%d auditStaleLod0Slots=%d firstAnomaly=(%s)%n",
                                i,
                                audit.staleLod0Slots(),
                                audit.firstStaleSample());
                    }
                    auditRetainedHandoffLod0SlotsMax =
                            Math.max(
                                    auditRetainedHandoffLod0SlotsMax,
                                    audit.retainedHandoffLod0Slots());
                    auditMixedLodColsMax = Math.max(auditMixedLodColsMax, audit.mixedLodCols());
                    auditRingMisSlotsMax = Math.max(auditRingMisSlotsMax, audit.ringMisSlots());
                    auditInsideRdMacroPxMax =
                            Math.max(auditInsideRdMacroPxMax, audit.insideRdMacroPx());
                    auditBlackSectionsMax = Math.max(auditBlackSectionsMax, audit.blackSections());
                    auditInsideRdVramMacroColsMax =
                            Math.max(auditInsideRdVramMacroColsMax, audit.insideRdVramMacroCols());
                    auditInFrustumInsideRdVramMacroColsMax =
                            Math.max(
                                    auditInFrustumInsideRdVramMacroColsMax,
                                    audit.inFrustumInsideRdVramMacroCols());
                    auditDisallowedLodSlotsMax =
                            Math.max(auditDisallowedLodSlotsMax, audit.disallowedLodSlots());
                    auditInsideRdEvictedMax =
                            Math.max(auditInsideRdEvictedMax, audit.insideRdEvictedSections());
                }
                if (audit.failed()) {
                    auditFailures++;
                }
                if (i == cp3) {
                    double yawSweepStart = yaw - COLD_YAW_SWEEP_START_OFFSET_DEG;
                    VoxelCDebugCli.post(
                            http,
                            port,
                            "/api/automation/pose",
                            String.format(
                                    Locale.ROOT,
                                    "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"tickFreeze\":false}",
                                    x,
                                    oy,
                                    z,
                                    yawSweepStart,
                                    pitch),
                            15);
                    if (stepMs > 0L) {
                        Thread.sleep(COLD_POST_FLIGHT_SETTLE_MS);
                    }
                    String yawProbeReq =
                            String.format(
                                    Locale.ROOT,
                                    "{\"schema\":1,\"frames\":%d,\"yawDegPerFrame\":%.2f,\"pitchDegPerFrame\":0.0,"
                                            + "\"moveVecPerFrame\":[0.0,0.0,0.0],\"settle\":\"none\","
                                            + "\"oracles\":[\"abaFlicker\",\"flash\",\"rotationalHole\"],"
                                            + "\"label\":\"cold_back_unfrozen_yaw_sweep\"}",
                                    COLD_YAW_SWEEP_FRAMES,
                                    COLD_YAW_SWEEP_DEG_PER_FRAME);
                    ProbeSample yawSample =
                            parseProbeResponse(
                                    VoxelCDebugCli.post(
                                            http, port, "/api/capture/probe", yawProbeReq, 65));
                    if (yawSample.parsed()) {
                        probesChecked++;
                        abaMax = Math.max(abaMax, yawSample.abaFlicker());
                        flashMax = Math.max(flashMax, yawSample.flash());
                        rotHoleMax = Math.max(rotHoleMax, yawSample.rotationalHole());
                    }
                    if (yawSample.failed()) {
                        probeFailures++;
                    }
                }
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
        awaitPostFlightPendingDrain(http, port, stepMs);
        AuditSample settledAudit =
                parseAuditResponse(
                        VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/inspect/frame-audit",
                                "{\"label\":\"cold_back_settled_audit\",\"strict360\":false,\"checkUnbakedMoats\":false}",
                                45),
                        false);
        boolean settledAuditChecked = settledAudit.parsed();
        boolean settledAuditFailed = !settledAuditChecked || settledAudit.failed();
        int settledMissingCols = settledAuditChecked ? settledAudit.missingCols() : -1;
        int settledUnbakedMoatCols = settledAuditChecked ? settledAudit.unbakedMoatCols() : -1;
        int settledHolePx = settledAuditChecked ? settledAudit.holePx() : -1;
        int settledStaleLod0Slots = settledAuditChecked ? settledAudit.staleLod0Slots() : -1;
        int settledRingMisSlots = settledAuditChecked ? settledAudit.ringMisSlots() : -1;
        int settledMixedLodCols = settledAuditChecked ? settledAudit.mixedLodCols() : -1;
        int settledInsideRdVramMacroCols =
                settledAuditChecked ? settledAudit.insideRdVramMacroCols() : -1;

        long bakeLagMs = firstLagMs >= 0L ? Math.max(0L, lastLagMs - firstLagMs) : 0L;
        int vvlErrors = Math.max(0, vvlMax - vvlStart);
        String pendingTrend =
                pendingPeak > pendingStart && pendingEnd < pendingPeak
                        ? "spiked_and_draining"
                        : (pendingEnd > pendingStart ? "growing" : "steady");
        boolean strictPassed =
                evaluateColdBackwardStrictPassed(
                        stepsSampled,
                        totalSteps,
                        probesChecked,
                        probeFailures,
                        abaMax,
                        flashMax,
                        rotHoleMax,
                        auditsChecked,
                        auditFailures,
                        auditHolePxMax,
                        auditMoatPxMax,
                        auditInFrustumMissingColsMax,
                        auditInFrustumInsideRdVramMacroColsMax,
                        auditUnbakedMoatColsMax,
                        settledAuditChecked,
                        settledAuditFailed,
                        settledMissingCols,
                        settledUnbakedMoatCols,
                        settledHolePx,
                        settledInsideRdVramMacroCols,
                        vvlErrors);
        boolean passed = reportOnly ? (stepsSampled > 0 && probesChecked > 0) : strictPassed;
        String json =
                String.format(
                        Locale.ROOT,
                        "{\"id\":\"COLD_BACKWARD_FRONTIER\",\"passed\":%s,\"strictPassed\":%s,\"reportOnly\":%s,"
                                + "\"origin\":[%.1f,%.1f,%.1f],\"speedMps\":%.1f,\"durationSec\":%.1f,"
                                + "\"rdChunks\":%d,\"startupMinTargetSections\":%d,\"plannedTravelDistM\":%.1f,"
                                + "\"startupWaitMs\":%d,\"startupTimeoutMs\":%d,\"startupResidentSections\":%d,"
                                + "\"stepsSampled\":%d,\"probesChecked\":%d,\"probeFailures\":%d,"
                                + "\"auditsChecked\":%d,\"auditFailures\":%d,"
                                + "\"auditHolePxMax\":%d,\"auditMoatPxMax\":%d,"
                                + "\"auditMissingColsMax\":%d,\"auditInFrustumMissingColsMax\":%d,"
                                + "\"auditUnbakedMoatColsMax\":%d,"
                                + "\"auditStaleLod0SlotsMax\":%d,\"auditStaleLod0PxMax\":%d,"
                                + "\"firstStaleLod0Sample\":%s,"
                                + "\"auditRetainedHandoffLod0SlotsMax\":%d,\"auditMixedLodColsMax\":%d,"
                                + "\"auditRingMisSlotsMax\":%d,\"auditInsideRdMacroPxMax\":%d,"
                                + "\"auditBlackSectionsMax\":%d,\"auditInsideRdVramMacroColsMax\":%d,"
                                + "\"auditInFrustumInsideRdVramMacroColsMax\":%d,"
                                + "\"auditDisallowedLodSlotsMax\":%d,\"auditInsideRdEvictedMax\":%d,"
                                + "\"settledAuditChecked\":%s,\"settledMissingCols\":%d,"
                                + "\"settledUnbakedMoatCols\":%d,\"settledHolePx\":%d,"
                                + "\"settledStaleLod0Slots\":%d,\"settledRingMisSlots\":%d,\"settledMixedLodCols\":%d,"
                                + "\"settledInsideRdVramMacroCols\":%d,"
                                + "\"abaFlickerMax\":%d,\"flashMax\":%d,\"rotHoleMax\":%d,"
                                + "\"maxOverdueLod1\":%d,\"minResidentSections\":%d,\"maxDirtyRegions\":%d,"
                                + "\"pendingStart\":%d,\"pendingPeak\":%d,\"pendingEnd\":%d,\"pendingTrend\":%s,"
                                + "\"bakeLagMs\":%d,\"residentDeltaMaxDrop\":%d,\"vvlErrors\":%d}",
                        passed,
                        strictPassed,
                        reportOnly,
                        ox,
                        oy,
                        oz,
                        speed,
                        dur,
                        startup.rdChunks(),
                        startup.minTargetSections(),
                        plan.plannedTotalDistM(),
                        startup.waitMs(),
                        startup.timeoutMs(),
                        startup.residentSections(),
                        stepsSampled,
                        probesChecked,
                        probeFailures,
                        auditsChecked,
                        auditFailures,
                        auditHolePxMax,
                        auditMoatPxMax,
                        auditMissingColsMax,
                        auditInFrustumMissingColsMax,
                        auditUnbakedMoatColsMax,
                        auditStaleLod0SlotsMax,
                        auditStaleLod0PxMax,
                        VoxelCDebugCli.quote(firstStaleLod0Sample),
                        auditRetainedHandoffLod0SlotsMax,
                        auditMixedLodColsMax,
                        auditRingMisSlotsMax,
                        auditInsideRdMacroPxMax,
                        auditBlackSectionsMax,
                        auditInsideRdVramMacroColsMax,
                        auditInFrustumInsideRdVramMacroColsMax,
                        auditDisallowedLodSlotsMax,
                        auditInsideRdEvictedMax,
                        settledAuditChecked,
                        settledMissingCols,
                        settledUnbakedMoatCols,
                        settledHolePx,
                        settledStaleLod0Slots,
                        settledRingMisSlots,
                        settledMixedLodCols,
                        settledInsideRdVramMacroCols,
                        abaMax,
                        flashMax,
                        rotHoleMax,
                        maxOverdueLod1,
                        minResident,
                        maxDirtyRegions,
                        pendingStart,
                        pendingPeak,
                        pendingEnd,
                        VoxelCDebugCli.quote(pendingTrend),
                        bakeLagMs,
                        maxResidentDrop,
                        vvlErrors);
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    private static boolean evaluateColdBackwardStrictPassed(
            int stepsSampled,
            int totalSteps,
            int probesChecked,
            int probeFailures,
            int abaMax,
            int flashMax,
            int rotHoleMax,
            int auditsChecked,
            int auditFailures,
            int auditHolePxMax,
            int auditMoatPxMax,
            int auditInFrustumMissingColsMax,
            int auditInFrustumInsideRdVramMacroColsMax,
            int auditUnbakedMoatColsMax,
            boolean settledAuditChecked,
            boolean settledAuditFailed,
            int settledMissingCols,
            int settledUnbakedMoatCols,
            int settledHolePx,
            int settledInsideRdVramMacroCols,
            int vvlErrors) {
        boolean probesClean =
                stepsSampled >= totalSteps
                        && probesChecked >= 3
                        && probeFailures == 0
                        && abaMax == 0
                        && flashMax == 0
                        && rotHoleMax == 0;
        boolean inFlightAuditsClean =
                auditsChecked >= 2
                        && auditFailures == 0
                        && auditHolePxMax == 0
                        && auditMoatPxMax == 0
                        && auditInFrustumMissingColsMax == 0
                        && auditInFrustumInsideRdVramMacroColsMax == 0
                        && auditUnbakedMoatColsMax == 0;
        boolean settledClean =
                settledAuditChecked
                        && !settledAuditFailed
                        && settledMissingCols == 0
                        && settledUnbakedMoatCols == 0
                        && settledHolePx == 0
                        && settledInsideRdVramMacroCols == 0;
        return probesClean && inFlightAuditsClean && settledClean && vvlErrors == 0;
    }

    static void awaitPostFlightPendingDrain(HttpClient http, int port, long stepMs)
            throws Exception {
        if (stepMs <= 0L) {
            return;
        }
        long startNs = System.nanoTime();
        long pollSleepMs = Math.max(100L, stepMs);
        int quietPolls = 0;
        while ((System.nanoTime() - startNs) / 1_000_000L < COLD_POST_FLIGHT_DRAIN_TIMEOUT_MS) {
            long t0 = System.nanoTime();
            String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
            int pending = Math.max(0, VoxelCDebugCli.extractInt(st, "terrainPendingCount", 0));
            if (pending <= COLD_STARTUP_QUIESCENT_PENDING_MAX) {
                if (++quietPolls >= 2) {
                    return;
                }
            } else {
                quietPolls = 0;
            }
            long usedMs = (System.nanoTime() - t0) / 1_000_000L;
            if (usedMs < pollSleepMs) {
                Thread.sleep(pollSleepMs - usedMs);
            }
        }
    }

    record StartupWaitResult(
            String statusBody,
            long waitMs,
            long timeoutMs,
            int residentSections,
            int rdChunks,
            int minTargetSections) {}

    static StartupWaitResult awaitColdStartTerrain(
            HttpClient http, int port, double ox, double oz, long stepMs) throws Exception {
        long startNs = System.nanoTime();
        if (stepMs > 0L) {
            Thread.sleep(Math.min(250L, stepMs * 2L));
        }
        long pollSleepMs = stepMs > 0L ? Math.max(100L, stepMs) : 0L;
        long effectiveStepMs = pollSleepMs > 0L ? pollSleepMs : COLD_STARTUP_POLL_MS;
        int requiredQuiescentPolls = stepMs > 0L ? 3 : 1;

        String latestBody = "";
        int latestResident = -1;
        int activeRdChunks = DEFAULT_COLD_RD_CHUNKS;
        int minTargetSections = computeStartupMinResidentSections(activeRdChunks);
        long startupTimeoutMs = computeStartupWaitTimeoutMs(activeRdChunks);
        int maxPolls = computeStartupMaxPolls(startupTimeoutMs, effectiveStepMs);
        int prevPending = -1;
        int prevResident = -1;
        int settledPolls = 0;
        for (int poll = 0; poll < maxPolls; poll++) {
            long t0 = System.nanoTime();
            latestBody = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
            latestResident = VoxelCDebugCli.extractInt(latestBody, "residentSections", -1);
            int pending =
                    Math.max(0, VoxelCDebugCli.extractInt(latestBody, "terrainPendingCount", 0));
            int statusRd = VoxelCDebugCli.extractInt(latestBody, "renderDistance", -1);
            if (statusRd > 0) {
                activeRdChunks = statusRd;
                minTargetSections = computeStartupMinResidentSections(activeRdChunks);
                startupTimeoutMs = computeStartupWaitTimeoutMs(activeRdChunks);
                maxPolls = computeStartupMaxPolls(startupTimeoutMs, effectiveStepMs);
            }
            boolean nearOrigin = isCameraNearOrigin(latestBody, ox, oz);

            if (nearOrigin && latestResident >= minTargetSections) {
                boolean resSurging =
                        stepMs > 0L
                                && prevResident >= 0
                                && (latestResident - prevResident)
                                        > COLD_STARTUP_MAX_QUIESCENT_GROWTH;
                boolean quiescent = pending <= COLD_STARTUP_QUIESCENT_PENDING_MAX;
                boolean drainingLowPending =
                        pending <= COLD_STARTUP_SETTLED_PENDING_MAX
                                && prevPending >= 0
                                && pending <= prevPending;
                if (quiescent) {
                    settledPolls = resSurging ? 0 : (settledPolls + 1);
                } else if (drainingLowPending) {
                    settledPolls++;
                } else {
                    settledPolls = 0;
                }
                if (settledPolls >= requiredQuiescentPolls) {
                    break;
                }
            } else {
                settledPolls = 0;
            }
            prevPending = pending;
            prevResident = latestResident;

            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            if (elapsedMs >= startupTimeoutMs || poll + 1 >= maxPolls) {
                break;
            }
            if (pollSleepMs > 0L) {
                long usedMs = (System.nanoTime() - t0) / 1_000_000L;
                if (usedMs < pollSleepMs) {
                    Thread.sleep(pollSleepMs - usedMs);
                }
            }
        }
        long waitMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        return new StartupWaitResult(
                latestBody,
                waitMs,
                startupTimeoutMs,
                latestResident,
                activeRdChunks,
                minTargetSections);
    }

    private static boolean isCameraNearOrigin(String statusBody, double ox, double oz) {
        if (statusBody == null || statusBody.isBlank()) {
            return false;
        }
        Map<String, Object> root = CliSupport.parseJsonObject(statusBody);
        if (!root.containsKey("camX") || !root.containsKey("camZ")) {
            return true;
        }
        double camX = CliSupport.jsonDouble(root, "camX", Double.NaN);
        double camZ = CliSupport.jsonDouble(root, "camZ", Double.NaN);
        if (!Double.isFinite(camX) || !Double.isFinite(camZ)) {
            return true;
        }
        return Math.hypot(camX - ox, camZ - oz) <= 32.0;
    }

    /**
     * Cold unbaked radial star-burst load monotonicity oracle ({@code RADIAL_LOAD}): teleports to
     * fresh coordinates and polls {@code /api/inspect/lod-map?trackRadial=true} while chunks stream
     * in, rejecting row-major scanline ordering and passing concentric camera-centered radial fill.
     */
    static ProbeCommand.SemanticOutcome runRadialLoadOrderProbe(
            HttpClient http,
            int port,
            double[] origin,
            int rdChunks,
            boolean reportOnly,
            long pollStepMs)
            throws Exception {
        double ox = origin != null && origin.length >= 3 ? origin[0] : (DEFAULT_ORIGIN_X + 1600.0);
        double oy = origin != null && origin.length >= 3 ? origin[1] : DEFAULT_ORIGIN_Y;
        double oz = origin != null && origin.length >= 3 ? origin[2] : (DEFAULT_ORIGIN_Z + 1600.0);
        int radius = Math.clamp(rdChunks > 0 ? rdChunks : 12, 4, 24);
        ProbeCommand.setPoseOnly(http, port, ox, oy, oz, 0.0, 20.0, false);

        long effectiveStepMs = pollStepMs > 0L ? pollStepMs : COLD_STARTUP_POLL_MS;
        int maxWaitFirstPolls =
                (int)
                        Math.max(
                                12L,
                                (RADIAL_FIRST_ARRIVAL_TIMEOUT_MS + effectiveStepMs - 1L)
                                        / effectiveStepMs);
        int maxRampUpPolls =
                (int)
                        Math.max(
                                12L,
                                (RADIAL_RAMP_UP_WINDOW_MS + effectiveStepMs - 1L)
                                        / effectiveStepMs);
        int maxTotalPolls =
                (int)
                        Math.max(
                                24L,
                                (RADIAL_MAX_TOTAL_WAIT_MS + effectiveStepMs - 1L)
                                        / effectiveStepMs);

        long probeStartNs = System.nanoTime();
        long firstArrivalNs = -1L;
        int pollsSinceFirstArrival = 0;
        boolean resetSent = false;
        int pollsOk = 0;
        boolean radialPassed = false;
        int sampleCount = 0;
        double spearmanRho = 0.0;
        double radialAuc = 0.0;
        double inversionRate = 1.0;
        String verdict = "NO_RADIAL_DATA";

        for (int poll = 0; poll < maxTotalPolls; poll++) {
            long t0 = System.nanoTime();
            String path =
                    "/api/inspect/lod-map?radius="
                            + radius
                            + "&trackRadial=true"
                            + (resetSent ? "" : "&resetRadial=true");
            HttpResponse<String> resp = VoxelCDebugCli.get(http, port, path, 20);
            boolean parsedThisPoll = false;
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null) {
                resetSent = true;
                Map<String, Object> root = CliSupport.parseJsonObject(resp.body());
                Map<String, Object> radial = CliSupport.jsonObj(root, "radialLoadOrder");
                if (!radial.isEmpty()) {
                    parsedThisPoll = true;
                    pollsOk++;
                    radialPassed = Boolean.TRUE.equals(radial.get("passed"));
                    sampleCount = CliSupport.jsonInt(radial, "sampleCount", sampleCount);
                    spearmanRho = CliSupport.jsonDouble(radial, "spearmanRho", spearmanRho);
                    radialAuc = CliSupport.jsonDouble(radial, "radialAuc", radialAuc);
                    inversionRate =
                            CliSupport.jsonDouble(
                                    radial, "farBeforeNearInversionRate", inversionRate);
                    verdict = CliSupport.jsonStr(radial, "verdict", verdict);
                }
            }

            long nowNs = System.nanoTime();
            long elapsedTotalMs = (nowNs - probeStartNs) / 1_000_000L;
            if (sampleCount > 0) {
                if (firstArrivalNs < 0L) {
                    firstArrivalNs = nowNs;
                }
                if (parsedThisPoll) {
                    pollsSinceFirstArrival++;
                }
                long elapsedSinceFirstMs = (nowNs - firstArrivalNs) / 1_000_000L;
                if ((sampleCount >= RADIAL_TARGET_SAMPLES
                                && pollsSinceFirstArrival >= 2
                                && pollsOk >= 2)
                        || elapsedSinceFirstMs >= RADIAL_RAMP_UP_WINDOW_MS
                        || pollsSinceFirstArrival >= maxRampUpPolls
                        || elapsedTotalMs >= RADIAL_MAX_TOTAL_WAIT_MS) {
                    break;
                }
            } else {
                if (parsedThisPoll && firstArrivalNs >= 0L) {
                    firstArrivalNs = -1L;
                    pollsSinceFirstArrival = 0;
                }
                if (elapsedTotalMs >= RADIAL_FIRST_ARRIVAL_TIMEOUT_MS
                        || (poll + 1) >= maxWaitFirstPolls
                        || elapsedTotalMs >= RADIAL_MAX_TOTAL_WAIT_MS) {
                    break;
                }
            }

            if (pollStepMs > 0L && (poll + 1) < maxTotalPolls) {
                long usedMs = (System.nanoTime() - t0) / 1_000_000L;
                if (usedMs < pollStepMs) {
                    Thread.sleep(pollStepMs - usedMs);
                }
            }
        }
        long elapsedMs = Math.max(0L, (System.nanoTime() - probeStartNs) / 1_000_000L);
        long firstArrivalWaitMs =
                firstArrivalNs >= 0L
                        ? Math.max(0L, (firstArrivalNs - probeStartNs) / 1_000_000L)
                        : -1L;
        boolean strictPassed = pollsOk >= 2 && radialPassed;
        boolean passed = reportOnly ? pollsOk > 0 : strictPassed;
        String json =
                String.format(
                        Locale.ROOT,
                        "{\"id\":\"RADIAL_LOAD\",\"passed\":%s,\"strictPassed\":%s,\"reportOnly\":%s,"
                                + "\"origin\":[%.1f,%.1f,%.1f],\"radius\":%d,\"pollsOk\":%d,"
                                + "\"sampleCount\":%d,\"spearmanRho\":%.4f,\"radialAuc\":%.4f,"
                                + "\"farBeforeNearInversionRate\":%.4f,\"firstArrivalWaitMs\":%d,"
                                + "\"elapsedMs\":%d,\"verdict\":%s}",
                        passed,
                        strictPassed,
                        reportOnly,
                        ox,
                        oy,
                        oz,
                        radius,
                        pollsOk,
                        sampleCount,
                        spearmanRho,
                        radialAuc,
                        inversionRate,
                        firstArrivalWaitMs,
                        elapsedMs,
                        VoxelCDebugCli.quote(verdict));
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static int handleFlightReplay(
            HttpClient http,
            int port,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err)
            throws Exception {
        return handleFlightReplay(http, port, repoRoot, args, out, err, Long.MAX_VALUE);
    }

    static int handleFlightReplay(
            HttpClient http,
            int port,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err,
            long maxSleepCapMs)
            throws Exception {
        List<String> pos = VoxelCDebugCli.positionalArgs(args);
        if (pos.isEmpty()) {
            err.println("Usage: flight-replay <name|path.json> [--probe] [--speed-scale 1.0]");
            return 2;
        }
        boolean runProbes = args.contains("--probe");
        double speedScale =
                Double.parseDouble(VoxelCDebugCli.parseStrOpt(args, "--speed-scale", "1.0"));
        if (!Double.isFinite(speedScale) || speedScale <= 0.0) {
            throw new IllegalArgumentException("--speed-scale must be > 0");
        }
        String target = pos.getFirst();
        Path trackPath = Path.of(target);
        if (!Files.isRegularFile(trackPath)) {
            String safe = target.endsWith(".json") ? target : target + ".json";
            trackPath =
                    repoRoot.resolve("voxelc-adapter/run/voxelc-automation/flights").resolve(safe);
        }
        if (!Files.isRegularFile(trackPath)) {
            err.println("[FLIGHT_NOT_FOUND] Track not found: " + trackPath);
            return 1;
        }

        Map<String, Object> root =
                CliSupport.parseJsonObject(Files.readString(trackPath, StandardCharsets.UTF_8));
        String name = CliSupport.jsonStr(root, "name", trackPath.getFileName().toString());
        List<Object> kfs = CliSupport.jsonList(root, "keyframes");
        if (kfs.isEmpty()) {
            err.println("[FLIGHT_EMPTY] No keyframes in track: " + trackPath);
            return 1;
        }

        int probesRun = 0;
        int probeFailures = 0;
        int auditsRun = 0;
        int auditFailures = 0;
        int auditHolePxMax = 0;
        int auditMoatPxMax = 0;
        int abaMax = 0;
        int flashMax = 0;
        int rotHoleMax = 0;
        long prevT = 0L;
        long lastProbeT = 0L;

        for (int i = 0; i < kfs.size(); i++) {
            @SuppressWarnings("unchecked")
            Map<String, Object> kf =
                    kfs.get(i) instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            long tMs = CliSupport.jsonLong(kf, "tMs", i * 50L);
            if (i > 0 && tMs > prevT) {
                long sleepMs = Math.min(maxSleepCapMs, Math.round((tMs - prevT) / speedScale));
                if (sleepMs > 0L) {
                    Thread.sleep(sleepMs);
                }
            }
            prevT = tMs;
            String pose =
                    String.format(
                            Locale.ROOT,
                            "{\"x\":%.4f,\"y\":%.4f,\"z\":%.4f,\"yaw\":%.3f,\"pitch\":%.3f,\"tickFreeze\":false}",
                            CliSupport.jsonDouble(kf, "x", 0.0),
                            CliSupport.jsonDouble(kf, "y", 64.0),
                            CliSupport.jsonDouble(kf, "z", 0.0),
                            CliSupport.jsonDouble(kf, "yaw", 0.0),
                            CliSupport.jsonDouble(kf, "pitch", 0.0));
            VoxelCDebugCli.post(http, port, "/api/automation/pose", pose, 15);
            if (runProbes && i > 0 && ((tMs - lastProbeT) >= 2000L || i == kfs.size() - 1)) {
                lastProbeT = tMs;
                String req =
                        "{\"schema\":1,\"frames\":16,\"yawDegPerFrame\":0.0,\"pitchDegPerFrame\":0.0,"
                                + "\"moveVecPerFrame\":[0.0,0.0,0.0],\"settle\":\"none\","
                                + "\"oracles\":[\"abaFlicker\",\"flash\",\"rotationalHole\"],\"label\":"
                                + VoxelCDebugCli.quote("flight_" + name + "_" + i)
                                + "}";
                ProbeSample sample =
                        parseProbeResponse(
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
                String auditReq =
                        "{\"label\":"
                                + VoxelCDebugCli.quote("flight_audit_" + name + "_" + i)
                                + ",\"strict360\":false,\"checkUnbakedMoats\":true}";
                AuditSample audit =
                        parseAuditResponse(
                                VoxelCDebugCli.post(
                                        http, port, "/api/inspect/frame-audit", auditReq, 45));
                if (audit.parsed()) {
                    auditsRun++;
                    auditHolePxMax = Math.max(auditHolePxMax, audit.holePx());
                    auditMoatPxMax = Math.max(auditMoatPxMax, audit.moatPx());
                }
                if (audit.failed()) {
                    auditFailures++;
                }
            }
        }
        boolean ok =
                !runProbes
                        || (probesRun > 0
                                && probeFailures == 0
                                && abaMax == 0
                                && flashMax == 0
                                && rotHoleMax == 0
                                && auditsRun > 0
                                && auditFailures == 0
                                && auditHolePxMax == 0
                                && auditMoatPxMax == 0);
        out.println(
                String.format(
                        Locale.ROOT,
                        "{\"ok\":%s,\"track\":%s,\"keyframes\":%d,\"speedScale\":%.2f,"
                                + "\"probed\":%s,\"probesRun\":%d,\"probeFailures\":%d,"
                                + "\"auditsRun\":%d,\"auditFailures\":%d,\"auditHolePxMax\":%d,\"auditMoatPxMax\":%d,"
                                + "\"abaFlickerMax\":%d,\"flashMax\":%d,\"rotHoleMax\":%d}",
                        ok,
                        VoxelCDebugCli.quote(name),
                        kfs.size(),
                        speedScale,
                        runProbes,
                        probesRun,
                        probeFailures,
                        auditsRun,
                        auditFailures,
                        auditHolePxMax,
                        auditMoatPxMax,
                        abaMax,
                        flashMax,
                        rotHoleMax));
        return ok ? 0 : 1;
    }

    record ProbeSample(
            boolean parsed, boolean failed, int abaFlicker, int flash, int rotationalHole) {}

    record AuditSample(
            boolean parsed,
            boolean failed,
            int holePx,
            int moatPx,
            int missingCols,
            int inFrustumMissingCols,
            int unbakedMoatCols,
            int staleLod0Slots,
            int staleLod0Px,
            int retainedHandoffLod0Slots,
            int mixedLodCols,
            int ringMisSlots,
            int insideRdMacroPx,
            int blackSections,
            int insideRdVramMacroCols,
            int inFrustumInsideRdVramMacroCols,
            int disallowedLodSlots,
            int disallowedLodPx,
            int insideRdEvictedSections,
            String firstStaleSample,
            int vanillaUnloadedOrUngeneratedCols,
            int sentinelMaterialSlotCount,
            int sentinelMaterialQuadCount) {
        AuditSample(
                boolean parsed,
                boolean failed,
                int holePx,
                int moatPx,
                int missingCols,
                int inFrustumMissingCols,
                int unbakedMoatCols,
                int staleLod0Slots,
                int staleLod0Px,
                int retainedHandoffLod0Slots,
                int mixedLodCols,
                int ringMisSlots,
                int insideRdMacroPx,
                int blackSections,
                int insideRdVramMacroCols,
                int inFrustumInsideRdVramMacroCols,
                int disallowedLodSlots,
                int disallowedLodPx,
                int insideRdEvictedSections,
                String firstStaleSample) {
            this(
                    parsed,
                    failed,
                    holePx,
                    moatPx,
                    missingCols,
                    inFrustumMissingCols,
                    unbakedMoatCols,
                    staleLod0Slots,
                    staleLod0Px,
                    retainedHandoffLod0Slots,
                    mixedLodCols,
                    ringMisSlots,
                    insideRdMacroPx,
                    blackSections,
                    insideRdVramMacroCols,
                    inFrustumInsideRdVramMacroCols,
                    disallowedLodSlots,
                    disallowedLodPx,
                    insideRdEvictedSections,
                    firstStaleSample,
                    0,
                    0,
                    0);
        }

        AuditSample(
                boolean parsed,
                boolean failed,
                int holePx,
                int moatPx,
                int missingCols,
                int inFrustumMissingCols,
                int unbakedMoatCols,
                int staleLod0Slots,
                int staleLod0Px,
                int retainedHandoffLod0Slots,
                int mixedLodCols,
                int ringMisSlots,
                int insideRdMacroPx,
                int blackSections,
                int insideRdVramMacroCols,
                int inFrustumInsideRdVramMacroCols,
                int disallowedLodSlots,
                int disallowedLodPx,
                int insideRdEvictedSections,
                String firstStaleSample,
                int vanillaUnloadedOrUngeneratedCols) {
            this(
                    parsed,
                    failed,
                    holePx,
                    moatPx,
                    missingCols,
                    inFrustumMissingCols,
                    unbakedMoatCols,
                    staleLod0Slots,
                    staleLod0Px,
                    retainedHandoffLod0Slots,
                    mixedLodCols,
                    ringMisSlots,
                    insideRdMacroPx,
                    blackSections,
                    insideRdVramMacroCols,
                    inFrustumInsideRdVramMacroCols,
                    disallowedLodSlots,
                    disallowedLodPx,
                    insideRdEvictedSections,
                    firstStaleSample,
                    vanillaUnloadedOrUngeneratedCols,
                    0,
                    0);
        }

        static final AuditSample UNPARSED =
                new AuditSample(
                        false, true, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, "", 0, 0,
                        0);
    }

    private static AuditSample parseAuditResponse(HttpResponse<String> httpResp) {
        return parseAuditResponse(httpResp, false);
    }

    static AuditSample parseAuditResponse(
            HttpResponse<String> httpResp, boolean inFlightAllowRearMissingCols) {
        if (httpResp == null || httpResp.statusCode() < 200 || httpResp.statusCode() >= 300) {
            return AuditSample.UNPARSED;
        }
        String body = httpResp.body();
        if (body == null || body.isBlank() || !body.contains("\"ok\":true")) {
            return AuditSample.UNPARSED;
        }
        int holePx = Math.max(0, VoxelCDebugCli.extractInt(body, "interiorSkyHolePixelCount", 0));
        int moatPx = Math.max(0, VoxelCDebugCli.extractInt(body, "seamMoatSkyPixelCount", 0));
        int missingCols = Math.max(0, VoxelCDebugCli.extractInt(body, "missingColumns", 0));
        int inFrustumMissingCols =
                body.contains("\"inFrustumMissingColumns\"")
                        ? Math.max(
                                0,
                                VoxelCDebugCli.extractInt(
                                        body, "inFrustumMissingColumns", missingCols))
                        : missingCols;
        int unbakedMoatCols = Math.max(0, VoxelCDebugCli.extractInt(body, "unbakedMoatColumns", 0));
        int vanillaUnloadedCols =
                Math.max(
                        0,
                        VoxelCDebugCli.extractInt(body, "vanillaUnloadedOrUngeneratedColumns", 0));
        int staleLod0Slots =
                Math.max(0, VoxelCDebugCli.extractInt(body, "outsideRdStaleLod0SlotCount", 0));
        int staleLod0Px =
                Math.max(0, VoxelCDebugCli.extractInt(body, "outsideRdStaleLod0PixelCount", 0));
        int retainedHandoffLod0Slots =
                Math.max(
                        0,
                        VoxelCDebugCli.extractInt(body, "retainedUnbakedHandoffLod0SlotCount", 0));
        int mixedLodCols = Math.max(0, VoxelCDebugCli.extractInt(body, "mixedLodColumnCount", 0));
        int ringMisSlots =
                Math.max(0, VoxelCDebugCli.extractInt(body, "lodRingMismatchSlotCount", 0));
        int insideRdMacroPx =
                Math.max(0, VoxelCDebugCli.extractInt(body, "insideRdMacroPixelCount", 0));
        int blackSections = Math.max(0, VoxelCDebugCli.extractInt(body, "blackSectionCount", 0));
        int insideRdVramMacroCols =
                Math.max(0, VoxelCDebugCli.extractInt(body, "insideRdVramMacroColumns", 0));
        int inFrustumInsideRdVramMacroCols =
                body.contains("\"inFrustumInsideRdVramMacroColumns\"")
                        ? Math.max(
                                0,
                                VoxelCDebugCli.extractInt(
                                        body,
                                        "inFrustumInsideRdVramMacroColumns",
                                        insideRdVramMacroCols))
                        : insideRdVramMacroCols;
        int disallowedLodSlots =
                Math.max(0, VoxelCDebugCli.extractInt(body, "disallowedLodSlotCount", 0));
        int disallowedLodPx =
                Math.max(0, VoxelCDebugCli.extractInt(body, "disallowedLodPixelCount", 0));
        int insideRdEvictedSections =
                Math.max(0, VoxelCDebugCli.extractInt(body, "insideRdEvictedSectionCount", 0));
        int sentinelMaterialSlots =
                Math.max(0, VoxelCDebugCli.extractInt(body, "sentinelMaterialSlotCount", 0));
        int sentinelMaterialQuads =
                Math.max(0, VoxelCDebugCli.extractInt(body, "sentinelMaterialQuadCount", 0));
        boolean rawPassed = CliSupport.extractBool(body, "passed", true);
        boolean hardOtherDefects =
                insideRdMacroPx > 0
                        || blackSections > 0
                        || disallowedLodSlots > 0
                        || disallowedLodPx > 0
                        || staleLod0Slots > 0
                        || staleLod0Px > 0
                        || mixedLodCols > 0
                        || insideRdEvictedSections > 0
                        || sentinelMaterialSlots > 0
                        || sentinelMaterialQuads > 0;
        boolean failed;
        if (inFlightAllowRearMissingCols) {
            boolean ringExceeded = ringMisSlots > COLD_IN_FLIGHT_MAX_RING_MISMATCH_SLOTS;
            boolean otherDefects =
                    hardOtherDefects || inFrustumInsideRdVramMacroCols > 0 || ringExceeded;
            boolean explainedByAllowedTransient =
                    missingCols > 0
                            || insideRdVramMacroCols > 0
                            || (ringMisSlots > 0 && !ringExceeded);
            failed =
                    (!rawPassed && (!explainedByAllowedTransient || otherDefects))
                            || holePx > 0
                            || moatPx > 0
                            || inFrustumMissingCols > 0
                            || unbakedMoatCols > 0
                            || otherDefects;
        } else {
            failed =
                    !rawPassed
                            || holePx > 0
                            || moatPx > 0
                            || missingCols > 0
                            || unbakedMoatCols > 0
                            || insideRdVramMacroCols > 0
                            || hardOtherDefects
                            || ringMisSlots > 0;
        }
        String firstStaleSample = staleLod0Slots > 0 ? extractFirstStaleLod0Sample(body) : "";
        return new AuditSample(
                true,
                failed,
                holePx,
                moatPx,
                missingCols,
                inFrustumMissingCols,
                unbakedMoatCols,
                staleLod0Slots,
                staleLod0Px,
                retainedHandoffLod0Slots,
                mixedLodCols,
                ringMisSlots,
                insideRdMacroPx,
                blackSections,
                insideRdVramMacroCols,
                inFrustumInsideRdVramMacroCols,
                disallowedLodSlots,
                disallowedLodPx,
                insideRdEvictedSections,
                firstStaleSample,
                vanillaUnloadedCols,
                sentinelMaterialSlots,
                sentinelMaterialQuads);
    }

    @SuppressWarnings("unchecked")
    private static String extractFirstStaleLod0Sample(String body) {
        try {
            Map<String, Object> root = CliSupport.parseJsonObject(body);
            Map<String, Object> li = CliSupport.jsonObj(root, "lodIntegrity");
            List<Object> samples = CliSupport.jsonList(li, "samples");
            Map<String, Object> chosen = null;
            for (Object item : samples) {
                if (item instanceof Map<?, ?> raw) {
                    Map<String, Object> m = (Map<String, Object>) raw;
                    if (chosen == null) {
                        chosen = m;
                    }
                    if (CliSupport.jsonInt(m, "lod", -1) == 0) {
                        chosen = m;
                        break;
                    }
                }
            }
            if (chosen == null) {
                return "";
            }
            return String.format(
                    Locale.ROOT,
                    "sx=%d,sy=%d,sz=%d,cheb=%d,px=%d",
                    CliSupport.jsonInt(chosen, "sx", 0),
                    CliSupport.jsonInt(chosen, "sy", 0),
                    CliSupport.jsonInt(chosen, "sz", 0),
                    CliSupport.jsonInt(chosen, "cheb", 0),
                    CliSupport.jsonInt(chosen, "pixels", 0));
        } catch (RuntimeException _) {
            return "";
        }
    }

    static ProbeSample parseProbeResponse(HttpResponse<String> httpResp) {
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
        boolean failed =
                !CliSupport.extractBool(body, "ok", true)
                        || !CliSupport.extractBool(body, "passed", true)
                        || aba > 0
                        || fl > 0
                        || rot > 0;
        return new ProbeSample(true, failed, aba, fl, rot);
    }
}
