package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.capture.TemporalBurstRecorder;
import dev.voxelc.debug.core.probe.ProbeSpec;
import dev.voxelc.debug.core.probe.TemporalOscilloscope;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;

/**
 * Coordinates zero-stall {@code <= 720p} single-slab temporal burst probes ({@code POST
 * /api/capture/probe}), frame-indexed trigger actions, and per-frame burst telemetry snapshots.
 */
final class ClientTemporalProbeService {

    private final VoxelCControlController controlController;
    private final ClientFramePipeline framePipeline;
    private final SteadyFrameCoordinator steadyCoordinator;
    private final VvlErrorTracker vvlTracker;
    private final CaptureDirectoryManager captureDirectoryManager;
    private volatile boolean lastUploadedThisFrame;
    private volatile ProbeSpec pendingTriggerSpec;
    private volatile boolean triggerFired;
    private volatile ClientAutomationController activeProbeHost;

    ClientTemporalProbeService(
            VoxelCControlController controlController,
            ClientFramePipeline framePipeline,
            SteadyFrameCoordinator steadyCoordinator,
            VvlErrorTracker vvlTracker,
            CaptureDirectoryManager captureDirectoryManager) {
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.steadyCoordinator = Objects.requireNonNull(steadyCoordinator, "steadyCoordinator");
        this.vvlTracker = Objects.requireNonNull(vvlTracker, "vvlTracker");
        this.captureDirectoryManager =
                Objects.requireNonNull(captureDirectoryManager, "captureDirectoryManager");
    }

    void recordFrameUploadFlag(boolean uploadedThisFrame) {
        this.lastUploadedThisFrame = uploadedThisFrame;
    }

    /** Executes optional frame-indexed {@code triggerAction} during an active temporal probe. */
    void onProbeRenderFrame(Minecraft mc, ClientAutomationController host) {
        ProbeSpec spec = pendingTriggerSpec;
        if (spec == null || triggerFired || spec.triggerAtFrame() < 0) {
            return;
        }
        int cursor = host.puppetController().poseLockState().motionFrameCursor();
        if (cursor < spec.triggerAtFrame()) {
            return;
        }
        triggerFired = true;
        String act = spec.triggerAction().toLowerCase(Locale.ROOT);
        String arg = spec.triggerArg();
        switch (act) {
            case "reload" -> host.shaderManager().reloadShadersAndAwait(host.buildReloadPrecheck());
            case "setview" -> {
                try {
                    controlController.setViewMode(
                            DebugViewMode.valueOf(arg.toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException _) {
                    // Ignore unknown debug view name in optional trigger arg
                }
            }
            case "teleport" -> {
                if (!arg.isBlank()) {
                    host.gotoBookmark(arg);
                }
            }
            case "place", "break" -> {
                String[] parts = arg.split("\\s+");
                if (parts.length >= 3) {
                    try {
                        int x = Integer.parseInt(parts[0]);
                        int y = Integer.parseInt(parts[1]);
                        int z = Integer.parseInt(parts[2]);
                        String block =
                                "break".equals(act)
                                        ? "minecraft:air"
                                        : (parts.length >= 4 ? parts[3] : "minecraft:stone");
                        host.puppetController().placeBlock(x, y, z, block, false);
                    } catch (NumberFormatException _) {
                        // Ignore malformed coordinate tokens in optional trigger arg
                    }
                }
            }
            default -> {}
        }
    }

    CompletableFuture<String> handleProbe(
            JsonObject req,
            ClientAutomationController host,
            FrameCaptureCoordinator coordinator,
            ViewportSizing sizing,
            ComputeOutputTarget target) {
        if (coordinator == null || sizing == null || target == null) {
            return CompletableFuture.completedFuture(
                    errorJson("CAPTURE_UNAVAILABLE", "VoxelC GPU pipeline is not yet active"));
        }
        ProbeSpec spec;
        try {
            spec = ProbeSpec.fromJson(req.toString());
            spec.validateDimensions(sizing.width(), sizing.height());
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(
                    errorJson("INVALID_PROBE_SPEC", ex.getMessage()));
        }
        CompletableFuture<Void> settleGate =
                "steady".equalsIgnoreCase(spec.settle())
                        ? steadyCoordinator
                                .awaitSteadyFrame(
                                        SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES,
                                        false,
                                        controlController.streamingFreezeState().isFrozen())
                                .thenAccept(_ -> {})
                        : CompletableFuture.completedFuture(null);
        return settleGate
                .thenCompose(_ -> startProbeBurstAsync(spec, host, coordinator, sizing, target))
                .exceptionally(ex -> errorJson("PROBE_FAILED", unwrapMessage(ex)));
    }

    private CompletableFuture<String> startProbeBurstAsync(
            ProbeSpec spec,
            ClientAutomationController host,
            FrameCaptureCoordinator coordinator,
            ViewportSizing sizing,
            ComputeOutputTarget target) {
        Minecraft mc = Minecraft.getInstance();
        DebugViewMode prevView = controlController.viewMode();
        boolean[] wasLocked = new boolean[1];
        PoseLockState poseState = host.puppetController().poseLockState();
        CompletableFuture<TemporalBurstRecorder.BurstResult> armedFuture =
                new CompletableFuture<>();
        Path outDir;
        try {
            outDir = captureDirectoryManager.allocateCaptureDirectory("probe_" + spec.label());
        } catch (IOException ex) {
            return CompletableFuture.failedFuture(ex);
        }
        mc.execute(() -> {
            try {
                try {
                    DebugViewMode reqMode = DebugViewMode.valueOf(spec.viewMode());
                    if (reqMode != prevView) {
                        controlController.setViewMode(reqMode);
                    }
                } catch (IllegalArgumentException _) {
                    // Retain current view mode when probe spec omits or uses unknown mode
                }
                wasLocked[0] = poseState.isLocked();
                PoseLockState.PoseSpec base = poseState.activePose();
                if (base == null && mc.player != null) {
                    base =
                            PoseLockState.PoseSpec.simple(
                                    mc.player.getX(),
                                    mc.player.getY(),
                                    mc.player.getZ(),
                                    mc.player.getYRot(),
                                    mc.player.getXRot());
                }
                if (base != null) {
                    poseState.startMotion(
                            base,
                            spec.yawDegPerFrame(),
                            spec.pitchDegPerFrame(),
                            spec.moveX(),
                            spec.moveY(),
                            spec.moveZ(),
                            spec.frames());
                }
                this.activeProbeHost = host;
                this.pendingTriggerSpec = spec;
                this.triggerFired = false;
                coordinator
                        .temporalBurstRecorder()
                        .startBurst(spec, sizing, target, outDir)
                        .whenComplete((res, err) -> {
                            if (err != null) {
                                armedFuture.completeExceptionally(err);
                            } else {
                                armedFuture.complete(res);
                            }
                        });
            } catch (Throwable t) {
                armedFuture.completeExceptionally(t);
            }
        });
        return armedFuture
                .whenComplete((_, _) -> {
                    this.pendingTriggerSpec = null;
                    this.activeProbeHost = null;
                    poseState.stopMotion();
                    if (!wasLocked[0]) {
                        poseState.unlock();
                    }
                    mc.execute(() -> {
                        if (controlController.viewMode() != prevView) {
                            controlController.setViewMode(prevView);
                        }
                    });
                })
                .thenApply(res -> formatProbeResponseJson(spec, host, outDir, res));
    }

    TemporalOscilloscope.FrameMeta snapshotBurstTelemetry(int burstIndex, long frameIndex) {
        Minecraft mc = Minecraft.getInstance();
        long tick = mc != null && mc.level != null ? mc.level.getGameTime() : 0L;
        float yaw = 0f;
        float pitch = 0f;
        float fov = 70f;
        double px = 0;
        double py = 0;
        double pz = 0;
        var cam = framePipeline.frameContext().cameraFrame();
        if (cam != null) {
            yaw = (float) Math.toDegrees(Math.atan2(-cam.forwardX(), cam.forwardZ()));
            pitch = (float) Math.toDegrees(Math.asin(Math.clamp(-cam.forwardY(), -1.0f, 1.0f)));
            px = cam.camPosX();
            py = cam.camPosY();
            pz = cam.camPosZ();
            var vp = cam.camRelViewProj();
            double fyNorm =
                    Math.sqrt(
                            (double) vp.m01() * vp.m01()
                                    + (double) vp.m11() * vp.m11()
                                    + (double) vp.m21() * vp.m21());
            if (Double.isFinite(fyNorm) && fyNorm > 1e-4) {
                fov = (float) Math.toDegrees(2.0 * Math.atan(1.0 / fyNorm));
            }
        } else if (mc != null && mc.player != null) {
            yaw = mc.player.getYRot();
            pitch = mc.player.getXRot();
            px = mc.player.getX();
            py = mc.player.getY();
            pz = mc.player.getZ();
            if (mc.options != null) {
                fov = mc.options.fov().get();
            }
        }
        ClientAutomationController host = activeProbeHost;
        int pending = host != null ? host.currentTerrainPendingCount() : 0;
        return new TemporalOscilloscope.FrameMeta(
                frameIndex,
                tick,
                lastUploadedThisFrame,
                pending,
                yaw,
                pitch,
                fov,
                px,
                py,
                pz,
                0f,
                0f);
    }

    private String formatProbeResponseJson(
            ProbeSpec spec,
            ClientAutomationController host,
            Path outDir,
            TemporalBurstRecorder.BurstResult res) {
        vvlTracker.pollLogFile();
        TemporalOscilloscope.Report rep = res.report();
        boolean vvlClean = vvlTracker.voxelCErrorCount() == 0;
        JsonObject out = new JsonObject();
        out.addProperty("ok", rep.passed() && vvlClean);
        out.addProperty("passed", rep.passed() && vvlClean);
        out.addProperty("label", spec.label());
        out.addProperty("nonce", host.bootConfig().e2aNonce());
        out.addProperty("pid", ProcessHandle.current().pid());
        out.addProperty("startedAtEpochMs", host.instanceDiscovery().startedAtEpochMs());
        out.addProperty(
                "worldSeed",
                host.bootConfig().isFlatPreset() ? 0L : AutoTestWorldCreator.TERRAIN_WORLD_SEED);
        out.addProperty("preset", host.bootConfig().autotestPreset());
        out.addProperty("syncValEnabled", Boolean.getBoolean("voxelc.syncVal"));
        out.addProperty("debugUtilsNamingActive", vvlTracker.isDebugUtilsNamingAvailable());
        out.addProperty("vvlVoxelCErrorCount", vvlTracker.voxelCErrorCount());
        out.addProperty("externalHostWarningCount", vvlTracker.externalHostWarningCount());
        out.addProperty("frameCount", rep.frameCount());
        out.addProperty("firstFrameIndex", res.firstFrameIndex());
        out.addProperty("lastFrameIndex", res.lastFrameIndex());
        out.addProperty("width", res.width());
        out.addProperty("height", res.height());
        out.addProperty("abaFlickerCount", rep.abaFlickerCount());
        out.addProperty("rotationalHoleCount", rep.rotationalHoleCount());
        out.addProperty("flashCount", rep.flashCount());
        out.addProperty("steadyRefMae", rep.steadyRefMae());
        out.addProperty("framesToConverge", rep.framesToConverge());
        out.addProperty("statsHash", rep.statsHash());
        out.addProperty("summary", rep.summary());
        out.addProperty("outputDir", outDir.toString());
        JsonArray flaggedArr = new JsonArray();
        for (int idx : rep.flaggedFrames()) {
            flaggedArr.add(idx);
        }
        out.add("flaggedFrames", flaggedArr);
        JsonArray pngsArr = new JsonArray();
        for (Path p : res.exportedPngs()) {
            pngsArr.add(p.toString());
        }
        out.add("exportedPngs", pngsArr);
        return out.toString();
    }
}
