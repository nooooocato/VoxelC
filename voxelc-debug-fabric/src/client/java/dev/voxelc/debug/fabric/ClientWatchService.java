package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonObject;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.GpuRenderSession;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.watch.BlackBoxFilmstripRenderer;
import dev.voxelc.debug.core.watch.BlackBoxFlightRecorder;
import dev.voxelc.debug.core.watch.BlackBoxFrameMeta;
import dev.voxelc.debug.core.watch.BlackBoxWatchSpec;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;

/**
 * Dev-only coordinator wiring {@link BlackBoxFlightRecorder} to live VoxelC telemetry, {@code
 * -Dvoxelc.debug.watch=...} boot auto-arm, HTTP/CLI {@code mode=watch} commands, and optional
 * {@code autoFreeze} + Detached FreeCam freeze-on-trigger.
 */
final class ClientWatchService {

    private final VoxelCControlController controlController;
    private final ClientFramePipeline framePipeline;
    private final CaptureDirectoryManager captureDirectoryManager;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;
    private final long startNanos = System.nanoTime();
    private volatile BlackBoxFlightRecorder recorder;
    private volatile ClientAutomationController automationHost;

    ClientWatchService(
            VoxelCControlController controlController,
            ClientFramePipeline framePipeline,
            CaptureDirectoryManager captureDirectoryManager,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier) {
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.captureDirectoryManager =
                Objects.requireNonNull(captureDirectoryManager, "captureDirectoryManager");
        this.coordinatorSupplier =
                Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
    }

    void setAutomationHost(ClientAutomationController host) {
        this.automationHost = host;
    }

    /**
     * Attaches {@link BlackBoxFlightRecorder} to {@code coordinator} and auto-arms if {@code
     * -Dvoxelc.debug.watch} is set.
     */
    void onGpuInitialized(FrameCaptureCoordinator coordinator) {
        if (coordinator == null) {
            return;
        }
        BlackBoxFlightRecorder rec =
                new BlackBoxFlightRecorder(
                        coordinator.stagingOps(), coordinator.completionDelayFrames());
        rec.setMetaSupplier(this::snapshotFrameMeta);
        coordinator.setBackgroundRecorder(rec);
        this.recorder = rec;
        String raw = System.getProperty("voxelc.debug.watch");
        if (raw == null || raw.isBlank()) {
            return;
        }
        BlackBoxWatchSpec spec = BlackBoxWatchSpec.parseShorthand(raw);
        if (spec != null) {
            rec.arm(
                    spec,
                    captureDirectoryManager,
                    ClientCaptureService.IO_EXECUTOR,
                    this::triggerAutoFreeze);
        }
    }

    /**
     * Samples read-only engine, residency, and disk-cache telemetry on Render Thread when armed.
     */
    BlackBoxFrameMeta snapshotFrameMeta(long frameIndex) {
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        double px = 0.0;
        double py = 0.0;
        double pz = 0.0;
        float yaw = 0.0f;
        float pitch = 0.0f;
        var cam = framePipeline.frameContext().cameraFrame();
        if (cam != null) {
            px = cam.camPosX();
            py = cam.camPosY();
            pz = cam.camPosZ();
            yaw = (float) Math.toDegrees(Math.atan2(-cam.forwardX(), cam.forwardZ()));
            pitch = (float) Math.toDegrees(Math.asin(Math.clamp(-cam.forwardY(), -1.0f, 1.0f)));
        } else {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.player != null) {
                px = mc.player.getX();
                py = mc.player.getY();
                pz = mc.player.getZ();
                yaw = mc.player.getYRot();
                pitch = mc.player.getXRot();
            }
        }
        GpuRenderSession gpu = framePipeline.gpuSession();
        int resident = gpu.residentSections();
        GpuRenderSession.HorizonWatchTelemetry ht = gpu.snapshotHorizonWatchTelemetry();
        int l0Approx = Math.max(0, resident - ht.activeNodes() - ht.dormantNodes());
        VclodRegionDiskCache disk = framePipeline.vclodDiskCache();
        long diskWrites = disk != null ? disk.totalDiskWrites() : 0L;
        int dirtyRegions = disk != null ? disk.pendingDirtyRegionCount() : 0;
        boolean asyncPending = disk != null && disk.hasPendingAsyncLoads();
        long dataRev = disk != null ? disk.pyramidDataGeneration() : 0L;
        int l0LiveCols = framePipeline.streamDriver().l0EmptyMaskTable().liveColumnCount();
        return new BlackBoxFrameMeta(
                frameIndex,
                elapsedMs,
                ht.worldEpoch(),
                px,
                py,
                pz,
                yaw,
                pitch,
                resident,
                l0Approx,
                ht.activeL1_2m(),
                ht.activeL1_1m(),
                ht.activeL2(),
                ht.activeL3(),
                ht.activeL4(),
                ht.dormantNodes(),
                ht.retiringNodes(),
                ht.lastUploads(),
                ht.lastHides(),
                ht.lastUnhides(),
                ht.lastRetires(),
                diskWrites,
                dirtyRegions,
                asyncPending,
                dataRev,
                l0LiveCols,
                ht.capacityRollback() ? 1 : 0,
                ht.admissionPaused());
    }

    /** Dispatches {@code POST /api/capture/run} requests with {@code "mode":"watch"}. */
    CompletableFuture<String> handleWatch(JsonObject req) {
        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        BlackBoxFlightRecorder rec = this.recorder;
        if (coordinator == null || rec == null) {
            return CompletableFuture.completedFuture(
                    errorJson("GPU_SESSION_NOT_READY", "GpuRenderSession is not initialized yet"));
        }
        String op =
                req.has("op") && !req.get("op").isJsonNull()
                        ? req.get("op").getAsString().trim().toLowerCase(Locale.ROOT)
                        : "status";
        return switch (op) {
            case "status" ->
                    CompletableFuture.completedFuture(formatStatus(rec.statusSnapshot(), null));
            case "arm" -> handleArm(rec, req);
            case "stop", "disarm" ->
                    CompletableFuture.completedFuture(formatStatus(rec.disarm(), null));
            case "dump" -> handleDump(rec, req);
            case "wait" -> handleWait(rec, req);
            default ->
                    CompletableFuture.completedFuture(
                            errorJson(
                                    "UNKNOWN_WATCH_OP",
                                    "Unsupported watch op: "
                                            + op
                                            + " (expected arm|status|dump|wait|stop)"));
        };
    }

    private CompletableFuture<String> handleArm(BlackBoxFlightRecorder recorder, JsonObject req) {
        try {
            BlackBoxWatchSpec spec;
            if (req.has("shorthand") && !req.get("shorthand").isJsonNull()) {
                spec = BlackBoxWatchSpec.parseShorthand(req.get("shorthand").getAsString());
            } else {
                spec = BlackBoxWatchSpec.fromJson(req.toString());
            }
            if (spec == null) {
                return CompletableFuture.completedFuture(
                        errorJson("INVALID_WATCH_SPEC", "Empty watch specification"));
            }
            BlackBoxFlightRecorder.WatchStatus st =
                    recorder.arm(
                            spec,
                            captureDirectoryManager,
                            ClientCaptureService.IO_EXECUTOR,
                            this::triggerAutoFreeze);
            return CompletableFuture.completedFuture(formatStatus(st, null));
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return CompletableFuture.completedFuture(
                    errorJson("WATCH_ARM_FAILED", unwrapMessage(ex)));
        }
    }

    private CompletableFuture<String> handleDump(BlackBoxFlightRecorder recorder, JsonObject req) {
        String reason =
                req.has("reason") && !req.get("reason").isJsonNull()
                        ? req.get("reason").getAsString()
                        : "manual";
        int timeoutSec =
                req.has("timeoutSec") ? Math.clamp(req.get("timeoutSec").getAsInt(), 2, 120) : 20;
        return recorder.triggerManualDump(reason)
                .orTimeout(timeoutSec, TimeUnit.SECONDS)
                .thenApply(art -> formatStatus(recorder.statusSnapshot(), art))
                .exceptionally(ex -> errorJson("WATCH_DUMP_FAILED", unwrapMessage(ex)));
    }

    private CompletableFuture<String> handleWait(BlackBoxFlightRecorder recorder, JsonObject req) {
        int sinceDumps = req.has("sinceDumps") ? Math.max(0, req.get("sinceDumps").getAsInt()) : 0;
        int timeoutSec =
                req.has("timeoutSec") ? Math.clamp(req.get("timeoutSec").getAsInt(), 2, 180) : 30;
        BlackBoxFlightRecorder.WatchStatus cur = recorder.statusSnapshot();
        if (cur.dumpsCompleted() > sinceDumps && !cur.lastFilmstripPng().isBlank()) {
            return CompletableFuture.completedFuture(formatStatus(cur, null));
        }
        return recorder.awaitNextDump()
                .orTimeout(timeoutSec, TimeUnit.SECONDS)
                .thenApply(art -> formatStatus(recorder.statusSnapshot(), art))
                .exceptionally(ex -> errorJson("WATCH_WAIT_FAILED", unwrapMessage(ex)));
    }

    private void triggerAutoFreeze() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        mc.execute(() -> {
            if (mc.player == null) {
                return;
            }
            double px = mc.player.getX();
            double py = mc.player.getY();
            double pz = mc.player.getZ();
            controlController.streamingFreezeState().freeze(px, py, pz, framePipeline.frameIndex());
            ClientAutomationController host = automationHost;
            if (host != null && !host.freeCamController().isActive()) {
                host.freeCamController()
                        .state()
                        .enable(
                                px,
                                py,
                                pz,
                                px,
                                py + mc.player.getEyeHeight(),
                                pz,
                                mc.player.getYRot(),
                                mc.player.getXRot());
            }
        });
    }

    private static String formatStatus(
            BlackBoxFlightRecorder.WatchStatus st, BlackBoxFilmstripRenderer.ExportArtifacts art) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", st.lastError().isEmpty());
        out.addProperty("armed", st.armed());
        out.addProperty("state", st.state());
        out.addProperty("label", st.label());
        out.addProperty("ringCapacity", st.ringCapacity());
        out.addProperty("ringFilled", st.ringFilled());
        out.addProperty("dumpsCompleted", st.dumpsCompleted());
        out.addProperty("lastTriggerReason", st.lastTriggerReason());
        out.addProperty("lastDumpDir", st.lastDumpDir());
        out.addProperty("lastFilmstripPng", st.lastFilmstripPng());
        out.addProperty("lastTimelineJson", st.lastTimelineJson());
        out.addProperty("lastError", st.lastError());
        if (art != null) {
            out.addProperty("triggerFramePng", art.triggerFramePng().toString());
            out.addProperty("frameCount", art.frameCount());
        }
        return out.toString();
    }
}
