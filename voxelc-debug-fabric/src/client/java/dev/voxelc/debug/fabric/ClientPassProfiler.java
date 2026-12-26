package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.capture.PassTimingAggregator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Multi-sample zero-copy ({@link dev.voxelc.debug.core.capture.CapturePreset#PROFILE_ONLY}) GPU
 * sub-pass timing profiler producing robust {@code min / median / p90 / max} and relative
 * percentage shares to filter out WDDM preemption spikes and GPU clock scaling.
 */
final class ClientPassProfiler {

    static final int DEFAULT_SAMPLES = 5;
    static final int MAX_SAMPLES = 16;

    private final VvlErrorTracker vvlTracker;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;

    ClientPassProfiler(
            VvlErrorTracker vvlTracker, Supplier<FrameCaptureCoordinator> coordinatorSupplier) {
        this.vvlTracker = Objects.requireNonNull(vvlTracker, "vvlTracker");
        this.coordinatorSupplier =
                Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
    }

    /** Captures {@code samples} zero-copy frames and returns an aggregated timing JSON response. */
    CompletableFuture<String> runPassProfile(JsonObject req) {
        int samples =
                req.has("samples")
                        ? Math.clamp(req.get("samples").getAsInt(), 1, MAX_SAMPLES)
                        : DEFAULT_SAMPLES;
        boolean includeHand = !req.has("includeHand") || req.get("includeHand").getAsBoolean();
        return collectProfileSamples(samples, includeHand)
                .thenApply(res -> formatProfileJson(res.snapshots(), res.vvlCheckpoint()))
                .exceptionally(ex -> errorJson("PROFILE_FAILED", unwrapMessage(ex)));
    }

    record SampleBatch(List<CaptureSnapshot> snapshots, int vvlCheckpoint) {}

    CompletableFuture<SampleBatch> collectProfileSamples(int samples, boolean includeHand) {
        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("GpuRenderSession is not initialized yet"));
        }
        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();
        List<CaptureSnapshot> collected = new ArrayList<>(samples);
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int i = 0; i < samples; i++) {
            int idx = i;
            chain =
                    chain.thenComposeAsync(_ ->
                                    coordinator.armCapture(
                                            CaptureRequest.profileOnly(
                                                    "profile_s" + idx, includeHand)))
                            .thenAccept(collected::add);
        }
        return chain.thenApply(_ -> new SampleBatch(List.copyOf(collected), vvlCheckpoint));
    }

    private String formatProfileJson(List<CaptureSnapshot> snapshots, int vvlCheckpoint) {
        vvlTracker.pollLogFile();
        List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);
        PassTimingAggregator.AggregatedProfile agg = PassTimingAggregator.aggregate(snapshots);
        CaptureSnapshot last = snapshots.isEmpty() ? null : snapshots.getLast();

        JsonObject out = new JsonObject();
        out.addProperty("ok", newVvl.isEmpty() && !snapshots.isEmpty());
        out.addProperty("mode", "profile-passes");
        out.addProperty("samples", agg.sampleCount());
        out.addProperty("timingsPerturbedByReadback", false);
        if (last != null) {
            out.addProperty("captureFrameIndex", last.captureFrameIndex());
            out.addProperty("width", last.width());
            out.addProperty("height", last.height());
            out.addProperty("phase2Executed", last.phase2Executed());
            out.addProperty("handCaptured", last.handCaptured());
        }
        out.addProperty("worldTotalMinMs", agg.worldTotalMinMs());
        out.addProperty("worldTotalMs", agg.worldTotalMedianMs());
        out.addProperty("worldTotalMedianMs", agg.worldTotalMedianMs());
        out.addProperty("worldTotalP90Ms", agg.worldTotalP90Ms());
        out.addProperty("handTotalMinMs", agg.handTotalMinMs());
        out.addProperty("handTotalMs", agg.handTotalMedianMs());
        out.addProperty("handTotalMedianMs", agg.handTotalMedianMs());
        out.addProperty("handTotalP90Ms", agg.handTotalP90Ms());

        // Flat median maps (backwards compatible) + rich min/median/p90/sharePct maps
        out.add("worldSubPassTimingsMs", toMedianMap(agg.worldPasses()));
        out.add("handSubPassTimingsMs", toMedianMap(agg.handPasses()));
        out.add("worldSubPassStats", toStatsMap(agg.worldPasses()));
        out.add("handSubPassStats", toStatsMap(agg.handPasses()));
        JsonArray vvlArr = new JsonArray();
        for (String err : newVvl) {
            vvlArr.add(err);
        }
        out.add("newVvlErrors", vvlArr);
        return out.toString();
    }

    static JsonObject toMedianMap(Map<String, PassTimingAggregator.PassStats> stats) {
        JsonObject obj = new JsonObject();
        for (var e : stats.entrySet()) {
            obj.addProperty(e.getKey(), e.getValue().medianMs());
        }
        return obj;
    }

    static JsonObject toStatsMap(Map<String, PassTimingAggregator.PassStats> stats) {
        JsonObject obj = new JsonObject();
        for (var e : stats.entrySet()) {
            PassTimingAggregator.PassStats s = e.getValue();
            JsonObject item = new JsonObject();
            item.addProperty("minMs", s.minMs());
            item.addProperty("medianMs", s.medianMs());
            item.addProperty("p90Ms", s.p90Ms());
            item.addProperty("maxMs", s.maxMs());
            item.addProperty("sharePct", s.sharePct());
            obj.add(e.getKey(), item);
        }
        return obj;
    }
}
