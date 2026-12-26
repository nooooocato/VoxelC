import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Stream;

/**
 * Long seeded pseudo-random curving/zig-zag/reversing high-speed backward flight stress oracle
 * ({@code COLD_RANDOM_FLIGHT}) over virgin unbaked amplified terrain.
 *
 * <p>Closes the fixed-route blind spot by driving 20–30 s of randomized multi-leg backward flight,
 * sampling {@code frame-audit} and {@code TemporalOscilloscope} at random mid-flight timestamps,
 * and gating visual continuity, CPU Render-Thread p50/p95 latency, high-priority dirty bounds, and
 * active mesher queue liveness.
 */
final class ColdRandomFlightOracle {

    static final long DEFAULT_SEED = 0x5643_4C4F_4434L;
    static final double DEFAULT_SPEED_MPS = 50.0;
    static final double DEFAULT_DURATION_SEC = 25.0;
    static final double DEFAULT_ORIGIN_Y = 185.0;
    static final int PROBE_FRAMES = 24;
    static final int CHECKPOINT_COUNT = 5;
    static final double MAX_CPU_P50_MS = 4.0;
    static final double MAX_CPU_P95_MS = 6.5;
    static final int MAX_HIGH_PRIO_DIRTY = 256;
    static final int STARVATION_PENDING_THRESHOLD = 2_000;
    static final int MAX_STARVATION_STREAK_STEPS = 10;

    private ColdRandomFlightOracle() {}

    record Waypoint(double x, double y, double z, double yaw, double pitch, boolean checkpoint) {}

    record RandomRoutePlan(
            long seed,
            double[] origin,
            double speedMps,
            double durationSec,
            List<Waypoint> waypoints) {}

    static long parseSeedOpt(List<String> args, long defaultSeed) {
        String raw = VoxelCDebugCli.parseStrOpt(args, "--seed", "");
        return parseSeedValue(raw, defaultSeed);
    }

    static long parseSeedValue(Object raw, long defaultSeed) {
        if (raw == null) {
            return defaultSeed;
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) {
            return defaultSeed;
        }
        if ("random".equalsIgnoreCase(text)) {
            long mixed =
                    System.nanoTime() ^ (System.currentTimeMillis() << 21) ^ 0x9E37_79B9_7F4A_7C15L;
            return mixed == defaultSeed ? (mixed ^ 0xBF58_476D_1CE4_E5B9L) : mixed;
        }
        return text.startsWith("0x") || text.startsWith("0X")
                ? Long.parseUnsignedLong(text.substring(2), 16)
                : Long.parseLong(text);
    }

    static double[] deriveVirginOrigin(long seed) {
        SplittableRandom rng = new SplittableRandom(seed ^ 0xD1B5_4A32_D192_ED03L);
        int rx = 96 + rng.nextInt(64);
        int rz = 96 + rng.nextInt(64);
        int signX = rng.nextBoolean() ? 1 : -1;
        int signZ = rng.nextBoolean() ? 1 : -1;
        double ox = signX * (rx * 512.0 + 128.0);
        double oz = signZ * (rz * 512.0 + 128.0);
        return new double[] {ox, DEFAULT_ORIGIN_Y, oz};
    }

    /**
     * Picks a virgin far-field origin with zero overlapping pre-baked {@code L1} pages inside
     * {@code ±3} pages of the start footprint, stepping deterministically if prior runs left cache
     * data.
     */
    static double[] pickUncachedVirginOrigin(long seed, Set<Long> cachedLod1PageKeys) {
        if (cachedLod1PageKeys == null || cachedLod1PageKeys.isEmpty()) {
            return deriveVirginOrigin(seed);
        }
        for (int attempt = 0; attempt < 32; attempt++) {
            double[] cand = deriveVirginOrigin(seed + attempt * 0x9E37_79B9_7F4A_7C15L);
            if (countOverlappingCachedLod1Pages(cand[0], cand[2], cachedLod1PageKeys, 3) == 0) {
                return cand;
            }
        }
        return deriveVirginOrigin(seed ^ 0x94D0_49BB_1331_11EBL);
    }

    static int countOverlappingCachedLod1Pages(
            double worldX, double worldZ, Set<Long> cachedLod1PageKeys, int radiusPages) {
        if (cachedLod1PageKeys == null || cachedLod1PageKeys.isEmpty()) {
            return 0;
        }
        int basePx = Math.floorDiv((int) Math.floor(worldX / 16.0), 8);
        int basePz = Math.floorDiv((int) Math.floor(worldZ / 16.0), 8);
        int hits = 0;
        for (int dz = -radiusPages; dz <= radiusPages; dz++) {
            for (int dx = -radiusPages; dx <= radiusPages; dx++) {
                long pk = (((long) (basePx + dx)) << 32) | ((basePz + dz) & 0xFFFF_FFFFL);
                if (cachedLod1PageKeys.contains(pk)) {
                    hits++;
                }
            }
        }
        return hits;
    }

    /**
     * Fast header-only scan of live {@code .vclod5} segment files collecting existing {@code L1}
     * page keys.
     */
    static Set<Long> loadCachedLod1PageKeys(Path lodCacheRoot) {
        Set<Long> keys = new HashSet<>();
        if (lodCacheRoot == null || !Files.isDirectory(lodCacheRoot)) {
            return keys;
        }
        try (Stream<Path> walk = Files.walk(lodCacheRoot, 4)) {
            List<Path> segments =
                    walk.filter(p ->
                                    Files.isRegularFile(p)
                                            && p.getFileName().toString().endsWith(".vclod5"))
                            .toList();
            ByteBuffer hdr = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN);
            for (Path seg : segments) {
                try (FileChannel ch = FileChannel.open(seg, StandardOpenOption.READ)) {
                    long size = ch.size();
                    long pos = 0L;
                    while (pos + 52 <= size) {
                        hdr.clear();
                        if (ch.read(hdr, pos) < 52) {
                            break;
                        }
                        hdr.flip();
                        int magic = hdr.getInt(0);
                        int flags = hdr.getInt(4);
                        long packedPageKey = hdr.getLong(8);
                        int compLen = hdr.getInt(16);
                        if (magic != 0x5643_5035 || compLen < 0) {
                            break;
                        }
                        int epoch = hdr.getInt(24);
                        int trailer = epoch >= 5 ? 4 : 0;
                        long recLen = 52L + compLen + trailer;
                        if (pos + recLen > size) {
                            break;
                        }
                        if ((flags & 1) == 0) { // live record
                            int lod = (int) ((packedPageKey >>> 56) & 0xFFL);
                            if (lod == 1) {
                                int px = (int) ((packedPageKey << 8) >> 36);
                                int pz = (int) ((packedPageKey << 36) >> 36);
                                keys.add((((long) px) << 32) | (pz & 0xFFFF_FFFFL));
                            }
                        }
                        pos += recLen;
                    }
                } catch (Exception _) {
                    // Best-effort cold-cache scanner
                }
            }
        } catch (Exception _) {
            // Best-effort cold-cache scanner
        }
        return keys;
    }

    static RandomRoutePlan generateRoute(
            long seed, double[] explicitOrigin, double speedMps, double durationSec) {
        double speed = Math.clamp(speedMps, 30.0, 90.0);
        double dur = Math.clamp(durationSec, 5.0, 60.0);
        double[] origin =
                (explicitOrigin != null && explicitOrigin.length >= 3)
                        ? new double[] {explicitOrigin[0], explicitOrigin[1], explicitOrigin[2]}
                        : deriveVirginOrigin(seed);

        SplittableRandom rng = new SplittableRandom(seed);
        double probeTimeSec = CHECKPOINT_COUNT * (PROBE_FRAMES / 60.0);
        double cruiseSec = Math.max(2.0, dur - probeTimeSec);
        int totalSteps = Math.max(20, (int) Math.round(cruiseSec * 10.0));

        // Choose CHECKPOINT_COUNT random well-spaced mid-flight sampling steps across [18%..94%].
        boolean[] cpMask = new boolean[totalSteps + 1];
        int firstZone = Math.max(3, (int) Math.round(totalSteps * 0.18));
        int lastZone = Math.max(firstZone + CHECKPOINT_COUNT, (int) Math.round(totalSteps * 0.94));
        int span = Math.max(CHECKPOINT_COUNT, lastZone - firstZone);
        for (int c = 0; c < CHECKPOINT_COUNT; c++) {
            int segStart = firstZone + (c * span) / CHECKPOINT_COUNT;
            int segEnd =
                    Math.max(segStart + 1, firstZone + ((c + 1) * span) / CHECKPOINT_COUNT - 1);
            int pick =
                    Math.clamp(
                            segStart + rng.nextInt(Math.max(1, segEnd - segStart)), 2, totalSteps);
            cpMask[pick] = true;
        }

        double x = origin[0];
        double y = origin[1];
        double z = origin[2];
        double yaw = rng.nextDouble(-180.0, 180.0);
        double pitch = rng.nextDouble(22.0, 30.0);
        double stepDist = speed * 0.1;

        int legRemaining = rng.nextInt(20, 36);
        double yawRateDegPerStep = rng.nextDouble(-2.2, 2.2);
        double verticalRatePerStep = rng.nextDouble(-0.4, 0.4);

        List<Waypoint> waypoints = new ArrayList<>(totalSteps);
        for (int step = 1; step <= totalSteps; step++) {
            if (--legRemaining <= 0) {
                int maneuver = rng.nextInt(10);
                if (maneuver < 4) {
                    legRemaining = rng.nextInt(24, 42);
                    yawRateDegPerStep = rng.nextDouble(-2.8, 2.8);
                } else if (maneuver < 8) {
                    legRemaining = rng.nextInt(15, 23);
                    double sign = rng.nextBoolean() ? 1.0 : -1.0;
                    yawRateDegPerStep = sign * rng.nextDouble(4.0, 6.2);
                } else {
                    legRemaining = rng.nextInt(22, 29);
                    double sign = rng.nextBoolean() ? 1.0 : -1.0;
                    yawRateDegPerStep = sign * rng.nextDouble(6.4, 7.6);
                }
                verticalRatePerStep = rng.nextDouble(-0.6, 0.6);
                pitch = Math.clamp(pitch + rng.nextDouble(-3.0, 3.0), 20.0, 34.0);
            }
            yaw = normalizeYaw(yaw + yawRateDegPerStep);
            y = Math.clamp(y + verticalRatePerStep, 150.0, 225.0);
            double[] back = VisualOracleProbes.computeBackwardFlightVector(yaw, stepDist);
            x += back[0];
            z += back[1];
            waypoints.add(new Waypoint(x, y, z, yaw, pitch, cpMask[step]));
        }
        return new RandomRoutePlan(seed, origin, speed, dur, List.copyOf(waypoints));
    }

    static ProbeCommand.SemanticOutcome runColdRandomFlightProbe(
            HttpClient http,
            int port,
            long seed,
            double[] explicitOrigin,
            double speedMps,
            double durationSec,
            boolean reportOnly,
            long stepMs)
            throws Exception {
        Set<Long> cachedPages =
                loadCachedLod1PageKeys(Path.of("voxelc-adapter/run/cache/voxelc/lod"));
        double[] resolvedOrigin =
                (explicitOrigin != null && explicitOrigin.length >= 3)
                        ? explicitOrigin
                        : pickUncachedVirginOrigin(seed, cachedPages);
        int preFlightOverlap =
                countOverlappingCachedLod1Pages(
                        resolvedOrigin[0], resolvedOrigin[2], cachedPages, 3);
        boolean coldCacheVerified = preFlightOverlap == 0;
        RandomRoutePlan route = generateRoute(seed, resolvedOrigin, speedMps, durationSec);
        double ox = route.origin()[0];
        double oy = route.origin()[1];
        double oz = route.origin()[2];
        double initYaw = route.waypoints().isEmpty() ? 35.0 : route.waypoints().getFirst().yaw();
        double initPitch =
                route.waypoints().isEmpty() ? 24.0 : route.waypoints().getFirst().pitch();

        ProbeCommand.setPoseOnly(http, port, ox, oy, oz, initYaw, initPitch, false);
        ColdFrontierAndFlightCommand.StartupWaitResult startup =
                ColdFrontierAndFlightCommand.awaitColdStartTerrain(http, port, ox, oz, stepMs);
        String startSt = startup.statusBody();
        int vvlStart = VoxelCDebugCli.extractInt(startSt, "vvlVoxelCErrorCount", 0);
        int vvlMax = vvlStart;

        int stepsSampled = 0;
        int residentPeak = Math.max(0, VoxelCDebugCli.extractInt(startSt, "residentSections", 0));
        int pendingPeak = Math.max(0, VoxelCDebugCli.extractInt(startSt, "terrainPendingCount", 0));
        int dirtyPeak = Math.max(0, VoxelCDebugCli.extractInt(startSt, "terrainDirtyCount", 0));
        int highPrioDirtyMax =
                Math.max(0, VoxelCDebugCli.extractInt(startSt, "terrainHighPrioDirtyCount", 0));
        int starvationStreak = 0;
        int starvationStreakMax = 0;

        List<Double> cpuSamples = new ArrayList<>(64);
        int probesChecked = 0;
        int probeFailures = 0;
        int abaMax = 0;
        int flashMax = 0;
        int rotHoleMax = 0;

        int auditsChecked = 0;
        int auditFailures = 0;
        int auditHolePxMax = 0;
        int auditMoatPxMax = 0;
        int auditNaturalArchSkyPxMax = 0;
        int auditMissingColsMax = 0;
        int auditInFrustumMissingColsMax = 0;
        int auditUnbakedMoatColsMax = 0;
        int auditInFrustumInsideRdVramMacroColsMax = 0;
        int auditStaleLod0SlotsMax = 0;
        int auditBlackSectionsMax = 0;

        double probeOffsetX = 0.0;
        double probeOffsetZ = 0.0;
        int cpIndex = 0;

        for (int i = 0; i < route.waypoints().size(); i++) {
            long t0 = System.nanoTime();
            Waypoint wp = route.waypoints().get(i);
            double curX = wp.x() + probeOffsetX;
            double curZ = wp.z() + probeOffsetZ;
            VoxelCDebugCli.post(
                    http,
                    port,
                    "/api/automation/pose",
                    String.format(
                            Locale.ROOT,
                            "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"tickFreeze\":false}",
                            curX,
                            wp.y(),
                            curZ,
                            wp.yaw(),
                            wp.pitch()),
                    15);
            String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
            stepsSampled++;
            vvlMax =
                    Math.max(
                            vvlMax, VoxelCDebugCli.extractInt(st, "vvlVoxelCErrorCount", vvlStart));
            residentPeak =
                    Math.max(residentPeak, VoxelCDebugCli.extractInt(st, "residentSections", 0));
            int pending = Math.max(0, VoxelCDebugCli.extractInt(st, "terrainPendingCount", 0));
            int dirty = Math.max(0, VoxelCDebugCli.extractInt(st, "terrainDirtyCount", 0));
            int highPrio =
                    Math.max(0, VoxelCDebugCli.extractInt(st, "terrainHighPrioDirtyCount", 0));
            int queued = Math.max(0, VoxelCDebugCli.extractInt(st, "terrainQueuedCount", 0));
            int inFlight = Math.max(0, VoxelCDebugCli.extractInt(st, "terrainInFlightCount", 0));
            int pendingUpload =
                    Math.max(0, VoxelCDebugCli.extractInt(st, "terrainPendingUploadCount", 0));
            pendingPeak = Math.max(pendingPeak, pending);
            dirtyPeak = Math.max(dirtyPeak, dirty);
            highPrioDirtyMax = Math.max(highPrioDirtyMax, highPrio);

            if (pending >= STARVATION_PENDING_THRESHOLD
                    && queued == 0
                    && inFlight == 0
                    && pendingUpload == 0) {
                starvationStreak++;
                starvationStreakMax = Math.max(starvationStreakMax, starvationStreak);
            } else {
                starvationStreak = 0;
            }

            if ((i % 5) == 4) {
                double cpuMs = sampleCpuTotalMs(http, port);
                if (Double.isFinite(cpuMs) && cpuMs >= 0.0) {
                    cpuSamples.add(cpuMs);
                }
            }

            if (wp.checkpoint()) {
                cpIndex++;
                double[] backPerFrame =
                        VisualOracleProbes.computeBackwardFlightVector(
                                wp.yaw(), route.speedMps() / 60.0);
                String probeReq =
                        String.format(
                                Locale.ROOT,
                                "{\"schema\":1,\"frames\":%d,\"yawDegPerFrame\":0.0,\"pitchDegPerFrame\":0.0,"
                                        + "\"moveVecPerFrame\":[%.4f,0.0,%.4f],\"settle\":\"none\","
                                        + "\"oracles\":[\"abaFlicker\",\"flash\",\"rotationalHole\"],\"label\":%s}",
                                PROBE_FRAMES,
                                backPerFrame[0],
                                backPerFrame[1],
                                VoxelCDebugCli.quote("cold_rand_cp" + cpIndex));
                ColdFrontierAndFlightCommand.ProbeSample sample =
                        ColdFrontierAndFlightCommand.parseProbeResponse(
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
                probeOffsetX += backPerFrame[0] * PROBE_FRAMES;
                probeOffsetZ += backPerFrame[1] * PROBE_FRAMES;

                String auditReq =
                        "{\"label\":"
                                + VoxelCDebugCli.quote("cold_rand_audit_cp" + cpIndex)
                                + ",\"strict360\":false,\"checkUnbakedMoats\":false,\"activeFlightHandoff\":true}";
                HttpResponse<String> auditResp =
                        VoxelCDebugCli.post(http, port, "/api/inspect/frame-audit", auditReq, 45);
                ColdFrontierAndFlightCommand.AuditSample audit =
                        ColdFrontierAndFlightCommand.parseAuditResponse(auditResp, true);
                if (audit.parsed()) {
                    auditsChecked++;
                    VerifiedSkyResult skyCheck =
                            verifyHoleClustersViaXray(
                                    http,
                                    port,
                                    auditResp.body(),
                                    audit.holePx(),
                                    audit.moatPx(),
                                    audit.inFrustumMissingCols(),
                                    audit.unbakedMoatCols());
                    auditHolePxMax = Math.max(auditHolePxMax, skyCheck.verifiedHolePx());
                    auditMoatPxMax = Math.max(auditMoatPxMax, skyCheck.verifiedMoatPx());
                    auditNaturalArchSkyPxMax =
                            Math.max(auditNaturalArchSkyPxMax, skyCheck.naturalArchSkyPx());
                    auditMissingColsMax = Math.max(auditMissingColsMax, audit.missingCols());
                    auditInFrustumMissingColsMax =
                            Math.max(auditInFrustumMissingColsMax, audit.inFrustumMissingCols());
                    auditUnbakedMoatColsMax =
                            Math.max(auditUnbakedMoatColsMax, audit.unbakedMoatCols());
                    auditInFrustumInsideRdVramMacroColsMax =
                            Math.max(
                                    auditInFrustumInsideRdVramMacroColsMax,
                                    audit.inFrustumInsideRdVramMacroCols());
                    auditStaleLod0SlotsMax =
                            Math.max(auditStaleLod0SlotsMax, audit.staleLod0Slots());
                    auditBlackSectionsMax = Math.max(auditBlackSectionsMax, audit.blackSections());
                    boolean onlyNaturalArch =
                            audit.failed()
                                    && skyCheck.verifiedHolePx() == 0
                                    && skyCheck.verifiedMoatPx() == 0
                                    && skyCheck.naturalArchSkyPx() > 0
                                    && audit.inFrustumMissingCols() == 0
                                    && audit.unbakedMoatCols() == 0
                                    && audit.inFrustumInsideRdVramMacroCols() == 0
                                    && audit.staleLod0Slots() == 0
                                    && audit.blackSections() == 0
                                    && audit.disallowedLodSlots() == 0
                                    && audit.mixedLodCols() == 0
                                    && audit.insideRdEvictedSections() == 0
                                    && audit.ringMisSlots()
                                            <= ColdFrontierAndFlightCommand
                                                    .COLD_IN_FLIGHT_MAX_RING_MISMATCH_SLOTS;
                    if (audit.failed() && !onlyNaturalArch) {
                        auditFailures++;
                    }
                } else if (audit.failed()) {
                    auditFailures++;
                }
            }

            if (stepMs > 0L) {
                long usedMs = (System.nanoTime() - t0) / 1_000_000L;
                if (usedMs < stepMs) {
                    Thread.sleep(stepMs - usedMs);
                }
            }
        }

        ColdFrontierAndFlightCommand.awaitPostFlightPendingDrain(http, port, stepMs);
        HttpResponse<String> settledResp =
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/inspect/frame-audit",
                        "{\"label\":\"cold_rand_settled_audit\",\"strict360\":false,\"checkUnbakedMoats\":false}",
                        45);
        ColdFrontierAndFlightCommand.AuditSample settledAudit =
                ColdFrontierAndFlightCommand.parseAuditResponse(settledResp, false);
        boolean settledChecked = settledAudit.parsed();
        VerifiedSkyResult settledSky =
                settledChecked
                        ? verifyHoleClustersViaXray(
                                http,
                                port,
                                settledResp.body(),
                                settledAudit.holePx(),
                                settledAudit.moatPx(),
                                settledAudit.missingCols(),
                                settledAudit.unbakedMoatCols())
                        : new VerifiedSkyResult(-1, -1, 0);
        int settledMissingCols = settledChecked ? settledAudit.missingCols() : -1;
        int settledUnbakedMoatCols = settledChecked ? settledAudit.unbakedMoatCols() : -1;
        int settledHolePx = settledChecked ? settledSky.verifiedHolePx() : -1;
        int settledNaturalArchSkyPx = settledChecked ? settledSky.naturalArchSkyPx() : 0;
        int settledInsideRdVramMacroCols =
                settledChecked ? settledAudit.insideRdVramMacroCols() : -1;
        boolean settledOnlyNaturalArch =
                settledChecked
                        && settledAudit.failed()
                        && settledSky.verifiedHolePx() == 0
                        && settledSky.verifiedMoatPx() == 0
                        && settledSky.naturalArchSkyPx() > 0
                        && settledMissingCols == 0
                        && settledUnbakedMoatCols == 0
                        && settledInsideRdVramMacroCols == 0
                        && settledAudit.staleLod0Slots() == 0
                        && settledAudit.blackSections() == 0
                        && settledAudit.disallowedLodSlots() == 0
                        && settledAudit.mixedLodCols() == 0
                        && settledAudit.insideRdEvictedSections() == 0
                        && settledAudit.ringMisSlots() == 0;
        boolean settledFailed =
                !settledChecked || (settledAudit.failed() && !settledOnlyNaturalArch);

        double[] sortedCpu =
                cpuSamples.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double cpuP50 = percentile(sortedCpu, 0.50);
        double cpuP95 = percentile(sortedCpu, 0.95);
        double cpuMax = sortedCpu.length == 0 ? -1.0 : sortedCpu[sortedCpu.length - 1];
        int vvlErrors = Math.max(0, vvlMax - vvlStart);

        boolean strictPassed =
                evaluateStrictPassed(
                        stepsSampled,
                        route.waypoints().size(),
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
                        settledChecked,
                        settledFailed,
                        settledMissingCols,
                        settledUnbakedMoatCols,
                        settledHolePx,
                        settledInsideRdVramMacroCols,
                        sortedCpu.length,
                        cpuP50,
                        cpuP95,
                        highPrioDirtyMax,
                        starvationStreakMax,
                        vvlErrors);
        boolean passed = reportOnly ? (stepsSampled > 0 && probesChecked > 0) : strictPassed;

        String json =
                String.format(
                        Locale.ROOT,
                        "{\"id\":\"COLD_RANDOM_FLIGHT\",\"passed\":%s,\"strictPassed\":%s,\"reportOnly\":%s,"
                                + "\"coldCacheVerified\":%s,\"preFlightCachedPagesOverlapping\":%d,"
                                + "\"seed\":%d,\"origin\":[%.1f,%.1f,%.1f],\"speedMps\":%.1f,\"durationSec\":%.1f,"
                                + "\"rdChunks\":%d,\"stepsSampled\":%d,\"residentSectionsPeak\":%d,"
                                + "\"terrainPendingPeak\":%d,\"terrainDirtyPeak\":%d,"
                                + "\"terrainHighPrioDirtyMax\":%d,\"dirtyStarvationStreakMax\":%d,"
                                + "\"cpuSamples\":%d,\"cpuP50Ms\":%.3f,\"cpuP95Ms\":%.3f,\"cpuMaxMs\":%.3f,"
                                + "\"probesChecked\":%d,\"probeFailures\":%d,"
                                + "\"abaFlickerMax\":%d,\"flashMax\":%d,\"rotHoleMax\":%d,"
                                + "\"auditsChecked\":%d,\"auditFailures\":%d,"
                                + "\"auditHolePxMax\":%d,\"auditMoatPxMax\":%d,\"auditNaturalArchSkyPxMax\":%d,"
                                + "\"auditMissingColsMax\":%d,\"auditInFrustumMissingColsMax\":%d,"
                                + "\"auditUnbakedMoatColsMax\":%d,\"auditInFrustumInsideRdVramMacroColsMax\":%d,"
                                + "\"auditStaleLod0SlotsMax\":%d,\"auditBlackSectionsMax\":%d,"
                                + "\"settledAuditChecked\":%s,\"settledMissingCols\":%d,"
                                + "\"settledUnbakedMoatCols\":%d,\"settledHolePx\":%d,\"settledNaturalArchSkyPx\":%d,"
                                + "\"settledInsideRdVramMacroCols\":%d,\"vvlErrors\":%d}",
                        passed,
                        strictPassed,
                        reportOnly,
                        coldCacheVerified,
                        preFlightOverlap,
                        route.seed(),
                        ox,
                        oy,
                        oz,
                        route.speedMps(),
                        route.durationSec(),
                        startup.rdChunks(),
                        stepsSampled,
                        residentPeak,
                        pendingPeak,
                        dirtyPeak,
                        highPrioDirtyMax,
                        starvationStreakMax,
                        sortedCpu.length,
                        cpuP50,
                        cpuP95,
                        cpuMax,
                        probesChecked,
                        probeFailures,
                        abaMax,
                        flashMax,
                        rotHoleMax,
                        auditsChecked,
                        auditFailures,
                        auditHolePxMax,
                        auditMoatPxMax,
                        auditNaturalArchSkyPxMax,
                        auditMissingColsMax,
                        auditInFrustumMissingColsMax,
                        auditUnbakedMoatColsMax,
                        auditInFrustumInsideRdVramMacroColsMax,
                        auditStaleLod0SlotsMax,
                        auditBlackSectionsMax,
                        settledChecked,
                        settledMissingCols,
                        settledUnbakedMoatCols,
                        settledHolePx,
                        settledNaturalArchSkyPx,
                        settledInsideRdVramMacroCols,
                        vvlErrors);
        return new ProbeCommand.SemanticOutcome(passed, json);
    }

    static boolean evaluateStrictPassed(
            int stepsSampled,
            int expectedSteps,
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
            boolean settledChecked,
            boolean settledFailed,
            int settledMissingCols,
            int settledUnbakedMoatCols,
            int settledHolePx,
            int settledInsideRdVramMacroCols,
            int cpuSamples,
            double cpuP50Ms,
            double cpuP95Ms,
            int highPrioDirtyMax,
            int starvationStreakMax,
            int vvlErrors) {
        boolean probesClean =
                stepsSampled >= expectedSteps
                        && probesChecked >= 4
                        && probeFailures == 0
                        && abaMax == 0
                        && flashMax == 0
                        && rotHoleMax == 0;
        boolean inFlightAuditsClean =
                auditsChecked >= 4
                        && auditFailures == 0
                        && auditHolePxMax == 0
                        && auditMoatPxMax == 0
                        && auditInFrustumMissingColsMax == 0
                        && auditInFrustumInsideRdVramMacroColsMax == 0
                        && auditUnbakedMoatColsMax == 0;
        boolean settledClean =
                settledChecked
                        && !settledFailed
                        && settledMissingCols == 0
                        && settledUnbakedMoatCols == 0
                        && settledHolePx == 0
                        && settledInsideRdVramMacroCols == 0;
        boolean perfAndQueueHealthy =
                cpuSamples >= 4
                        && Double.isFinite(cpuP50Ms)
                        && cpuP50Ms <= MAX_CPU_P50_MS
                        && Double.isFinite(cpuP95Ms)
                        && cpuP95Ms <= MAX_CPU_P95_MS
                        && highPrioDirtyMax <= MAX_HIGH_PRIO_DIRTY
                        && starvationStreakMax < MAX_STARVATION_STREAK_STEPS;
        return probesClean
                && inFlightAuditsClean
                && settledClean
                && perfAndQueueHealthy
                && vvlErrors == 0;
    }

    static double percentile(double[] sorted, double p) {
        if (sorted == null || sorted.length == 0) {
            return -1.0;
        }
        int idx = Math.clamp((int) Math.ceil(p * sorted.length) - 1, 0, sorted.length - 1);
        return sorted[idx];
    }

    private static double sampleCpuTotalMs(HttpClient http, int port) {
        try {
            HttpResponse<String> resp = VoxelCDebugCli.get(http, port, "/api/metrics", 10);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300 || resp.body() == null) {
                return Double.NaN;
            }
            Map<String, Object> root = CliSupport.parseJsonObject(resp.body());
            Map<String, Object> latest = CliSupport.jsonObj(root, "latest");
            double v = CliSupport.jsonDouble(latest, "cpuTotalMs", Double.NaN);
            return Double.isFinite(v) ? v : CliSupport.jsonDouble(root, "cpuTotalMs", Double.NaN);
        } catch (Exception _) {
            return Double.NaN;
        }
    }

    private record VerifiedSkyResult(
            int verifiedHolePx, int verifiedMoatPx, int naturalArchSkyPx) {}

    /**
     * Verifies 2D flood-fill {@code holeClusters} on amplified terrain via {@code
     * /api/inspect/pixel} {@code skyRayDiagnosis}: genuine open sky through natural mountain arches
     * ({@code NO_FAILURE_DETECTED} with {@code 0} missing/unbaked-moat columns) is separated from
     * true rendering holes/moats.
     */
    @SuppressWarnings("unchecked")
    private static VerifiedSkyResult verifyHoleClustersViaXray(
            HttpClient http,
            int port,
            String auditBody,
            int rawHolePx,
            int rawMoatPx,
            int missingCols,
            int unbakedMoatCols) {
        if ((rawHolePx <= 0 && rawMoatPx <= 0)
                || missingCols > 0
                || unbakedMoatCols > 0
                || auditBody == null
                || auditBody.isBlank()) {
            return new VerifiedSkyResult(rawHolePx, rawMoatPx, 0);
        }
        try {
            Map<String, Object> root = CliSupport.parseJsonObject(auditBody);
            List<Object> clusters = CliSupport.jsonList(root, "holeClusters");
            if (clusters.isEmpty()) {
                return new VerifiedSkyResult(rawHolePx, rawMoatPx, 0);
            }
            int verifiedHole = 0;
            int verifiedMoat = 0;
            int naturalArch = 0;
            for (Object item : clusters) {
                if (!(item instanceof Map<?, ?> raw)) {
                    continue;
                }
                Map<String, Object> c = (Map<String, Object>) raw;
                int px = CliSupport.jsonInt(c, "pixels", 0);
                int cx = CliSupport.jsonInt(c, "centerX", -1);
                int cy = CliSupport.jsonInt(c, "centerY", -1);
                boolean isMoat = Boolean.TRUE.equals(c.get("seamMoat"));
                boolean naturalOpenSky =
                        cx >= 0 && cy >= 0 && isXrayNoFailureOpenSky(http, port, cx, cy);
                if (naturalOpenSky) {
                    naturalArch += px;
                } else if (isMoat) {
                    verifiedMoat += px;
                } else {
                    verifiedHole += px;
                }
            }
            return new VerifiedSkyResult(verifiedHole, verifiedMoat, naturalArch);
        } catch (Exception _) {
            return new VerifiedSkyResult(rawHolePx, rawMoatPx, 0);
        }
    }

    private static boolean isXrayNoFailureOpenSky(HttpClient http, int port, int px, int py) {
        try {
            HttpResponse<String> resp =
                    VoxelCDebugCli.post(
                            http,
                            port,
                            "/api/inspect/pixel",
                            "{\"x\":" + px + ",\"y\":" + py + "}",
                            15);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300 || resp.body() == null) {
                return false;
            }
            Map<String, Object> root = CliSupport.parseJsonObject(resp.body());
            Map<String, Object> lodCtx = CliSupport.jsonObj(root, "lodContext");
            Map<String, Object> skyDiag = CliSupport.jsonObj(lodCtx, "skyRayDiagnosis");
            return "NO_FAILURE_DETECTED".equals(CliSupport.jsonStr(skyDiag, "diagnosis", ""));
        } catch (Exception _) {
            return false;
        }
    }

    private static double normalizeYaw(double deg) {
        double v = ((deg + 180.0) % 360.0 + 360.0) % 360.0 - 180.0;
        return Double.isFinite(v) ? v : 0.0;
    }
}
