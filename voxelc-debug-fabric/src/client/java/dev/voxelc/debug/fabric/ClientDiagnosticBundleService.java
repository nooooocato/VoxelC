package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.capture.ImageRoiAndGridComposer;
import dev.voxelc.debug.core.capture.PassArtifactDecoder;
import dev.voxelc.debug.core.capture.PassTimingAggregator;
import dev.voxelc.debug.fabric.xray.ClientPixelXRayService;
import dev.voxelc.debug.fabric.xray.PixelXRayJsonFormatter;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import javax.imageio.ImageIO;

/**
 * One-shot Agent scene health diagnostic ({@code mode: "diagnose"}): combines live status, 3-sample
 * zero-copy top-5 slowest World/Hand GPU sub-passes, Phase 1/2/Hand overflow/VVL alerts,
 * center-pixel X-ray summary, and a coordinate-ruled {@code <= 1280px} preview PNG into one compact
 * {@code agent_summary.json} (~2–3 KB).
 */
final class ClientDiagnosticBundleService {

    private final Supplier<String> statusJsonSupplier;
    private final ClientPassProfiler passProfiler;
    private final CaptureDirectoryManager dirManager;
    private final VvlErrorTracker vvlTracker;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;
    private final Supplier<ClientPixelXRayService> xraySupplier;

    ClientDiagnosticBundleService(
            Supplier<String> statusJsonSupplier,
            ClientPassProfiler passProfiler,
            CaptureDirectoryManager dirManager,
            VvlErrorTracker vvlTracker,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier,
            Supplier<ClientPixelXRayService> xraySupplier) {
        this.statusJsonSupplier = Objects.requireNonNull(statusJsonSupplier, "statusJsonSupplier");
        this.passProfiler = Objects.requireNonNull(passProfiler, "passProfiler");
        this.dirManager = Objects.requireNonNull(dirManager, "dirManager");
        this.vvlTracker = Objects.requireNonNull(vvlTracker, "vvlTracker");
        this.coordinatorSupplier =
                Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
        this.xraySupplier = Objects.requireNonNull(xraySupplier, "xraySupplier");
    }

    CompletableFuture<String> runDiagnose(JsonObject req) {
        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return CompletableFuture.completedFuture(
                    errorJson("GPU_SESSION_NOT_READY", "GpuRenderSession is not initialized yet"));
        }
        String label =
                req.has("label") && !req.get("label").isJsonNull()
                        ? req.get("label").getAsString()
                        : "diagnose";
        int samples = req.has("samples") ? Math.clamp(req.get("samples").getAsInt(), 1, 8) : 3;

        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();
        String statusJson = statusJsonSupplier.get();

        return passProfiler
                .collectProfileSamples(samples, true)
                .thenComposeAsync(
                        profileBatch ->
                                coordinator
                                        .armCapture(CaptureRequest.summary(label, true))
                                        .thenComposeAsync(
                                                summarySnap ->
                                                        runCenterXRayAsync()
                                                                .thenApplyAsync(
                                                                        xrayJson ->
                                                                                writeBundle(
                                                                                        label,
                                                                                        statusJson,
                                                                                        profileBatch
                                                                                                .snapshots(),
                                                                                        summarySnap,
                                                                                        xrayJson,
                                                                                        vvlCheckpoint),
                                                                        ClientCaptureService
                                                                                .IO_EXECUTOR),
                                                ClientCaptureService.IO_EXECUTOR),
                        ClientCaptureService.IO_EXECUTOR)
                .exceptionally(ex -> errorJson("DIAGNOSE_FAILED", unwrapMessage(ex)));
    }

    private CompletableFuture<String> runCenterXRayAsync() {
        ClientPixelXRayService xray = xraySupplier.get();
        if (xray == null) {
            return CompletableFuture.completedFuture("");
        }
        JsonObject req = new JsonObject();
        req.addProperty("center", true);
        return xray.handleInspectPixel(req).exceptionally(_ -> "");
    }

    private String writeBundle(
            String label,
            String statusJson,
            List<CaptureSnapshot> profileSamples,
            CaptureSnapshot summarySnap,
            String centerXRayJson,
            int vvlCheckpoint) {
        try {
            Path outDir = dirManager.allocateCaptureDirectory("diagnose_" + label);
            Files.createDirectories(outDir);

            Path previewPath = null;
            BufferedImage composited =
                    PassArtifactDecoder.decodeCompositedColorImage(summarySnap, true);
            if (composited != null) {
                BufferedImage ruled = ImageRoiAndGridComposer.addCoordinateRuler(composited, 0);
                BufferedImage compact = ImageRoiAndGridComposer.downscaleMaxEdge(ruled, 1280);
                previewPath = outDir.resolve("preview_ruled.png");
                ImageIO.write(compact, "png", previewPath.toFile());
            }

            PassTimingAggregator.AggregatedProfile agg =
                    PassTimingAggregator.aggregate(profileSamples);
            vvlTracker.pollLogFile();
            List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);

            JsonObject out = new JsonObject();
            out.addProperty("ok", newVvl.isEmpty());
            out.addProperty("mode", "diagnose");
            out.addProperty("label", label);
            out.addProperty("outputDir", outDir.toString());
            if (previewPath != null) {
                out.addProperty("previewRuledPath", previewPath.toString());
            }
            try {
                out.add("status", JsonParser.parseString(statusJson));
            } catch (RuntimeException _) {
                out.addProperty("statusRaw", statusJson);
            }

            JsonObject perf = new JsonObject();
            perf.addProperty("samples", agg.sampleCount());
            perf.addProperty("worldTotalMedianMs", agg.worldTotalMedianMs());
            perf.addProperty("worldTotalP90Ms", agg.worldTotalP90Ms());
            perf.addProperty("handTotalMedianMs", agg.handTotalMedianMs());
            perf.add("topSlowestWorldPasses", topSlowestArray(agg.worldPasses(), 5));
            perf.add("topSlowestHandPasses", topSlowestArray(agg.handPasses(), 3));
            out.add("gpuProfile", perf);

            JsonArray alerts = new JsonArray();
            checkCounterAlerts("phase1", summarySnap.phase1Buffers(), alerts);
            checkCounterAlerts("phase2", summarySnap.phase2Buffers(), alerts);
            checkCounterAlerts("hand", summarySnap.handBuffers(), alerts);
            for (String err : newVvl) {
                alerts.add("VVL: " + err);
            }
            out.add("alerts", alerts);

            JsonObject compactXRay = PixelXRayJsonFormatter.extractCompactSummary(centerXRayJson);
            if (compactXRay != null) {
                out.add("centerPixelXRay", compactXRay);
            }
            JsonArray vvlArr = new JsonArray();
            for (String err : newVvl) {
                vvlArr.add(err);
            }
            out.add("newVvlErrors", vvlArr);

            String json = out.toString();
            Path summaryFile = outDir.resolve("agent_summary.json");
            Files.writeString(summaryFile, json, StandardCharsets.UTF_8);
            out.addProperty("summaryJsonPath", summaryFile.toString());
            return out.toString();
        } catch (IOException ex) {
            return errorJson("DIAGNOSE_IO_ERROR", ex.getMessage());
        }
    }

    private static JsonArray topSlowestArray(
            Map<String, PassTimingAggregator.PassStats> passes, int limit) {
        JsonArray arr = new JsonArray();
        passes.values().stream()
                .sorted(
                        Comparator.comparingDouble(PassTimingAggregator.PassStats::medianMs)
                                .reversed())
                .limit(limit)
                .forEach(s -> {
                    JsonObject item = new JsonObject();
                    item.addProperty("pass", s.passId());
                    item.addProperty("medianMs", s.medianMs());
                    item.addProperty("p90Ms", s.p90Ms());
                    item.addProperty("sharePct", s.sharePct());
                    arr.add(item);
                });
        return arr;
    }

    private static void checkCounterAlerts(
            String phase, Map<EngineGraphResource, byte[]> buffers, JsonArray alerts) {
        if (buffers == null) {
            return;
        }
        byte[] diagBytes = buffers.get(EngineGraphResource.DIAG_COUNTERS);
        if (diagBytes == null || diagBytes.length < GpuDiagnosticCountersLayout.BYTE_SIZE) {
            return;
        }
        var c =
                GpuDiagnosticCountersLayout.readFrom(
                        ByteBuffer.wrap(diagBytes).order(ByteOrder.LITTLE_ENDIAN), 0);
        if (c.setupOverflows() > 0) {
            alerts.add(phase + ": setupOverflows=" + c.setupOverflows());
        }
        if (c.binIndexOverflows() > 0) {
            alerts.add(phase + ": binIndexOverflows=" + c.binIndexOverflows());
        }
    }
}
