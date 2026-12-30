import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * Adversarial Random FreeCam Explorer ({@code java tools/VoxelCDebugCli.java freecam-explore})
 * reproducing the exact manual F6 + Freeze + Detached FreeCam inspection workflow across both saved
 * bookmarks and randomized virgin cold-flight stops.
 */
final class FreeCamExplorerCommand {

    private static final int DEFAULT_STOPS = 5;
    private static final double DEFAULT_SPEED_MPS = 75.0;
    private static final double DEFAULT_FLIGHT_SEC = 5.0;
    private static final long SETTLE_WAIT_MS = 2_000L;

    private FreeCamExplorerCommand() {}

    record VistaPose(String tag, double x, double y, double z, double yaw, double pitch) {}

    record CaptureRecord(
            String id,
            String source,
            double x,
            double y,
            double z,
            double yaw,
            double pitch,
            String imagePath,
            int holePx,
            int moatPx,
            int missingCols,
            int vanillaUnloadedOrUngeneratedCols,
            int blackSections,
            int mixedLodCols,
            int ringMisSlots,
            int staleLod0Slots,
            int vvlErrors,
            boolean frozenInstant,
            boolean auditPassed,
            List<String> failureReasons) {}

    record ExploreReport(
            long seed,
            int stops,
            int bookmarkCount,
            List<CaptureRecord> captures,
            List<CaptureRecord> settledAudits,
            Path manifestPath) {
        ExploreReport(
                long seed,
                int stops,
                int bookmarkCount,
                List<CaptureRecord> captures,
                Path manifestPath) {
            this(seed, stops, bookmarkCount, captures, List.of(), manifestPath);
        }
    }

    static int handleFreeCamExplore(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        long seed =
                ColdRandomFlightOracle.parseSeedOpt(
                        args, System.nanoTime() ^ 0x9E37_79B9_7F4A_7C15L);
        int stops = Math.clamp(VoxelCDebugCli.parseIntOpt(args, "--stops", DEFAULT_STOPS), 0, 20);
        double speedMps =
                Math.clamp(parseDoubleOpt(args, "--speed-mps", DEFAULT_SPEED_MPS), 20.0, 150.0);
        double flightSec =
                Math.clamp(parseDoubleOpt(args, "--flight-sec", DEFAULT_FLIGHT_SEC), 1.0, 20.0);
        String rawBookmarks = VoxelCDebugCli.parseStrOpt(args, "--bookmarks", "");
        List<String> bookmarks = new ArrayList<>();
        if (!rawBookmarks.isBlank()) {
            for (String b : rawBookmarks.split(",")) {
                String trimmed = b.trim();
                if (!trimmed.isEmpty()) {
                    bookmarks.add(trimmed);
                }
            }
        }
        String outDirStr = VoxelCDebugCli.parseStrOpt(args, "--out-dir", "build/freecam_explore");
        Path outDir = Path.of(outDirStr).toAbsolutePath().normalize();
        ExploreReport rep =
                runExplore(http, port, seed, stops, speedMps, flightSec, bookmarks, outDir, 100L);
        out.println(Files.readString(rep.manifestPath(), StandardCharsets.UTF_8));
        boolean allPassed =
                rep.captures().stream().allMatch(CaptureRecord::auditPassed)
                        && rep.settledAudits().stream().allMatch(CaptureRecord::auditPassed);
        if (!allPassed) {
            err.println(
                    "[FREECAM_EXPLORE_FAILED] One or more FreeCam captures or settled audits failed");
            return 1;
        }
        return 0;
    }

    static List<VistaPose> planFreeCamVistas(
            double anchorX,
            double anchorY,
            double anchorZ,
            double flightYaw,
            SplittableRandom rng) {
        double lookBackYaw = normalizeYaw(flightYaw + rng.nextDouble(-25.0, 25.0));
        double sideYaw =
                normalizeYaw(
                        flightYaw
                                + (rng.nextBoolean() ? 75.0 : -75.0)
                                + rng.nextDouble(-15.0, 15.0));
        double underYaw = normalizeYaw(flightYaw + rng.nextDouble(-180.0, 180.0));
        return List.of(
                // 1. Panorama seam overview across L0/L1/L2/L3/L4 horizon we just cold-baked
                new VistaPose(
                        "panorama",
                        anchorX,
                        Math.clamp(anchorY + 45.0, 150.0, 260.0),
                        anchorZ,
                        lookBackYaw,
                        28.0 + rng.nextDouble(12.0)),
                // 2. Low close-up inspecting ice/water seams, cliff waterfalls, and forest log
                // sides
                new VistaPose(
                        "closeup",
                        anchorX + rng.nextDouble(-48.0, 48.0),
                        86.0 + rng.nextDouble(34.0),
                        anchorZ + rng.nextDouble(-48.0, 48.0),
                        sideYaw,
                        32.0 + rng.nextDouble(22.0)),
                // 3. Adversarial bedrock underside inspection (always below y=-64 looking up!)
                new VistaPose(
                        "underside",
                        anchorX + rng.nextDouble(-24.0, 24.0),
                        -78.0,
                        anchorZ + rng.nextDouble(-24.0, 24.0),
                        underYaw,
                        -58.0 + rng.nextDouble(20.0)));
    }

    static ExploreReport runExplore(
            HttpClient http,
            int port,
            long seed,
            int stops,
            double speedMps,
            double flightSec,
            List<String> bookmarks,
            Path outDir,
            long stepMs)
            throws Exception {
        Files.createDirectories(outDir);
        SplittableRandom rng = new SplittableRandom(seed ^ 0x517C_C1B7_2722_0A95L);
        List<CaptureRecord> captures = new ArrayList<>();
        List<CaptureRecord> settledAudits = new ArrayList<>();

        // 1. Visit saved F6 bookmarks first (restores exact saved anchor + [Frozen] + [FreeCam]
        // state!)
        if (bookmarks != null) {
            for (String bm : bookmarks) {
                HttpResponse<String> gotoResp =
                        VoxelCDebugCli.post(
                                http,
                                port,
                                "/api/automation/bookmarks",
                                "{\"action\":\"goto\",\"id\":" + VoxelCDebugCli.quote(bm) + "}",
                                45);
                if (gotoResp.statusCode() < 200 || gotoResp.statusCode() >= 300) {
                    continue;
                }
                if (stepMs > 0L) {
                    Thread.sleep(Math.min(1500L, stepMs * 10L));
                }
                String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
                double cx = extractDouble(st, "camX", 0.0);
                double cy = extractDouble(st, "camY", 0.0);
                double cz = extractDouble(st, "camZ", 0.0);
                double yaw = extractDouble(st, "yaw", 0.0);
                double pitch = extractDouble(st, "pitch", 0.0);
                String id = "bm_" + sanitizeId(bm);
                captures.add(
                        auditAndCapture(
                                http, port, id, "bookmark:" + bm, cx, cy, cz, yaw, pitch, outDir));
            }
            // Ensure clean unfrozen state before random cold flights
            VoxelCDebugCli.post(
                    http,
                    port,
                    "/api/control/freeze",
                    "{\"frozen\":false,\"withFreecam\":true}",
                    15);
        }

        // 2. Randomized cold-flight stops + Freeze + Detached FreeCam multi-angle inspections
        Set<Long> cachedPages =
                ColdRandomFlightOracle.loadCachedLod1PageKeys(
                        Path.of("voxelc-adapter/run/cache/voxelc/lod"));
        double[] baseOrigin = ColdRandomFlightOracle.pickUncachedVirginOrigin(seed, cachedPages);
        double curX = baseOrigin[0];
        double curY = 175.0;
        double curZ = baseOrigin[2];

        for (int stop = 1; stop <= stops; stop++) {
            double yaw = rng.nextDouble(-180.0, 180.0);
            double pitch = 24.0 + rng.nextDouble(10.0);
            if (stop > 1) {
                double jumpDist = 450.0 + rng.nextDouble(450.0);
                double jumpAngle = rng.nextDouble(0.0, Math.PI * 2.0);
                curX += Math.cos(jumpAngle) * jumpDist;
                curZ += Math.sin(jumpAngle) * jumpDist;
                curY = 155.0 + rng.nextDouble(65.0);
            }
            ProbeCommand.setPoseOnly(http, port, curX, curY, curZ, yaw, pitch, false);
            ColdFrontierAndFlightCommand.awaitColdStartTerrain(http, port, curX, curZ, stepMs);

            int steps = Math.max(5, (int) Math.round(flightSec * 10.0));
            double stepDist = speedMps * 0.1;
            double yawRate = rng.nextDouble(-3.5, 3.5);
            for (int s = 0; s < steps; s++) {
                long t0 = System.nanoTime();
                yaw = normalizeYaw(yaw + yawRate);
                double[] back = VisualOracleProbes.computeBackwardFlightVector(yaw, stepDist);
                curX += back[0];
                curZ += back[1];
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/automation/pose",
                        String.format(
                                Locale.ROOT,
                                "{\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f,\"tickFreeze\":false}",
                                curX,
                                curY,
                                curZ,
                                yaw,
                                pitch),
                        15);
                if (stepMs > 0L) {
                    long used = (System.nanoTime() - t0) / 1_000_000L;
                    if (used < stepMs) {
                        Thread.sleep(stepMs - used);
                    }
                }
            }

            // Freeze streaming & enter Detached FreeCam (exact F6 + FreeCam workflow!)
            VoxelCDebugCli.post(
                    http,
                    port,
                    "/api/control/freeze",
                    "{\"frozen\":true,\"withFreecam\":true}",
                    15);
            try {
                List<VistaPose> vistas = planFreeCamVistas(curX, curY, curZ, yaw, rng);
                for (VistaPose vp : vistas) {
                    VoxelCDebugCli.post(
                            http,
                            port,
                            "/api/control/freecam",
                            String.format(
                                    Locale.ROOT,
                                    "{\"enabled\":true,\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"yaw\":%.2f,\"pitch\":%.2f}",
                                    vp.x(),
                                    vp.y(),
                                    vp.z(),
                                    vp.yaw(),
                                    vp.pitch()),
                            15);
                    if (stepMs > 0L) {
                        Thread.sleep(Math.min(400L, stepMs * 3L));
                    }
                    String id = String.format(Locale.ROOT, "stop%02d_%s", stop, vp.tag());
                    captures.add(
                            auditAndCapture(
                                    http,
                                    port,
                                    id,
                                    "freecam_stop_" + stop,
                                    vp.x(),
                                    vp.y(),
                                    vp.z(),
                                    vp.yaw(),
                                    vp.pitch(),
                                    outDir));
                }
            } finally {
                VoxelCDebugCli.post(
                        http,
                        port,
                        "/api/control/freeze",
                        "{\"frozen\":false,\"withFreecam\":true}",
                        15);
            }
            if (stepMs > 0L) {
                Thread.sleep(SETTLE_WAIT_MS);
            }
            settledAudits.add(
                    auditAndCapture(
                            http,
                            port,
                            String.format(Locale.ROOT, "stop%02d_settled", stop),
                            "freecam_stop_" + stop + "_settled",
                            curX,
                            curY,
                            curZ,
                            yaw,
                            pitch,
                            outDir,
                            false,
                            false));
        }

        Path manifestPath = outDir.resolve("manifest.json");
        writeManifest(
                manifestPath,
                seed,
                stops,
                bookmarks != null ? bookmarks.size() : 0,
                captures,
                settledAudits);
        return new ExploreReport(
                seed,
                stops,
                bookmarks != null ? bookmarks.size() : 0,
                List.copyOf(captures),
                List.copyOf(settledAudits),
                manifestPath);
    }

    private static CaptureRecord auditAndCapture(
            HttpClient http,
            int port,
            String id,
            String source,
            double x,
            double y,
            double z,
            double yaw,
            double pitch,
            Path outDir)
            throws Exception {
        return auditAndCapture(http, port, id, source, x, y, z, yaw, pitch, outDir, true, true);
    }

    private static CaptureRecord auditAndCapture(
            HttpClient http,
            int port,
            String id,
            String source,
            double x,
            double y,
            double z,
            double yaw,
            double pitch,
            Path outDir,
            boolean frozenInstant,
            boolean saveScreenshot)
            throws Exception {
        String auditBody = buildFrameAuditRequestBody(id, frozenInstant);
        HttpResponse<String> auditResp =
                VoxelCDebugCli.post(http, port, "/api/inspect/frame-audit", auditBody, 45);
        ColdFrontierAndFlightCommand.AuditSample audit =
                ColdFrontierAndFlightCommand.parseAuditResponse(auditResp, false);
        int vvl = 0;
        try {
            String st = VoxelCDebugCli.get(http, port, "/api/automation/status", 15).body();
            vvl = VoxelCDebugCli.extractInt(st, "vvlVoxelCErrorCount", 0);
        } catch (Exception _) {
            // Best-effort VVL read
        }

        String savedPng = "";
        if (saveScreenshot) {
            String capReq =
                    "{\"mode\":\"views\",\"view\":\"SHADED\",\"label\":"
                            + VoxelCDebugCli.quote(id)
                            + ",\"includeHand\":false}";
            HttpResponse<String> capResp =
                    VoxelCDebugCli.post(http, port, "/api/capture/run", capReq, 65);
            savedPng = copyCapturedShadedPng(capResp.body(), outDir, id);
        }
        List<String> failureReasons = collectFailureReasons(audit, vvl, frozenInstant);

        return new CaptureRecord(
                id,
                source,
                x,
                y,
                z,
                yaw,
                pitch,
                savedPng,
                audit.parsed() ? audit.holePx() : -1,
                audit.parsed() ? audit.moatPx() : -1,
                audit.parsed() ? audit.missingCols() : -1,
                audit.parsed() ? audit.vanillaUnloadedOrUngeneratedCols() : -1,
                audit.parsed() ? audit.blackSections() : -1,
                audit.parsed() ? audit.mixedLodCols() : -1,
                audit.parsed() ? audit.ringMisSlots() : -1,
                audit.parsed() ? audit.staleLod0Slots() : -1,
                vvl,
                frozenInstant,
                failureReasons.isEmpty(),
                failureReasons);
    }

    static String buildFrameAuditRequestBody(String id, boolean activeFlightHandoff) {
        return "{\"label\":"
                + VoxelCDebugCli.quote(id)
                + ",\"strict360\":false,\"checkUnbakedMoats\":false,\"activeFlightHandoff\":"
                + activeFlightHandoff
                + "}";
    }

    static List<String> collectFailureReasons(
            ColdFrontierAndFlightCommand.AuditSample audit, int vvlErrors) {
        return collectFailureReasons(audit, vvlErrors, false);
    }

    static List<String> collectFailureReasons(
            ColdFrontierAndFlightCommand.AuditSample audit, int vvlErrors, boolean frozenInstant) {
        List<String> reasons = new ArrayList<>();
        if (audit == null || !audit.parsed()) {
            reasons.add("audit_unparsed");
        } else {
            if (audit.holePx() > 0) {
                reasons.add("holePx=" + audit.holePx());
            }
            if (audit.moatPx() > 0) {
                reasons.add("moatPx=" + audit.moatPx());
            }
            if (audit.missingCols() > 0) {
                reasons.add("missingCols=" + audit.missingCols());
            }
            if (audit.unbakedMoatCols() > 0) {
                reasons.add("unbakedMoatCols=" + audit.unbakedMoatCols());
            }
            if (audit.blackSections() > 0) {
                reasons.add("blackSections=" + audit.blackSections());
            }
            if (!frozenInstant && audit.ringMisSlots() > 0) {
                reasons.add("ringMisSlots=" + audit.ringMisSlots());
            }
            if (audit.mixedLodCols() > 0) {
                reasons.add("mixedLodCols=" + audit.mixedLodCols());
            }
            if (!frozenInstant && audit.insideRdMacroPx() > 0) {
                reasons.add("insideRdMacroPx=" + audit.insideRdMacroPx());
            }
            if (!frozenInstant && audit.insideRdVramMacroCols() > 0) {
                reasons.add("insideRdVramMacroCols=" + audit.insideRdVramMacroCols());
            }
            if (!frozenInstant && audit.staleLod0Slots() > 0) {
                reasons.add("staleLod0Slots=" + audit.staleLod0Slots());
            }
            if (audit.disallowedLodSlots() > 0) {
                reasons.add("disallowedLodSlots=" + audit.disallowedLodSlots());
            }
            if (audit.insideRdEvictedSections() > 0) {
                reasons.add("insideRdEvictedSections=" + audit.insideRdEvictedSections());
            }
            if (audit.sentinelMaterialSlotCount() > 0 || audit.sentinelMaterialQuadCount() > 0) {
                reasons.add(
                        "sentinelMaterialSlots="
                                + audit.sentinelMaterialSlotCount()
                                + "(quads="
                                + audit.sentinelMaterialQuadCount()
                                + ")");
            }
            boolean onlyTransientLag =
                    frozenInstant
                            && (audit.ringMisSlots() > 0
                                    || audit.staleLod0Slots() > 0
                                    || audit.insideRdVramMacroCols() > 0
                                    || audit.insideRdMacroPx() > 0);
            if (audit.failed() && reasons.isEmpty() && !onlyTransientLag) {
                reasons.add("raw_frame_audit_failed");
            }
        }
        if (vvlErrors > 0) {
            reasons.add("vvlErrors=" + vvlErrors);
        }
        return List.copyOf(reasons);
    }

    private static String copyCapturedShadedPng(
            String captureResponseBody, Path outDir, String id) {
        if (captureResponseBody == null || captureResponseBody.isBlank()) {
            return "";
        }
        try {
            Map<String, Object> root = CliSupport.parseJsonObject(captureResponseBody);
            String capDirStr = CliSupport.jsonStr(root, "outputDir", "");
            if (capDirStr.isBlank()) {
                capDirStr = CliSupport.jsonStr(root, "captureDir", "");
            }
            if (capDirStr.isBlank()) {
                return "";
            }
            Path capDir = Path.of(capDirStr);
            if (!Files.isDirectory(capDir)) {
                return "";
            }
            Path src = null;
            for (String candidate :
                    List.of("view_shaded.png", "shaded.png", "SHADED.png", "final_color.png")) {
                Path p = capDir.resolve(candidate);
                if (Files.isRegularFile(p)) {
                    src = p;
                    break;
                }
            }
            if (src == null) {
                try (var stream = Files.list(capDir)) {
                    src =
                            stream.filter(p ->
                                            p.getFileName()
                                                    .toString()
                                                    .toLowerCase(Locale.ROOT)
                                                    .endsWith(".png"))
                                    .findFirst()
                                    .orElse(null);
                }
            }
            if (src == null) {
                return "";
            }
            Path dst = outDir.resolve(id + ".png");
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
            return dst.toAbsolutePath().normalize().toString();
        } catch (Exception _) {
            return "";
        }
    }

    private static void writeManifest(
            Path manifestPath,
            long seed,
            int stops,
            int bookmarkCount,
            List<CaptureRecord> captures,
            List<CaptureRecord> settledAudits)
            throws Exception {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("{\"ok\":true,\"seed\":")
                .append(seed)
                .append(",\"stops\":")
                .append(stops)
                .append(",\"bookmarks\":")
                .append(bookmarkCount)
                .append(",\"captureCount\":")
                .append(captures.size())
                .append(",\"captures\":[");
        appendCaptureRecords(sb, captures);
        sb.append("],\"settledAudits\":[");
        appendCaptureRecords(sb, settledAudits);
        sb.append("]}\n");
        Files.writeString(manifestPath, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void appendCaptureRecords(StringBuilder sb, List<CaptureRecord> records) {
        for (int i = 0; i < records.size(); i++) {
            CaptureRecord c = records.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append(
                    String.format(
                            Locale.ROOT,
                            "{\"id\":%s,\"source\":%s,\"x\":%.1f,\"y\":%.1f,\"z\":%.1f,"
                                    + "\"yaw\":%.1f,\"pitch\":%.1f,\"imagePath\":%s,"
                                    + "\"holePx\":%d,\"moatPx\":%d,\"missingCols\":%d,"
                                    + "\"vanillaUnloadedOrUngeneratedCols\":%d,"
                                    + "\"blackSections\":%d,\"mixedLodCols\":%d,\"ringMisSlots\":%d,"
                                    + "\"staleLod0Slots\":%d,\"vvlErrors\":%d,"
                                    + "\"frozenInstant\":%s,\"auditPassed\":%s,"
                                    + "\"failureReasons\":%s}",
                            VoxelCDebugCli.quote(c.id()),
                            VoxelCDebugCli.quote(c.source()),
                            c.x(),
                            c.y(),
                            c.z(),
                            c.yaw(),
                            c.pitch(),
                            VoxelCDebugCli.quote(c.imagePath()),
                            c.holePx(),
                            c.moatPx(),
                            c.missingCols(),
                            c.vanillaUnloadedOrUngeneratedCols(),
                            c.blackSections(),
                            c.mixedLodCols(),
                            c.ringMisSlots(),
                            c.staleLod0Slots(),
                            c.vvlErrors(),
                            c.frozenInstant(),
                            c.auditPassed(),
                            CliSupport.quoteStringList(c.failureReasons())));
        }
    }

    private static double parseDoubleOpt(List<String> args, String flag, double defVal) {
        String raw = VoxelCDebugCli.parseStrOpt(args, flag, "");
        return raw.isBlank() ? defVal : Double.parseDouble(raw.trim());
    }

    private static double extractDouble(String json, String key, double defVal) {
        try {
            Map<String, Object> root = CliSupport.parseJsonObject(json);
            return CliSupport.jsonDouble(root, key, defVal);
        } catch (Exception _) {
            return defVal;
        }
    }

    private static String sanitizeId(String raw) {
        return raw.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    }

    private static double normalizeYaw(double deg) {
        double v = ((deg + 180.0) % 360.0 + 360.0) % 360.0 - 180.0;
        return Double.isFinite(v) ? v : 0.0;
    }
}
