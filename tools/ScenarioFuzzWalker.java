import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Deterministic seeded exploratory fuzz-walk planner &amp; executor ({@code action: "fuzz-walk"})
 * for {@link ScenarioRunnerCommand}. Drives player-like adversarial flight trajectories (reversals,
 * altitude dives/climbs, speed variation, bounded teleports) with periodic {@code frame-audit}
 * checkpoints and continuous Arena/VVL telemetry monitoring — fully reproducible from its logged
 * {@code seed}.
 */
public final class ScenarioFuzzWalker {

    private static final double MIN_PITCH_DEG = -25.0;
    private static final double MAX_PITCH_DEG = 55.0;
    private static final double MIN_TELEPORT_JUMP_M = 48.0;

    static final Set<String> DEFAULT_AUDIT_CHECKS =
            Set.of(
                    "zeroHoles",
                    "zeroInsideRdMacro",
                    "zeroBlackSections",
                    "zeroMissingColumns",
                    "maxActiveLod",
                    "zeroStaleLod0",
                    "zeroMixedLod",
                    "zeroInsideRdEvicted",
                    "zeroVvl");

    public record FuzzConfig(
            long seed,
            int segments,
            double segmentSeconds,
            long stepMs,
            double speedMin,
            double speedMax,
            double minY,
            double maxY,
            double maxRadius,
            double reversalChance,
            double teleportChance,
            int auditEverySegments) {}

    public record PoseWaypoint(
            double x, double y, double z, double yaw, double pitch, boolean teleport) {}

    public record SegmentPlan(
            int index,
            double yaw,
            double pitch,
            double speed,
            boolean reversal,
            boolean teleported,
            List<PoseWaypoint> waypoints) {}

    record FuzzOutcome(long seed, String summary) {}

    private ScenarioFuzzWalker() {}

    /**
     * Generates a 100% deterministic exploratory flight trajectory from {@code cfg.seed()},
     * clamping every waypoint strictly within {@code [minY, maxY]} and {@code maxRadius} of {@code
     * (startX, startZ)}.
     */
    public static List<SegmentPlan> planTrajectory(
            double startX, double startY, double startZ, FuzzConfig cfg) {
        Random rng = new Random(cfg.seed());
        int segCount = Math.max(1, cfg.segments());
        long stepMs = Math.max(1L, cfg.stepMs());
        int stepsPerSeg = Math.max(1, (int) Math.round((cfg.segmentSeconds() * 1000.0) / stepMs));
        double minY = Math.min(cfg.minY(), cfg.maxY());
        double maxY = Math.max(cfg.minY(), cfg.maxY());
        double speedMin = Math.max(0.1, Math.min(cfg.speedMin(), cfg.speedMax()));
        double speedMax = Math.max(speedMin, Math.max(cfg.speedMin(), cfg.speedMax()));
        double maxRadius = Math.max(1.0, cfg.maxRadius());
        double revChance = Math.clamp(cfg.reversalChance(), 0.0, 1.0);
        double tpChance = Math.clamp(cfg.teleportChance(), 0.0, 1.0);

        double curX = startX;
        double curY = Math.clamp(startY, minY, maxY);
        double curZ = startZ;
        double prevYaw = normalizeYaw(rng.nextDouble() * 360.0);

        List<SegmentPlan> plans = new ArrayList<>(segCount);
        for (int seg = 0; seg < segCount; seg++) {
            boolean teleport = rng.nextDouble() < tpChance;
            boolean reversal = !teleport && seg > 0 && rng.nextDouble() < revChance;
            double segYaw;
            double segPitch;
            if (teleport) {
                double[] tp = pickTeleportTarget(rng, startX, startZ, curX, curZ, maxRadius);
                curX = tp[0];
                curZ = tp[1];
                curY = minY + rng.nextDouble() * (maxY - minY);
                segYaw = normalizeYaw(rng.nextDouble() * 360.0);
                segPitch =
                        Math.clamp(-10.0 + rng.nextDouble() * 48.0, MIN_PITCH_DEG, MAX_PITCH_DEG);
            } else {
                if (reversal) {
                    segYaw = normalizeYaw(prevYaw + 180.0 + (rng.nextDouble() * 44.0 - 22.0));
                } else if (seg == 0) {
                    segYaw = prevYaw;
                } else {
                    segYaw = normalizeYaw(prevYaw + (rng.nextDouble() * 140.0 - 70.0));
                }
                segPitch =
                        Math.clamp(-10.0 + rng.nextDouble() * 48.0, MIN_PITCH_DEG, MAX_PITCH_DEG);
            }

            double speed = speedMin + rng.nextDouble() * (speedMax - speedMin);
            double stepDist = speed * (stepMs / 1000.0);
            double targetY = minY + rng.nextDouble() * (maxY - minY);
            double dyPerStep = (targetY - curY) / stepsPerSeg;

            List<PoseWaypoint> waypoints = new ArrayList<>(stepsPerSeg);
            double activeYaw = segYaw;
            for (int i = 0; i < stepsPerSeg; i++) {
                if (i == 0 && teleport) {
                    waypoints.add(new PoseWaypoint(curX, curY, curZ, activeYaw, segPitch, true));
                    continue;
                }
                double[] vec = ProbeCommand.computeFlightVector(activeYaw, stepDist);
                double nx = curX + vec[0];
                double nz = curZ + vec[1];
                if (Math.hypot(nx - startX, nz - startZ) > maxRadius) {
                    activeYaw =
                            normalizeYaw(
                                    Math.toDegrees(Math.atan2(-(startX - curX), startZ - curZ)));
                    double[] inward = ProbeCommand.computeFlightVector(activeYaw, stepDist);
                    nx = curX + inward[0];
                    nz = curZ + inward[1];
                    double r = Math.hypot(nx - startX, nz - startZ);
                    if (r > maxRadius) {
                        double scale = (maxRadius * 0.999) / r;
                        nx = startX + (nx - startX) * scale;
                        nz = startZ + (nz - startZ) * scale;
                    }
                }
                curX = nx;
                curZ = nz;
                curY = Math.clamp(curY + dyPerStep, minY, maxY);
                waypoints.add(new PoseWaypoint(curX, curY, curZ, activeYaw, segPitch, false));
            }
            plans.add(
                    new SegmentPlan(
                            seg,
                            segYaw,
                            segPitch,
                            speed,
                            reversal,
                            teleport,
                            List.copyOf(waypoints)));
            prevYaw = segYaw;
        }
        return List.copyOf(plans);
    }

    static FuzzOutcome executeFuzzWalkStep(
            HttpClient http,
            int port,
            String stepId,
            Map<String, Object> step,
            double[] camPos,
            Long cliSeedOverride,
            boolean failFast,
            int vvlBefore,
            long lod0EvictBefore,
            long pausedRejectBefore,
            long uploadFailBefore,
            List<String> failures)
            throws Exception {
        Set<String> checks = ScenarioRunnerCommand.stringSet(step.get("checks"));
        ScenarioRunnerCommand.validateKnownChecks(
                checks, ScenarioRunnerCommand.KNOWN_FLIGHT_CHECKS, failures);
        Set<String> auditChecks =
                step.containsKey("auditChecks")
                        ? ScenarioRunnerCommand.stringSet(step.get("auditChecks"))
                        : DEFAULT_AUDIT_CHECKS;
        ScenarioRunnerCommand.validateKnownChecks(
                auditChecks, ScenarioRunnerCommand.KNOWN_AUDIT_CHECKS, failures);

        long seed =
                cliSeedOverride != null
                        ? cliSeedOverride
                        : ScenarioRunnerCommand.longVal(step, "seed", System.currentTimeMillis());
        int segments = Math.max(1, ScenarioRunnerCommand.integer(step, "segments", 6));
        double segmentSeconds =
                Math.max(0.01, ScenarioRunnerCommand.num(step, "segmentSeconds", 4.0));
        long stepMs = Math.max(1L, ScenarioRunnerCommand.integer(step, "stepMs", 100));
        double speedMin = ScenarioRunnerCommand.num(step, "speedMin", 18.0);
        double speedMax = ScenarioRunnerCommand.num(step, "speedMax", 38.0);
        double minY = ScenarioRunnerCommand.num(step, "minY", 76.0);
        double maxY = ScenarioRunnerCommand.num(step, "maxY", 240.0);
        double maxRadius = ScenarioRunnerCommand.num(step, "maxRadius", 600.0);
        double reversalChance = ScenarioRunnerCommand.num(step, "reversalChance", 0.35);
        double teleportChance = ScenarioRunnerCommand.num(step, "teleportChance", 0.15);
        int auditEvery = Math.max(1, ScenarioRunnerCommand.integer(step, "auditEverySegments", 2));
        String settle = ScenarioRunnerCommand.str(step, "settle", "drain");
        int settleTimeoutMs = ScenarioRunnerCommand.integer(step, "settleTimeoutMs", 1500);
        int maxGenPct = ScenarioRunnerCommand.integer(step, "maxGeneralPoolPct", -1);

        ScenarioRunnerCommand.updateCameraPos(http, port, camPos);
        double startX = ScenarioRunnerCommand.num(step, "x", camPos[0]);
        double startY = ScenarioRunnerCommand.num(step, "y", camPos[1]);
        double startZ = ScenarioRunnerCommand.num(step, "z", camPos[2]);

        FuzzConfig cfg =
                new FuzzConfig(
                        seed,
                        segments,
                        segmentSeconds,
                        stepMs,
                        speedMin,
                        speedMax,
                        minY,
                        maxY,
                        maxRadius,
                        reversalChance,
                        teleportChance,
                        auditEvery);
        List<SegmentPlan> plan = planTrajectory(startX, startY, startZ, cfg);

        boolean anyArenaPaused = false;
        int peakGenPct = 0;
        int auditsRun = 0;
        int segmentsRun = 0;
        double lastX = startX;
        double lastY = startY;
        double lastZ = startZ;

        for (SegmentPlan seg : plan) {
            segmentsRun++;
            List<PoseWaypoint> wps = seg.waypoints();
            for (int i = 0; i < wps.size(); i++) {
                long t0 = System.nanoTime();
                PoseWaypoint wp = wps.get(i);
                lastX = wp.x();
                lastY = wp.y();
                lastZ = wp.z();
                String pose =
                        String.format(
                                Locale.ROOT,
                                "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"tickFreeze\":false}",
                                wp.x(),
                                wp.y(),
                                wp.z(),
                                wp.yaw(),
                                wp.pitch());
                VoxelCDebugCli.post(http, port, "/api/automation/pose", pose, 15);
                if ((i % 2) == 0 || i == wps.size() - 1) {
                    String st = ScenarioRunnerCommand.safeGetStatus(http, port);
                    if (st.contains("\"arenaPaused\":true")) {
                        anyArenaPaused = true;
                    }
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

            boolean isCheckpoint =
                    ((seg.index() + 1) % auditEvery == 0) || (seg.index() == plan.size() - 1);
            if (isCheckpoint) {
                ScenarioRunnerCommand.applySettle(http, port, settle, settleTimeoutMs);
                auditsRun++;
                List<String> checkpointFails = new ArrayList<>();
                ScenarioRunnerCommand.evaluateFrameAudit(
                        http,
                        port,
                        stepId + "_seg" + seg.index(),
                        step,
                        auditChecks,
                        vvlBefore,
                        lod0EvictBefore,
                        pausedRejectBefore,
                        uploadFailBefore,
                        checkpointFails);
                if (!checkpointFails.isEmpty()) {
                    PoseWaypoint endWp = wps.getLast();
                    failures.add(
                            String.format(
                                    Locale.ROOT,
                                    "fuzzFail(seed=%d,seg=%d,pose=%.1f,%.1f,%.1f,yaw=%.0f)",
                                    seed,
                                    seg.index(),
                                    endWp.x(),
                                    endWp.y(),
                                    endWp.z(),
                                    endWp.yaw()));
                    failures.addAll(checkpointFails);
                    if (failFast) {
                        break;
                    }
                }
            }
        }

        camPos[0] = lastX;
        camPos[1] = lastY;
        camPos[2] = lastZ;

        String stEnd = ScenarioRunnerCommand.safeGetStatus(http, port);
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

        String summary =
                String.format(
                        Locale.ROOT,
                        "fuzzWalk(seed=%d segments=%d/%d audits=%d peakGen=%d%% lod0Evict=%d)",
                        seed,
                        segmentsRun,
                        plan.size(),
                        auditsRun,
                        peakGenPct,
                        deltaLod0Evict);
        return new FuzzOutcome(seed, summary);
    }

    private static double[] pickTeleportTarget(
            Random rng, double startX, double startZ, double curX, double curZ, double maxRadius) {
        double safeR = Math.max(0.5, maxRadius - 1.0);
        double minJump = Math.min(MIN_TELEPORT_JUMP_M, safeR);
        for (int attempt = 0; attempt < 24; attempt++) {
            double theta = rng.nextDouble() * Math.PI * 2.0;
            double rad = Math.sqrt(rng.nextDouble()) * safeR;
            double tx = startX + Math.cos(theta) * rad;
            double tz = startZ + Math.sin(theta) * rad;
            if (Math.hypot(tx - curX, tz - curZ) >= minJump) {
                return new double[] {tx, tz};
            }
        }
        // Deterministic opposite-side fallback guaranteeing jump >= minJump inside maxRadius.
        double dx = curX - startX;
        double dz = curZ - startZ;
        double d = Math.hypot(dx, dz);
        double ux = d > 1e-6 ? (-dx / d) : 1.0;
        double uz = d > 1e-6 ? (-dz / d) : 0.0;
        double r = Math.min(safeR, Math.max(minJump, safeR * 0.85));
        return new double[] {startX + ux * r, startZ + uz * r};
    }

    private static double normalizeYaw(double deg) {
        double y = deg % 360.0;
        return y < 0.0 ? (y + 360.0) : y;
    }
}
